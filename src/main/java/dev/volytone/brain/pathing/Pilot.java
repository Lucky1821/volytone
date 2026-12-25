package dev.volytone.brain.pathing;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.util.math.Vec3d;

import java.util.Arrays;
import java.util.List;

/**
 * Which way and how fast to fly this tick, so that the flight keeps its distance from blocks.
 * <p>
 * What 6b6t accepts from one tick to the next: braking and turning as hard as one likes; any speed up to about 3
 * blocks/tick at once; above that only VolytraFly's own ramp ({@link #upTo}). So the flight can stop or turn on the spot,
 * but once it is faster than 3 it takes a while to get back there. (The limits on braking and turning, {@link #turn}, are
 * still there for servers that have them: then a turn at 3.5 blocks/tick needs a curve 60 blocks wide.)
 * <p>
 * So there is a plan for the next two or three seconds, cut into pieces of a few ticks: how far along the route to aim, and how
 * fast to fly. Every tick it is played forward, under the same limits as the real moves, with a number of small changes to
 * it, and the best version is kept. It gets better tick by tick, long before the flight is where it matters. The best is the
 * one that gets furthest along the route; coming closer to blocks than it should at that speed counts against it.
 * <p>
 * A move is only made when the flight can still be stopped in time after it, and that way of stopping is remembered: there is
 * always a way out.
 * <p>
 * No world in here, only questions about it ({@link Space}), so it can be tested - and flown in a simulator - without a game.
 */
public final class Pilot {
    /** What is in a block. */
    public interface Space {
        int OPEN = 0, SOLID = 1, LAVA = 2;

        /** What nobody knows anything about counts as SOLID. */
        int at(int x, int y, int z);

        /** The 16 blocks from this one up, a bit each: the solid ones in the low half, lava in the high half. */
        default int column(int x, int y, int z) {
            int bits = 0;
            for (int k = 0; k < 16; k++) {
                int what = at(x, y + k, z);
                if (what != OPEN) bits |= 1 << (what == LAVA ? k + 16 : k);
            }
            return bits;
        }

        /** Is this chunk really there, and not only expected to look like this? */
        default boolean loaded(int chunkX, int chunkZ) {
            return true;
        }

        /** Can there be lava in the 16x16x16 blocks (aligned) that this block is in? Saves looking at all of them. */
        default boolean lavaIn(int x, int y, int z) {
            return true;
        }
    }

    // ---------------------------------------------------------------- settings (see TUNING.md, pilot.*)

    /** Distance to keep from blocks at full speed (3 at most), and at least. In between it grows with the speed, up to fullSpeed. */
    public double wallDistance = 3, minDistance = 0.15, fullSpeed = 2;
    /** Distance to keep from lava at any speed. */
    public double lavaDistance = 1.2;
    /** Fastest level and vertical speed (blocks per tick). */
    public double top = 3, topV = 6;
    /**
     * The limits of a move: any speed up to free at once, above it VolytraFly's ramp (step, plateau; times ps), change of
     * velocity per tick (infinity: none), a move that is always allowed, speed below which turning is free.
     */
    public double free = 2.95, step = 0.3, plateau = 15, ps = 1, turn = Double.POSITIVE_INFINITY, always = 0.2, freeBelow = 0.25;
    /** Braking that is counted on when the route ends ahead, and the speed it may end at. */
    public double endBrake = 0.15, endSpeed = 1;
    /** Blocks of way that one block too near, for one tick, is worth. */
    public double nearCost = 1;
    /** Versions of the plan tried per tick when all is well. */
    public int tries = 60;
    /** How far along the route to aim when the plan doesn't say: this much times the speed squared. */
    public double lookAhead = 2.5;
    /** Stay out of chunks that aren't really there yet: always able to stop before the first one. */
    public boolean waitForChunks = true;

    /** The fastest a move may be after one at speed v: up to {@link #free} at once, above that VolytraFly's ramp. */
    public double upTo(double v) {
        double gain = plateau > 0 ? step * Math.max(0, plateau - v) / plateau * ps : 0;
        return Math.max(Math.max(free, always), v + gain);
    }

    /** Slow enough to stop within a block, whatever comes. */
    private static final double SLOW = 0.5;
    /** The plan: so many pieces of so many ticks. */
    private static final int PIECES = 8, PIECE = 6, LONGEST = PIECES * PIECE;
    /** How far along the route to aim (blocks). 0: as suits the speed. The last one: the route itself, block by block. */
    private static final double[] LOOK = {0, 64, 40, 25, 16, 10, 6, 4, 2, 1};
    /**
     * Speeds to choose from, in blocks per tick; those beyond the top speed count as that. Not parts of the top speed: that can
     * be 15, where a cave allows 2, and nothing would be left to choose from but racing and braking.
     */
    private static final double[] SPEED = {15, 11, 8.5, 6.8, 5.5, 4.5, 3.8, 3.2, 2.7, 2.2, 1.8, 1.45, 1.15, 0.9, SLOW};
    /** Room that has to stay around the hitbox wherever it passes. */
    private static final double MARGIN = 0.05;
    /** Less way than this in all that time: it only hangs around in front of something. */
    private static final double STUCK = 0.5;
    /** What a block of way at the end of the plan counts, next to one right now: it will be planned again anyway. */
    private static final double LATER = 0.4;
    /** Getting on somehow where something is in the way. */
    private static final double CREEP = 0.3;
    /** Where to aim while stopping: so much times the speed squared along the route. */
    private static final double[] STOP = {2.5, 8, 0.8};

    // ---------------------------------------------------------------- the route

    private List<Vec3d> route;
    private double[] rx = new double[0], ry, rz, rs; // the route's points and how far along it they are
    private int points, n; // all of them, and those that count

    private boolean load(List<Vec3d> path, int end) {
        if (path == route && path.size() == points) {
            n = Math.min(points, end);
            return false;
        }
        route = path;
        n = points = path.size();
        if (rx.length < n) {
            int size = Math.max(n, 256) * 3 / 2;
            rx = new double[size];
            ry = new double[size];
            rz = new double[size];
            rs = new double[size];
        }
        double s = 0;
        for (int i = 0; i < n; i++) {
            Vec3d p = path.get(i);
            rx[i] = p.x;
            ry[i] = p.y;
            rz[i] = p.z;
            if (i > 0) s += Math.sqrt(sq(p.x - rx[i - 1]) + sq(p.y - ry[i - 1]) + sq(p.z - rz[i - 1]));
            rs[i] = s;
        }
        n = Math.min(points, end);
        return true;
    }

    // ---------------------------------------------------------------- the plan

    private final Rooms rooms = new Rooms();
    private Space space;
    /** The plan (which LOOK, which SPEED), a version of it under test, and ticks its first piece has been flown. */
    private final int[] look = new int[PIECES], speed = new int[PIECES], tryLook = new int[PIECES], trySpeed = new int[PIECES];
    private int flown;
    private int random = 0x2545F491;

    private double margin, best, bestGain, now;
    private int longest;
    /** The first of SPEED that makes a difference now: the faster ones can't be reached before the plan ends. */
    private int fastest;
    /** The last piece of the plan that gets played, and the last of SPEED that counts as the top speed. */
    private int lastPiece, topped;
    /** The versions played in this tick, and the best of them: see {@link #version}. */
    private final LongOpenHashSet versions = new LongOpenHashSet();
    private long bestVersion;
    private Vec3d aim, move;
    private double gap;
    private int tried;
    /** The stop after the move last chosen, and the one before that: positions come from the moves. */
    private double[] stop = new double[3 * LONGEST], oldStop = new double[3 * LONGEST];
    private int stops, oldStops;
    private double stopX, stopY, stopZ;

    /** The point it aims at. */
    public Vec3d aim() {
        return aim;
    }

    /** Where the move last chosen ends, then each point of the stop planned after it (for render-aim). */
    public List<Vec3d> plan() {
        List<Vec3d> out = new java.util.ArrayList<>(stops + 1);
        double x = stopX, y = stopY, z = stopZ;
        out.add(new Vec3d(x, y, z));
        for (int i = 0; i < stops; i++) {
            x += stop[3 * i];
            y += stop[3 * i + 1];
            z += stop[3 * i + 2];
            out.add(new Vec3d(x, y, z));
        }
        return out;
    }

    /** How near the plan comes to blocks. */
    public double gap() {
        return gap;
    }

    /** Versions of the plan played forward for the last decision. */
    public int tried() {
        return tried;
    }

    /** Bricks of blocks looked at so far. */
    public long bricks() {
        return rooms.made;
    }

    /** Blocks are different from what was expected: look at all of them again. */
    public void changed() {
        rooms.clear();
    }

    /** This block has changed (mined, say). */
    public void changed(int x, int y, int z) {
        rooms.forget(x, y, z);
    }

    /** This chunk has just come from the server: it may not be what was expected there. */
    public void chunkCame(int chunkX, int chunkZ) {
        rooms.forgetChunk(chunkX, chunkZ);
    }

    /** A new flight, or the old one goes on somewhere else. */
    public void reset() {
        rooms.clear();
        Arrays.fill(look, 0);
        Arrays.fill(speed, 0);
        flown = stops = 0;
        route = null;
    }

    /**
     * The move for this tick (already within the limits). Null: standing still, or nearly, and no way of flying gets on.
     *
     * @param last the move of the tick before
     * @param path the route
     * @param at   the point of it nearest to pos
     * @param end  how many points of it to go by: what comes after them is being planned again
     */
    public Vec3d choose(Vec3d pos, Vec3d last, List<Vec3d> path, int at, int end, Space space) {
        boolean other = load(path, Math.max(end, at + 2));
        aim = move = null;
        gap = tried = 0;
        if (n == 0) return null;
        this.space = space;
        rooms.tick(space, Math.max(0, lavaDistance - minDistance));
        margin = rooms.touches(pos.x, pos.y, pos.z, MARGIN) ? -1e-3 : MARGIN;
        now = last.length();
        best = Double.NEGATIVE_INFINITY;
        // (as many ticks as there is room for in Rooms: only matters at more than 4 blocks per tick)
        double reach = now;
        for (int k = 0; k < LONGEST && reach < top; k++) reach = upTo(reach);
        reach = Math.min(top, reach);
        longest = Math.max(PIECE, Math.min(LONGEST, (int) (230 / Math.max(1, reach))));
        fastest = 0;
        while (fastest < SPEED.length - 1 && SPEED[fastest + 1] >= reach) fastest++;
        topped = 0;
        while (topped < SPEED.length - 1 && SPEED[topped + 1] >= top) topped++;
        versions.clear();

        // the stop planned a tick ago: there is always at least that
        double[] swap = oldStop;
        oldStop = stop;
        stop = swap;
        oldStops = sq(pos.x - stopX) + sq(pos.y - stopY) + sq(pos.z - stopZ) < 0.01 ? stops : 0;
        stops = 0;

        // the plan as it is, a tick later
        if (++flown >= PIECE) {
            flown = 0;
            System.arraycopy(look, 1, look, 0, PIECES - 1);
            System.arraycopy(speed, 1, speed, 0, PIECES - 1);
            look[PIECES - 1] = 0;
            speed[PIECES - 1] = speed[PIECES - 2];
        }
        lastPiece = Math.min(PIECES - 1, (longest - 1 + flown) / PIECE);
        copy();
        attempt(pos, last, at);

        // ... with the same speed, or the same point to aim at, all the way
        boolean bad = best == Double.NEGATIVE_INFINITY || other;
        for (int s = fastest + (bad ? 0 : next(4)); s < SPEED.length; s += bad ? 1 : 4) {
            Arrays.fill(tryLook, 0);
            Arrays.fill(trySpeed, s);
            attempt(pos, last, at);
        }
        for (int l = bad ? 0 : next(4); l < LOOK.length; l += bad ? 1 : 4) {
            copy();
            tryLook[0] = tryLook[1] = l;
            attempt(pos, last, at);
        }
        // ... and with small changes
        int more = best == Double.NEGATIVE_INFINITY ? 4 * tries : bad ? 2 * tries : tries;
        while (tried < more) {
            copy();
            int p = next(PIECES), kind = next(8), to = kind < 2 ? PIECES : Math.min(PIECES, p + 1 + next(2));
            if (kind < 5) {
                int s = kind < 4 ? Math.max(fastest, trySpeed[p]) + (next(2) == 0 ? -1 : 1) * (1 + next(2)) : fastest + next(SPEED.length - fastest);
                s = Math.max(fastest, Math.min(SPEED.length - 1, s));
                for (int i = p; i < to; i++) trySpeed[i] = s;
            }
            if (kind >= 4) {
                int l = next(LOOK.length);
                for (int i = p; i < to; i++) tryLook[i] = l;
            }
            attempt(pos, last, at);
            if (best == Double.NEGATIVE_INFINITY) { // nothing to improve yet: anything goes
                for (int i = 0; i < PIECES; i++) {
                    tryLook[i] = next(LOOK.length);
                    trySpeed[i] = fastest + next(SPEED.length - fastest);
                }
                attempt(pos, last, at);
            }
        }

        if (best == Double.NEGATIVE_INFINITY) {
            if (oldStops == 0) return null;
            // nothing is safe any more, but stopping as planned a tick ago still is
            move = new Vec3d(oldStop[0], oldStop[1], oldStop[2]);
            stops = oldStops - 1;
            System.arraycopy(oldStop, 3, stop, 0, 3 * stops);
            stopX = pos.x + move.x;
            stopY = pos.y + move.y;
            stopZ = pos.z + move.z;
            aim = pos.add(move);
            Arrays.fill(look, 0);
            Arrays.fill(speed, SPEED.length - 1);
            return now <= SLOW + 0.1 && move.lengthSquared() < 0.01 ? null : move;
        }
        if (now <= SLOW + 0.1 && bestGain < STUCK) return null; // (a fast flight that gets nowhere is only turning round)
        return move;
    }

    /**
     * There is no route to follow any more, or a reason to stop: the next move of the stop that was planned along with the last
     * move. Null when there is none, because the flight is slow already or has been moved since.
     */
    public Vec3d halt(Vec3d pos) {
        if (stops == 0 || sq(pos.x - stopX) + sq(pos.y - stopY) + sq(pos.z - stopZ) > 0.01) return null;
        Vec3d m = new Vec3d(stop[0], stop[1], stop[2]);
        stops--;
        System.arraycopy(stop, 3, stop, 0, 3 * stops);
        stopX = pos.x + m.x;
        stopY = pos.y + m.y;
        stopZ = pos.z + m.z;
        return m;
    }

    private void copy() {
        System.arraycopy(look, 0, tryLook, 0, PIECES);
        System.arraycopy(speed, 0, trySpeed, 0, PIECES);
    }

    /** 0 to n - 1. The same ones every time, so that a flight can be repeated. */
    private int next(int n) {
        random ^= random << 13;
        random ^= random >>> 17;
        random ^= random << 5;
        return (int) ((random & 0xFFFFFFFFL) * n >>> 32);
    }

    /**
     * The version under test as a number: a byte for each piece that gets played, the first one on top. Versions with the same
     * number are flown the same way: the pieces after that and speeds beyond the top speed make no difference.
     */
    private long version() {
        long v = 0;
        for (int i = 0; i <= lastPiece; i++) v |= (long) (tryLook[i] << 4 | Math.max(topped, trySpeed[i])) << 56 - 8 * i;
        return v;
    }

    /** Play the version under test, and take it when it is the best so far and can still be stopped after its first move. */
    private void attempt(Vec3d pos, Vec3d last, int at) {
        tried++;
        // a third to a half of them have been played in this tick already: they were no better than the best or couldn't be stopped,
        // and that hasn't changed
        long version = version();
        if (!versions.add(version)) return;
        // up to the first piece that is different it goes the way of the best one: play it from there on
        int from = best == Double.NEGATIVE_INFINITY ? 0 : Long.numberOfLeadingZeros(version ^ bestVersion) >> 3;
        // ... unless the best one never got that far, or this one would have been given up before that
        if (from > reached || from > 0 && marks[from].hope < best) return;
        got = from;
        double score = play(pos.x, pos.y, pos.z, last.x, last.y, last.z, at, 0, longest, best, from == 0 ? null : marks[from]);
        if (score <= best) return;
        double tx = ax, ty = ay, tz = az, g = nearest, gain = gained, vx = mx, vy = my, vz = mz;
        // after this move: can it still be stopped?
        double x = pos.x + vx, y = pos.y + vy, z = pos.z + vz, v = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (!there(x, z) && there(pos.x, pos.z)) return;
        boolean ok = v <= SLOW;
        played = 0;
        for (int i = 0; i < STOP.length && !ok; i++) {
            ok = play(x, y, z, vx, vy, vz, along(at, x, y, z, v), Math.max(2, STOP[i] * v * v), Math.min(LONGEST, (int) (v / turn * 1.5) + 2), Double.NEGATIVE_INFINITY, null) > Double.NEGATIVE_INFINITY;
        }
        if (!ok) return;
        best = score;
        bestVersion = version;
        // (up to from they are the same)
        for (int i = from + 1; i <= got; i++) {
            Mark m = marks[i];
            marks[i] = tryMarks[i];
            tryMarks[i] = m;
        }
        reached = got;
        bestGain = gain;
        gap = g;
        aim = new Vec3d(tx, ty, tz);
        move = new Vec3d(vx, vy, vz);
        System.arraycopy(tryLook, 0, look, 0, PIECES);
        System.arraycopy(trySpeed, 0, speed, 0, PIECES);
        stops = played;
        System.arraycopy(moves, 0, stop, 0, 3 * played);
        stopX = x;
        stopY = y;
        stopZ = z;
    }

    // ---------------------------------------------------------------- playing forward

    // what play() found out: its moves (only when stopping), the first one, where it aimed, how near it came to blocks and how far along the route it got
    private final double[] moves = new double[3 * LONGEST];
    private int played;
    private double mx, my, mz, ax, ay, az, nearest, near, gained;

    /** How things stood at the start of a piece of the plan. */
    private static final class Mark {
        double x, y, z, vx, vy, vz, v, room, here, off, way, near, nearest, gained;
        /** The least that was still hoped for on the way there: with a best above that it would have been given up. */
        double hope;
        int i;
    }

    /** For each piece but the first: the best version, up to the piece reached, and the one under test, up to the piece got. */
    private final Mark[] marks = new Mark[PIECES], tryMarks = new Mark[PIECES];
    private int reached, got;

    {
        for (int i = 0; i < PIECES; i++) {
            marks[i] = new Mark();
            tryMarks[i] = new Mark();
        }
    }

    /**
     * Fly on from here: the score of it (how far it gets, less what coming near to blocks costs), minus infinity when it hits
     * something at once or can't get better than atLeast.
     *
     * @param stopAim 0: as the version under test says; else stop, aiming so far along the route: hitting something while still
     *                fast rules it out then
     * @param ticks   stop playing after so many
     * @param mark    not from the start, but from this piece of the best version on (its first move is this one's too); else null
     */
    private double play(double x, double y, double z, double vx, double vy, double vz, int at, double stopAim, int ticks, double atLeast, Mark mark) {
        boolean stopping = stopAim > 0;
        int i, k;
        played = 0;
        double v, room, here, way, hope, end = rs[n - 1];
        if (mark == null) {
            i = at;
            k = 0;
            near = gained = way = 0;
            nearest = Rooms.FAR;
            hope = Double.POSITIVE_INFINITY;
            v = Math.sqrt(vx * vx + vy * vy + vz * vz);
            room = rooms.around(x, y, z);
            here = project(i, x, y, z);
        }
        else {
            i = mark.i;
            k = got * PIECE - flown;
            x = mark.x;
            y = mark.y;
            z = mark.z;
            vx = mark.vx;
            vy = mark.vy;
            vz = mark.vz;
            v = mark.v;
            room = mark.room;
            here = mark.here;
            off = mark.off;
            way = mark.way;
            near = mark.near;
            nearest = mark.nearest;
            gained = mark.gained;
            hope = mark.hope;
            ax = aim.x;
            ay = aim.y;
            az = aim.z;
            mx = move.x;
            my = move.y;
            mz = move.z;
        }
        boolean hit = false;
        for (; k < ticks; k++) {
            double want, l;
            if (stopping) {
                want = SLOW;
                l = stopAim;
            }
            else {
                int piece = Math.min(PIECES - 1, (k + flown) / PIECE);
                if (piece > got) {
                    Mark m = tryMarks[got = piece];
                    m.i = i;
                    m.x = x;
                    m.y = y;
                    m.z = z;
                    m.vx = vx;
                    m.vy = vy;
                    m.vz = vz;
                    m.v = v;
                    m.room = room;
                    m.here = here;
                    m.off = off;
                    m.way = way;
                    m.near = near;
                    m.nearest = nearest;
                    m.gained = gained;
                    m.hope = hope;
                }
                want = Math.min(top, SPEED[trySpeed[piece]]);
                l = LOOK[tryLook[piece]];
                if (l == 0) l = want <= SLOW && v <= SLOW + 0.1 ? 1 : Math.max(2, v * v * lookAhead);
            }
            want = Math.min(want, Math.sqrt(endSpeed * endSpeed + 2 * endBrake * Math.max(0, end - here)));

            // aim at the point that far along the route; block by block: first get back onto it
            double s = here + (l > 1 || off < 0.01 ? l : 0);
            int j = Math.max(0, i - 1);
            while (j < n - 1 && rs[j] < s) j++;
            double tx = rx[j], ty = ry[j], tz = rz[j];
            if (j > 0 && rs[j] > s) {
                double t = (rs[j] - s) / (rs[j] - rs[j - 1]);
                tx += (rx[j - 1] - tx) * t;
                ty += (ry[j - 1] - ty) * t;
                tz += (rz[j - 1] - tz) * t;
            }
            double wx = tx - x, wy = ty - y, wz = tz - z, d = Math.sqrt(wx * wx + wy * wy + wz * wz);
            double f = d > want ? want / d : 1, h = Math.sqrt(wx * wx + wz * wz) * f;
            if (h > top) f *= top / h;
            if (Math.abs(wy) * f > topV) f *= topV / (Math.abs(wy) * f);
            wx *= f;
            wy *= f;
            wz *= f;

            // ... as far as the limits let us
            double len = Math.sqrt(wx * wx + wy * wy + wz * wz), lim = upTo(v);
            if (len > lim) {
                f = lim / len;
                wx *= f;
                wy *= f;
                wz *= f;
            }
            h = Math.sqrt(wx * wx + wz * wz);
            lim = upTo(Math.sqrt(vx * vx + vz * vz));
            if (h > lim) {
                wx *= lim / h;
                wz *= lim / h;
            }
            double cx = wx - vx, cy = wy - vy, cz = wz - vz, c = Math.sqrt(cx * cx + cy * cy + cz * cz);
            if (c > turn && v > freeBelow) {
                wx = vx + cx * turn / c;
                wy = vy + cy * turn / c;
                wz = vz + cz * turn / c;
            }
            vx = wx;
            vy = wy;
            vz = wz;
            if (k == 0) {
                ax = tx;
                ay = ty;
                az = tz;
                mx = vx;
                my = vy;
                mz = vz;
            }
            if (stopping) {
                moves[3 * k] = vx;
                moves[3 * k + 1] = vy;
                moves[3 * k + 2] = vz;
            }
            played = k + 1;

            v = Math.sqrt(vx * vx + vy * vy + vz * vz);
            // (nothing to look for when there is nothing in reach)
            boolean inReach = room < Math.abs(vx) + Math.abs(vy) + Math.abs(vz) + 0.5;
            if (inReach && hits(x, y, z, vx, vy, vz, room)) {
                if (k == 0 || stopping && v > SLOW + 0.1) return Double.NEGATIVE_INFINITY;
                // it would have to be stopped in time: as far as it gets, less the way that takes. The sooner it is there the better
                if (v > SLOW + 0.1) way -= v * v / (2 * turn);
                way += (ticks - 1 - k) * CREEP * LATER;
                hit = true;
                break;
            }
            x += vx;
            y += vy;
            z += vz;
            if (stopping && !there(x, z)) return Double.NEGATIVE_INFINITY;
            room = inReach ? legRoom : rooms.around(x, y, z); // (hits() has just looked there)
            if (room < nearest) nearest = room;
            double need = minDistance + (wallDistance - minDistance) * Math.min(1, v / fullSpeed);
            double weight = 1 - (1 - LATER) * k / ticks;
            if (room < need) near += (need - Math.max(0, room)) * weight;
            i = along(i, x, y, z, v);
            s = project(i, x, y, z);
            gained += s - here;
            way += (s - here) * weight;
            here = s;
            if (i >= n - 2) {
                way += (ticks - 1 - k) * v * LATER; // got to where the route ends for now: the sooner the better
                break;
            }
            double most = way - nearCost * near + (ticks - k) * top;
            if (most < atLeast) return Double.NEGATIVE_INFINITY;
            if (most < hope) hope = most;
        }
        return way - nearCost * near;
    }

    /** May the flight be here: is the chunk there? */
    private boolean there(double x, double z) {
        return !waitForChunks || space.loaded(Rooms.floor(x) >> 4, Rooms.floor(z) >> 4);
    }

    /**
     * Does this move touch anything? The game doesn't move in a straight line: first up or down, then along the longer of the
     * other two axes, then along the last one. A fast move past a corner can catch on it although the straight line is clear.
     */
    private boolean hits(double x, double y, double z, double vx, double vy, double vz, double room) {
        if (leg(x, y, z, 0, vy, 0, room)) return true;
        y += vy;
        if (Math.abs(vx) < Math.abs(vz)) return leg(x, y, z, 0, 0, vz, legRoom) || leg(x, y, z + vz, vx, 0, 0, legRoom);
        return leg(x, y, z, vx, 0, 0, legRoom) || leg(x + vx, y, z, 0, 0, vz, legRoom);
    }

    /** Room at the end of the last leg. */
    private double legRoom;

    /** Along one axis: in strides as long as there is room (given: the room at its start), in small steps next to blocks. */
    private boolean leg(double x, double y, double z, double vx, double vy, double vz, double room) {
        double len = Math.abs(vx + vy + vz), done = 0;
        legRoom = room;
        while (done < len) {
            done = Math.min(len, done + Math.max(0.55, legRoom - 0.4));
            double f = done / len, px = x + vx * f, py = y + vy * f, pz = z + vz * f;
            legRoom = rooms.around(px, py, pz);
            if (legRoom < 0.6 && rooms.touches(px, py, pz, margin)) return true;
        }
        return false;
    }

    /** The point of the route nearest to here, from point i on. */
    private int along(int i, double x, double y, double z, double v) {
        int best = i, to = Math.min(n - 1, i + 8 + (int) (v * 4));
        double bd = Double.MAX_VALUE;
        for (int j = i; j <= to; j++) {
            double d = sq(rx[j] - x) + sq(ry[j] - y) + sq(rz[j] - z);
            if (d < bd) {
                bd = d;
                best = j;
            }
        }
        return best;
    }

    /** How far along the route the point of it nearest to here is; near point i of it. Beyond its end it goes straight on. */
    private double project(int i, double x, double y, double z) {
        off = sq(rx[i] - x) + sq(ry[i] - y) + sq(rz[i] - z);
        double s = rs[i];
        for (int a = Math.max(0, i - 1); a <= i && a < n - 1; a++) {
            double dx = rx[a + 1] - rx[a], dy = ry[a + 1] - ry[a], dz = rz[a + 1] - rz[a], l2 = dx * dx + dy * dy + dz * dz;
            if (l2 < 1e-9) continue;
            double t = ((x - rx[a]) * dx + (y - ry[a]) * dy + (z - rz[a]) * dz) / l2;
            if (t <= 0 || t > 1 && a < n - 2) continue;
            double d = sq(rx[a] + dx * t - x) + sq(ry[a] + dy * t - y) + sq(rz[a] + dz * t - z);
            if (d < off) {
                off = d;
                s = rs[a] + t * Math.sqrt(l2);
            }
        }
        return s;
    }

    /** Squared distance from the route at the last project(). */
    private double off;

    private static double sq(double v) {
        return v * v;
    }
}

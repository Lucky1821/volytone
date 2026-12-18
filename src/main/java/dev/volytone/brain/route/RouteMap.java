package dev.volytone.brain.route;

import dev.volytone.brain.terrain.PredictedChunk;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The known Nether around a flight - chunks that loaded, also those left behind, and predicted ones - and the search for the
 * cheapest way through all of it at once ({@link #solve}). One thread only.
 */
final class RouteMap {
    private static final class Known {
        PredictedChunk blocks;
        /** {@link #COARSE}, {@link #FULL} or {@link #REAL}. */
        int level;
        /** Goes up when the blocks change enough to matter to the neighbours. */
        int version = 1;
        RouteChunk parts;
        /** What parts was made from: the versions of the chunk and its 8 neighbours. */
        final int[] madeFrom = new int[9];
    }

    private final Long2ObjectOpenHashMap<Known> known = new Long2ObjectOpenHashMap<>();
    private RouteChunk.Costs costs;
    private final RouteChunk.Scratch scratch = new RouteChunk.Scratch();

    RouteMap(RouteChunk.Costs costs) {
        this.costs = costs;
    }

    /** How much a chunk's blocks can be trusted: the quick prediction, the full one, or seen. */
    static final int COARSE = 0, FULL = 1, REAL = 2;

    static long key(int cx, int cz) {
        return (long) cx & 0xFFFFFFFFL | (long) cz << 32;
    }

    /** Other costs from now on: everything is worked out again with them. */
    void costs(RouteChunk.Costs costs) {
        if (costs.equals(this.costs)) return;
        this.costs = costs;
        for (Known k : known.values()) k.parts = null;
    }

    int size() {
        return known.size();
    }

    /** How many of the chunks have really been seen. */
    int realSize() {
        int n = 0;
        for (Known k : known.values()) if (k.level == REAL) n++;
        return n;
    }

    /** How many of the chunks are only known from the quick prediction. */
    int coarseSize() {
        int n = 0;
        for (Known k : known.values()) if (k.level == COARSE) n++;
        return n;
    }

    boolean isReal(int cx, int cz) {
        return level(cx, cz) == REAL;
    }

    /** {@link #COARSE}, {@link #FULL}, {@link #REAL}, or -1 when nothing is known. */
    int level(int cx, int cz) {
        Known k = known.get(key(cx, cz));
        return k == null ? -1 : k.level;
    }

    boolean has(int cx, int cz) {
        return known.containsKey(key(cx, cz));
    }

    /** A chunk as it loaded (real) or was predicted. A prediction never replaces the real one. */
    void put(PredictedChunk c, boolean real) {
        put(c, real ? REAL : FULL);
    }

    /** A chunk, trusted this much: it never replaces one that is trusted more. */
    void put(PredictedChunk c, int level) {
        long key = key(c.chunkX, c.chunkZ);
        Known k = known.get(key);
        if (k == null) known.put(key, k = new Known());
        else {
            if (k.level > level || k.blocks == c) return;
            if (differs(k.blocks, c)) k.version++;
            else {
                k.level = level;
                return; // as good as the same: nothing that rests on it has to be made again
            }
        }
        k.blocks = c;
        k.level = level;
    }

    /** Chunks around the place where a route leaves the known terrain, and how many of them to ask for. */
    private static final int ROUND_END = 4, MOST_WANTED = 81;

    /**
     * What to predict next for this route from this feet block.
     * <p>
     * [0], the quick prediction: the unknown chunks around the place where the route leaves the known terrain, nearest first,
     * the ones towards the goal a bit sooner. The way through the caves can leave what was predicted, and what comes after that
     * was only a guess: in the test flights the route promised a way out where there was none. Empty when there is no route,
     * or when it gets to the goal.
     * <p>
     * [1], the full prediction: the chunks the route goes through in its first {@code near} blocks, and those next to them,
     * that are only known from the quick one or not at all. The flight itself needs every block there.
     */
    long[][] wanted(RouteField f, int x, int y, int z, double near) {
        List<double[]> r = f.route(x, y, z, 4000);
        if (r.isEmpty()) return new long[][] {new long[0], new long[0]};
        it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet full = new it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet();
        double went = 0;
        for (int i = 0; i < r.size() && went <= near; i++) {
            double[] q = r.get(i);
            if (i > 0) went += Math.hypot(q[0] - r.get(i - 1)[0], q[2] - r.get(i - 1)[2]);
            int cx = (int) Math.floor(q[0]) >> 4, cz = (int) Math.floor(q[2]) >> 4;
            for (int d = 0; d < 9; d++) {
                int ax = cx + d / 3 - 1, az = cz + d % 3 - 1;
                if (level(ax, az) < FULL) full.add(key(ax, az));
            }
        }
        double[] end = r.get(r.size() - 1);
        double hx = f.tx - end[0], hz = f.tz - end[2], len = Math.hypot(hx, hz);
        if (len < 32) return new long[][] {new long[0], full.toLongArray()};
        int cx = (int) Math.floor(end[0]) >> 4, cz = (int) Math.floor(end[2]) >> 4;
        List<double[]> out = new ArrayList<>();
        for (int i = cx - ROUND_END; i <= cx + ROUND_END; i++) {
            for (int j = cz - ROUND_END; j <= cz + ROUND_END; j++) {
                if (has(i, j)) continue;
                double dx = i * 16 + 8 - end[0], dz = j * 16 + 8 - end[2];
                out.add(new double[] {Math.hypot(dx, dz) - 0.5 * (dx * hx + dz * hz) / len, i, j});
            }
        }
        out.sort(java.util.Comparator.comparingDouble(q -> q[0]));
        long[] keys = new long[Math.min(MOST_WANTED, out.size())];
        for (int i = 0; i < keys.length; i++) keys[i] = key((int) out.get(i)[1], (int) out.get(i)[2]);
        return new long[][] {keys, full.toLongArray()};
    }

    void remove(int cx, int cz) {
        known.remove(key(cx, cz));
    }

    /** Forget everything that was only predicted: the seed was wrong, or there is another one now. */
    void dropPredicted() {
        known.values().removeIf(k -> k.level != REAL);
    }

    /**
     * Keep at most max chunks. Those more than back chunks behind go first, as the search never looks at them; then what lies
     * ahead (heading: hx hz) counts as four times nearer than what lies behind or to the side: the chunks seen on the way
     * would otherwise fill all the room, and push out the predicted ones the route needs.
     */
    void trim(int pcx, int pcz, double hx, double hz, int max, double back) {
        if (known.size() <= max) return;
        if (hx != 0 || hz != 0) known.keySet().removeIf((long key) -> ((int) key - pcx) * hx + ((int) (key >> 32) - pcz) * hz < -back);
        if (known.size() <= max) return;
        double[] order = new double[known.size()];
        int n = 0;
        for (long key : known.keySet()) order[n++] = away(key, pcx, pcz, hx, hz);
        Arrays.sort(order);
        double limit = order[max - 1];
        known.keySet().removeIf((long key) -> away(key, pcx, pcz, hx, hz) > limit);
    }

    private static double away(long key, int pcx, int pcz, double hx, double hz) {
        double dx = (int) key - pcx, dz = (int) (key >> 32) - pcz;
        double along = dx * hx + dz * hz;
        if (hx == 0 && hz == 0) return Math.hypot(dx, dz);
        return Math.abs(-dx * hz + dz * hx) + (along < 0 ? -along : along / 4);
    }

    private static boolean differs(PredictedChunk a, PredictedChunk b) {
        int d = 0;
        for (int y = 0; y < PredictedChunk.HEIGHT; y++) {
            for (int z = 0; z < 16; z++) {
                d += Integer.bitCount((a.solidRow(y, z) | a.lavaRow(y, z)) ^ (b.solidRow(y, z) | b.lavaRow(y, z)));
                if (d > 8) return true;
            }
        }
        return false;
    }

    /** The chunk's parts, made again when it or a neighbour has changed. */
    private RouteChunk parts(Known k, int cx, int cz) {
        PredictedChunk[] around = new PredictedChunk[9];
        boolean same = k.parts != null;
        for (int i = 0; i < 9; i++) {
            Known n = known.get(key(cx + i / 3 - 1, cz + i % 3 - 1));
            int v = n == null ? 0 : n.version;
            around[i] = n == null ? null : n.blocks;
            if (k.madeFrom[i] != v) {
                k.madeFrom[i] = v;
                same = false;
            }
        }
        if (!same) {
            k.parts = RouteChunk.of(around, costs, scratch);
            made++;
        }
        return k.parts;
    }

    // ---------------------------------------------------------------- the search

    /** What one search did, for the status line and the tests. */
    int made, nodes;
    long makeNanos, solveNanos;

    private static final int[] DX = {1, -1, 0, 0, 0, 0}, DY = {0, 0, 1, -1, 0, 0}, DZ = {0, 0, 0, 0, 1, -1};

    // the field being made
    private int x0, z0, nx, nz;
    private RouteChunk[] chunks;
    private float[][] dist;
    private int[][] next;
    private Int2LongOpenHashMap spotOf;
    /** Extra cost of each part (null: none in that chunk), from the dead ends to keep away from. */
    private float[][] pen;
    /** Dead ends to keep away from: x, y, z, radius, cost (blocks of way at the middle, down to 0 at the radius) for each. */
    private double[] avoid = new double[0];

    /** The rough map of the terrain all around, for where the known terrain ends (null: none, guess from the distance). */
    private FarMap farMap;

    void far(FarMap m) {
        farMap = m;
    }

    /** The dead ends to keep away from from now on (5 numbers each, see {@link #avoid}). */
    void avoid(double[] a) {
        avoid = a == null ? new double[0] : a;
    }

    /** Make {@link #pen} for the chunks being searched. */
    private void penalties() {
        pen = null;
        for (int i = 0; i + 4 < avoid.length; i += 5) {
            double ax = avoid[i], ay = avoid[i + 1], az = avoid[i + 2], r = avoid[i + 3], cost = avoid[i + 4];
            if (!(r > 0) || !(cost > 0)) continue;
            for (int cx = (int) Math.floor((ax - r) / 16); cx <= (int) Math.floor((ax + r) / 16); cx++) {
                for (int cz = (int) Math.floor((az - r) / 16); cz <= (int) Math.floor((az + r) / 16); cz++) {
                    int s = slot(cx, cz);
                    if (s < 0 || chunks[s] == null) continue;
                    RouteChunk c = chunks[s];
                    for (int p = 0; p < c.parts(); p++) {
                        double d = Math.sqrt(sq(cx * 16 + c.px[p] - ax) + sq(c.py[p] - ay) + sq(cz * 16 + c.pz[p] - az));
                        if (d >= r) continue;
                        if (pen == null) pen = new float[chunks.length][];
                        if (pen[s] == null) pen[s] = new float[c.parts()];
                        pen[s][p] += (float) (cost * (1 - d / r));
                    }
                }
            }
        }
    }

    private static double sq(double v) {
        return v * v;
    }

    /**
     * Work out the cost to go from everywhere to the goal.
     *
     * @param px       the player, and from where distances are counted
     * @param maxSide  chunks further than this (in blocks) from the line player - goal are left out, as are those more than
     *                 maxBack behind and maxAhead in front of the player
     * @param perBlock what a block of the way costs on average: what turns a cost into blocks
     * @param unknown  how many times that a block costs where nothing is known
     * @param goalY    feet height of the goal, or NaN when any height will do
     * @param spots    the feet blocks (BlockPos.asLong) any of which will do as the goal, and what is wrong with each in blocks of
     *                 way; null while they aren't known. The route ends at the one that is cheapest to get to, all in all
     * @param leave    cost of leaving the known terrain, in blocks; leaveSide more where that isn't the end of the predicted
     *                 band but its side (further than bandHalf from its middle; NaN: there is no band). Its middle is
     *                 bandSide to the right of the line player - goal
     * @param beyond   how much more than the player's own place (in blocks) costs are worked out
     */
    RouteField solve(double px, double py, double pz, double tx, double tz, double goalY, long[] spots, float[] spotCosts, double maxSide, double maxBack, double maxAhead, double perBlock, double unknown, double leave,
                     double leaveSide, double bandHalf, double bandSide, double beyond) {
        long t0 = System.nanoTime();
        made = nodes = 0;
        double hx = tx - px, hz = tz - pz, len = Math.hypot(hx, hz);
        if (len > 1e-6) {
            hx /= len;
            hz /= len;
        }
        List<long[]> use = new ArrayList<>();
        int x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
        x0 = z0 = Integer.MAX_VALUE;
        for (long key : known.keySet()) {
            int cx = (int) key, cz = (int) (key >> 32);
            double dx = cx * 16 + 8 - px, dz = cz * 16 + 8 - pz, along = dx * hx + dz * hz, side = Math.abs(-dx * hz + dz * hx);
            if (along < -maxBack || along > maxAhead || side > maxSide) continue;
            use.add(new long[] {cx, cz});
            x0 = Math.min(x0, cx);
            z0 = Math.min(z0, cz);
            x1 = Math.max(x1, cx);
            z1 = Math.max(z1, cz);
        }
        if (use.isEmpty()) return null;
        nx = x1 - x0 + 1;
        nz = z1 - z0 + 1;
        chunks = new RouteChunk[nx * nz];
        dist = new float[nx * nz][];
        next = new int[nx * nz][];
        for (long[] c : use) {
            int cx = (int) c[0], cz = (int) c[1], s = (cx - x0) * nz + cz - z0;
            chunks[s] = parts(known.get(key(cx, cz)), cx, cz);
            dist[s] = new float[chunks[s].parts()];
            next[s] = new int[chunks[s].parts()];
            Arrays.fill(dist[s], Float.POSITIVE_INFINITY);
            Arrays.fill(next[s], -1);
        }
        penalties();
        long t1 = System.nanoTime();

        // distances are counted from a point well beyond the known terrain's nearest edge to the goal, so no cost is below 0
        double reach = 0;
        for (long[] c : use) reach = Math.max(reach, Math.hypot(c[0] * 16 + 8 - px, c[1] * 16 + 8 - pz) + 24);
        double base = Math.max(0, len - reach);

        clearOpen();
        int gcx = (int) Math.floor(tx / 16), gcz = (int) Math.floor(tz / 16), gs = slot(gcx, gcz);
        spotOf = new Int2LongOpenHashMap();
        spotOf.defaultReturnValue(RouteField.NOWHERE);
        boolean toGoal = spots != null ? seedSpots(spots, spotCosts) : gs >= 0 && chunks[gs] != null && seedGoal(gs, tx - gcx * 16, tz - gcz * 16, goalY);
        leave *= perBlock;
        // (with the goal in known terrain, leaving that is the last resort: nobody knows how much longer the way round is)
        double far = perBlock * unknown;
        if (toGoal) seedEdges(px, pz, hx, hz, tx, tz, base, 2 * far, leave + leaveSide * perBlock, 0, Double.NaN, 0);
        else seedEdges(px, pz, hx, hz, tx, tz, base, far, leave, leaveSide * perBlock, bandHalf, bandSide);
        double limit = run(px, py, pz, beyond * perBlock);
        RouteField f = new RouteField(x0, z0, nx, nz, chunks, dist, next, tx, tz, spots, spotOf, perBlock, far, leave, base, limit, toGoal);
        f.farMap(farMap);
        chunks = null;
        dist = null;
        next = null;
        spotOf = null;
        pen = null;
        makeNanos = t1 - t0;
        solveNanos = System.nanoTime() - t1;
        return f;
    }

    private int slot(int cx, int cz) {
        int i = cx - x0, j = cz - z0;
        return i < 0 || j < 0 || i >= nx || j >= nz ? -1 : i * nz + j;
    }

    /** The way ends at any of these. False when none of them is in an open place of known terrain. */
    private boolean seedSpots(long[] spots, float[] costs) {
        boolean any = false;
        for (int i = 0; i < spots.length; i++) {
            int x = BlockPos.unpackLongX(spots[i]), y = BlockPos.unpackLongY(spots[i]), z = BlockPos.unpackLongZ(spots[i]), s = slot(x >> 4, z >> 4);
            int p = s < 0 || chunks[s] == null ? -1 : chunks[s].partAt(x & 15, y, z & 15);
            if (p < 0) continue;
            if (costs[i] < dist[s][p]) spotOf.put(s << RouteField.PART_BITS | p, spots[i]);
            offer(s, p, costs[i], RouteField.ARRIVED);
            any = true;
        }
        return any;
    }

    /** The goal's own chunk is known: the way ends there, or as near to it as that chunk has any room. False when it has none. */
    private boolean seedGoal(int s, double gx, double gz, double gy) {
        RouteChunk c = chunks[s];
        boolean any = false;
        for (int pass = 0; pass < 2 && !any; pass++) {
            for (int p = 0; p < c.parts(); p++) {
                int cell = c.cellOf[p];
                boolean there = (cell & 3) == (int) gx >> 2 && (cell >> 2 & 3) == (int) gz >> 2 && (Double.isNaN(gy) || Math.abs((cell >> 4 << 2) + 2 - gy) <= 6);
                if (pass == 0 && !there) continue;
                double d = RouteField.step(c.px[p] - gx, Double.isNaN(gy) ? 0 : c.py[p] - gy, c.pz[p] - gz, 0);
                offer(s, p, pass == 0 ? d : 4 * d, RouteField.ARRIVED);
                any = true;
            }
        }
        return any;
    }

    /** Wherever the known terrain ends, a way can go on: what is left from there is guessed from the distance. */
    private void seedEdges(double px, double pz, double hx, double hz, double tx, double tz, double base, double perBlock, double leave, double leaveSide, double bandHalf, double bandSide) {
        for (int s = 0; s < chunks.length; s++) {
            RouteChunk c = chunks[s];
            if (c == null) continue;
            int cx = x0 + s / nz, cz = z0 + s % nz;
            for (int d = 0; d < 6; d++) {
                if (DY[d] != 0) continue;
                int n = slot(cx + DX[d], cz + DZ[d]);
                if (n >= 0 && chunks[n] != null) continue;
                double bx = (cx + DX[d]) * 16 + 8 - px, bz = (cz + DZ[d]) * 16 + 8 - pz, out = leave;
                if (Math.abs(-bx * hz + bz * hx - bandSide) > bandHalf) out += leaveSide; // (never with NaN)
                long face = DX[d] > 0 ? RouteChunk.X_HI : DX[d] < 0 ? RouteChunk.X_LO : DZ[d] > 0 ? RouteChunk.Z_HI : RouteChunk.Z_LO;
                for (int p = 0; p < c.parts(); p++) {
                    int cell = c.cellOf[p], x = cell & 3, z = cell >> 2 & 3;
                    if (DX[d] > 0 && x != 3 || DX[d] < 0 && x != 0 || DZ[d] > 0 && z != 3 || DZ[d] < 0 && z != 0 || (c.mask[p] & face) == 0) continue;
                    double rest = Double.NaN;
                    if (farMap != null) rest = farMap.toGoal(cx * 16.0 + c.px[p] + DX[d] * 6, c.py[p], cz * 16.0 + c.pz[p] + DZ[d] * 6);
                    // (the rough map knows what is to the side too: no extra for leaving the band there)
                    if (rest == rest) offer(s, p, perBlock * Math.max(0, rest + 6 - base) + leave, -1);
                    else offer(s, p, perBlock * ((farMap != null ? FarMap.OUTSIDE : 1) * Math.hypot(cx * 16.0 + c.px[p] - tx, cz * 16.0 + c.pz[p] - tz) - base) + out, -1);
                }
            }
        }
    }

    /**
     * Dijkstra from the ends backwards: face to face, and diagonally where the cell in between is open. Once it has come to
     * the player it only goes on a little (beyond): what costs much more than the place we are at is of no use.
     *
     * @return costs from here on were not worked out to the end
     */
    private double run(double px, double py, double pz, double beyond) {
        int at = slot((int) Math.floor(px / 16), (int) Math.floor(pz / 16)), atPart = -1;
        if (at >= 0 && chunks[at] != null) atPart = near(chunks[at], Math.floorMod((int) Math.floor(px), 16), (int) Math.floor(py), Math.floorMod((int) Math.floor(pz), 16));
        double limit = Double.MAX_VALUE, last = 0;
        for (int e; (e = poll()) >= 0; ) {
            float d = chainCost[e];
            int id = chainNode[e], s = id >>> RouteField.PART_BITS, p = id & RouteField.PART_MASK;
            if (d > limit) return limit;
            if (d > dist[s][p]) continue;
            if (s == at && p == atPart) limit = d + beyond;
            nodes++;
            last = d;
            RouteChunk c = chunks[s];
            int cell = c.cellOf[p];
            for (int i = 0; i < 6; i++) {
                int x = (cell & 3) + DX[i], z = (cell >> 2 & 3) + DZ[i], y = (cell >> 4) + DY[i];
                if (y < 0 || y > 31) continue;
                int ox = 0, oz = 0, s2 = s;
                if ((x | z) >> 2 != 0) {
                    ox = x >> 2;
                    oz = z >> 2;
                    s2 = beside(s, ox, oz);
                    if (s2 < 0) continue;
                }
                RouteChunk c2 = chunks[s2];
                int cell2 = y << 4 | (z & 3) << 2 | x & 3;
                for (int q = c2.first[cell2]; q < c2.first[cell2 + 1]; q++) {
                    long touch = touch(i, c.mask[p], c2.mask[q]);
                    if (touch == 0) continue;
                    double squeeze = costs.squeeze(Long.bitCount(touch));
                    relax(d, id, c, p, s2, c2, q, ox, oz, (c.extra[p] + c2.extra[q]) / 2, squeeze);
                    // round the corner
                    for (int j = i < 2 ? 2 : 0; j < 6; j++) {
                        if (j >> 1 == i >> 1) continue;
                        int x3 = (x & 3) + DX[j], z3 = (z & 3) + DZ[j], y3 = y + DY[j];
                        if (y3 < 0 || y3 > 31) continue;
                        int ox3 = ox, oz3 = oz, s3 = s2;
                        if ((x3 | z3) >> 2 != 0) {
                            ox3 += x3 >> 2;
                            oz3 += z3 >> 2;
                            s3 = beside(s2, x3 >> 2, z3 >> 2);
                            if (s3 < 0) continue;
                        }
                        RouteChunk c3 = chunks[s3];
                        int cell3 = y3 << 4 | (z3 & 3) << 2 | x3 & 3;
                        for (int r = c3.first[cell3]; r < c3.first[cell3 + 1]; r++) {
                            if (dist[s3][r] <= d) continue;
                            touch = touch(j, c2.mask[q], c3.mask[r]);
                            if (touch != 0) relax(d, id, c, p, s3, c3, r, ox3, oz3, (c.extra[p] + 2 * c2.extra[q] + c3.extra[r]) / 4, Math.max(squeeze, costs.squeeze(Long.bitCount(touch))));
                        }
                    }
                }
            }
        }
        return last + 1;
    }

    /** The part at this block, or the first one in its cell when the block itself isn't open. -1: none. */
    private static int near(RouteChunk c, int x, int y, int z) {
        int p = c.partAt(x, y, z);
        if (p >= 0 || y < 0 || y >= PredictedChunk.HEIGHT) return p;
        int cell = RouteChunk.cell(x, y, z);
        return c.first[cell] < c.first[cell + 1] ? c.first[cell] : -1;
    }

    /** The slot of a neighbouring chunk, -1 when nothing is known there. */
    private int beside(int s, int dx, int dz) {
        int i = s / nz + dx, j = s % nz + dz;
        if (i < 0 || j < 0 || i >= nx || j >= nz) return -1;
        int n = i * nz + j;
        return chunks[n] == null ? -1 : n;
    }

    /** The places where the blocks of a and of b, its neighbour in direction i, touch: a bit for each. */
    private static long touch(int i, long a, long b) {
        return switch (i) {
            case 0 -> (a & RouteChunk.X_HI) >>> 3 & b;
            case 1 -> (b & RouteChunk.X_HI) >>> 3 & a;
            case 2 -> a >>> 48 & b;
            case 3 -> b >>> 48 & a;
            case 4 -> (a & RouteChunk.Z_HI) >>> 12 & b;
            default -> (b & RouteChunk.Z_HI) >>> 12 & a;
        };
    }

    private void relax(float d, int id, RouteChunk a, int p, int s, RouteChunk b, int q, int ox, int oz, double extra, double squeeze) {
        if (dist[s][q] <= d) return;
        float[] ps = pen == null ? null : pen[s];
        offer(s, q, d + squeeze + (ps == null ? 0 : ps[q]) + RouteField.step(b.px[q] + ox * 16 - a.px[p], b.py[q] - a.py[p], b.pz[q] + oz * 16 - a.pz[p], extra), id);
    }

    private void offer(int s, int p, double d, int from) {
        float f = (float) d;
        if (f >= dist[s][p]) return;
        dist[s][p] = f;
        next[s][p] = from;
        push(f, s << RouteField.PART_BITS | p);
    }

    // The open list: nodes sorted into buckets one cost unit wide, as chains through three arrays. Two neighbouring parts are
    // at least a block apart, so nothing taken from a bucket can still get cheaper through another one of the same bucket.

    private int[] bucket = new int[1 << 14], chainNode = new int[1 << 16], chainNext = new int[1 << 16];
    private float[] chainCost = new float[1 << 16];
    private int lowest, highest, used, free;

    private void clearOpen() {
        Arrays.fill(bucket, -1);
        lowest = 0;
        highest = -1;
        used = 0;
        free = -1;
    }

    private void push(float cost, int node) {
        int b = (int) cost;
        if (b >= bucket.length) {
            int old = bucket.length;
            bucket = Arrays.copyOf(bucket, Math.max(b + 1, old * 2));
            Arrays.fill(bucket, old, bucket.length, -1);
        }
        int e = free;
        if (e >= 0) free = chainNext[e];
        else {
            if (used == chainNode.length) {
                chainNode = Arrays.copyOf(chainNode, used * 2);
                chainNext = Arrays.copyOf(chainNext, used * 2);
                chainCost = Arrays.copyOf(chainCost, used * 2);
            }
            e = used++;
        }
        chainNode[e] = node;
        chainCost[e] = cost;
        chainNext[e] = bucket[b];
        bucket[b] = e;
        if (b > highest) highest = b;
    }

    /** The next chain entry (its node and cost stay readable until the next push), -1 when there is none. */
    private int poll() {
        while (lowest <= highest) {
            int e = bucket[lowest];
            if (e < 0) {
                lowest++;
                continue;
            }
            bucket[lowest] = chainNext[e];
            chainNext[e] = free;
            free = e;
            return e;
        }
        return -1;
    }
}

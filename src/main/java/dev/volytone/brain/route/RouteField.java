package dev.volytone.brain.route;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;

import java.util.ArrayList;
import java.util.List;

/**
 * What the long route comes down to: for every open place of the known terrain, what it still costs to get to the goal from
 * there. Where the known terrain ends the rest is guessed from the distance, so a field always says something useful.
 * <p>
 * Never changes once made: worked out on the planner's thread, then read on the game thread by the block by block search (as
 * its idea of "how far still"), by the check that a flight gets on, and for drawing.
 */
public final class RouteField {
    /** Node number = chunk slot << PART_BITS | part. */
    static final int PART_BITS = 12, PART_MASK = (1 << PART_BITS) - 1;
    static final int ARRIVED = -2;
    private static final int H = 128;

    final int x0, z0, nx, nz;
    final RouteChunk[] chunks;
    /** Cost to go of each part, infinite where there is no way; without {@link #base}. */
    final float[][] dist;
    /** The part to go to next, -1 where the route leaves the known terrain, {@link #ARRIVED} where it ends at the goal. */
    final int[][] next;
    final double tx, tz;
    /** The feet blocks (BlockPos.asLong) any of which will do as the goal, null when they weren't known yet. */
    final long[] spots;
    /** Which of them a part with {@link #ARRIVED} stands for. */
    private final Int2LongOpenHashMap spotOf;
    /** {@link #arrival}: none of them. */
    public static final long NOWHERE = Long.MIN_VALUE;
    /** What a block of the way costs on average, what one costs in terrain nobody knows yet, and what it costs to leave the known terrain at all. */
    final double perBlock, far, leave;
    /** Distance to the goal that counts as 0: the numbers stay small (and exact) however far the goal is. */
    final double base;
    /** Costs were worked out up to here: places that lead nowhere, or cost a lot more than where the player was, count as this. */
    final double dead;
    final boolean toGoal;

    /** The chunk asked about last, and its slot: neighbouring blocks are asked for one after the other. One object, so that two threads (game, path search) can't mix up each other's. */
    private record Last(int cx, int cz, int slot) {}
    private Last last = new Last(Integer.MIN_VALUE, 0, -1);

    RouteField(int x0, int z0, int nx, int nz, RouteChunk[] chunks, float[][] dist, int[][] next, double tx, double tz, long[] spots, Int2LongOpenHashMap spotOf, double perBlock, double far,
               double leave, double base, double dead, boolean toGoal) {
        this.x0 = x0;
        this.z0 = z0;
        this.nx = nx;
        this.nz = nz;
        this.chunks = chunks;
        this.dist = dist;
        this.next = next;
        this.tx = tx;
        this.tz = tz;
        this.spots = spots;
        this.spotOf = spotOf;
        this.perBlock = perBlock;
        this.far = far;
        this.leave = leave;
        this.base = base;
        this.dead = dead;
        this.toGoal = toGoal;
    }

    private int slot(int cx, int cz) {
        int i = cx - x0, j = cz - z0;
        return i < 0 || j < 0 || i >= nx || j >= nz ? -1 : i * nz + j;
    }

    /** What an average block of the way costs: turns a cost into blocks. */
    public double perBlock() {
        return perBlock;
    }

    /** Is this chunk part of the terrain the route was worked out on? */
    public boolean knows(int cx, int cz) {
        int s = slot(cx, cz);
        return s >= 0 && chunks[s] != null;
    }

    /** Was it worked out for these spots to arrive at? */
    public boolean isFor(long[] spots) {
        return this.spots == spots && spots != null;
    }

    /** The spot the route from this feet block arrives at, {@link #NOWHERE} when it gets to none of them through known terrain. */
    public long arrival(int x, int y, int z) {
        int s = slot(x >> 4, z >> 4), p = s < 0 || chunks[s] == null ? -1 : chunks[s].partAt(x & 15, y, z & 15);
        if (p < 0 || dist[s][p] >= dead) return NOWHERE;
        int n;
        while ((n = next[s][p]) >= 0) {
            s = n >>> PART_BITS;
            p = n & PART_MASK;
        }
        return n == ARRIVED ? spotOf.get(s << PART_BITS | p) : NOWHERE;
    }

    /** Can the goal (or the edge of the known terrain) be reached from this feet block, as far as the route was worked out? */
    public boolean reachable(int x, int y, int z) {
        return cost(x, y, z) < dead;
    }

    /**
     * What it costs from this feet block to the goal. {@link #dead} (or more) for a place with no way on. Any thread.
     * Comparable between places of one field, not between two fields.
     */
    public double cost(int x, int y, int z) {
        int cx = x >> 4, cz = z >> 4;
        Last l = last;
        if (l.cx() != cx || l.cz() != cz) last = l = new Last(cx, cz, slot(cx, cz));
        int s = l.slot();
        RouteChunk c = s < 0 ? null : chunks[s];
        if (c == null) return outside(x + 0.5, y + 0.5, z + 0.5);
        int lx = x & 15, lz = z & 15;
        int p = c.partAt(lx, y, lz);
        if (p >= 0 && dist[s][p] < dead) {
            int n = next[s][p];
            double fx = lx + 0.5, fy = y + 0.5, fz = lz + 0.5;
            if (n < 0) return dist[s][p] + step(fx - c.px[p], fy - c.py[p], fz - c.pz[p], c.extra[p]);
            int s2 = n >>> PART_BITS, p2 = n & PART_MASK;
            RouteChunk c2 = chunks[s2];
            double qx = c2.px[p2] + (s2 / nz - s / nz) * 16, qy = c2.py[p2], qz = c2.pz[p2] + (s2 % nz - s % nz) * 16, extra = (c.extra[p] + c2.extra[p2]) / 2;
            // the way to the next part from here, instead of from the middle of this one
            return dist[s][p] + step(fx - qx, fy - qy, fz - qz, extra) - step(c.px[p] - qx, c.py[p] - qy, c.pz[p] - qz, extra);
        }
        // a 1-high gap, a block somebody took away since: go by what is right next to it
        double best = dead;
        for (int d = 0; d < 7; d++) {
            int bx = x + (d == 1 ? 1 : d == 2 ? -1 : 0), by = y + (d == 3 ? 1 : d == 4 ? -1 : 0), bz = z + (d == 5 ? 1 : d == 6 ? -1 : 0);
            int bs = slot(bx >> 4, bz >> 4);
            if (bs < 0 || chunks[bs] == null) continue;
            RouteChunk b = chunks[bs];
            if (by < 0 || by >= H) continue;
            int cell = RouteChunk.cell(bx & 15, by, bz & 15);
            for (int q = b.first[cell]; q < b.first[cell + 1]; q++) {
                if (dist[bs][q] >= dead) continue;
                double v = dist[bs][q] + 8 + step((bx & 15) + 0.5 - b.px[q], by + 0.5 - b.py[q], (bz & 15) + 0.5 - b.pz[q], b.extra[q]);
                best = Math.min(best, v);
            }
        }
        return best;
    }

    /** What a block costs extra here by the route's own estimate, NaN where it isn't open. */
    public double extraAt(int x, int y, int z) {
        int s = slot(x >> 4, z >> 4);
        int p = s < 0 || chunks[s] == null ? -1 : chunks[s].partAt(x & 15, y, z & 15);
        return p < 0 ? Double.NaN : chunks[s].extra[p];
    }

    private double outside(double x, double y, double z) {
        FarMap m = farMap;
        if (m != null) {
            double rest = m.toGoal(x, y, z);
            // (as RouteMap.seedEdges: by the rough map, and outside of it never cheaper than inside)
            return rest == rest ? far * Math.max(0, rest - base) + leave : far * (FarMap.OUTSIDE * Math.hypot(x - tx, z - tz) - base) + leave;
        }
        return far * (Math.hypot(x - tx, z - tz) - base) + leave;
    }

    /** The rough map the edges were priced with, if any: where the route knows nothing, costs come from it. */
    private FarMap farMap;

    void farMap(FarMap m) {
        farMap = m;
    }

    /** Does it have a rough idea of the terrain beyond what it knows (so it can guide a search that starts out there)? */
    public boolean roughBeyond() {
        return farMap != null && farMap.ready();
    }

    /** A straight piece of the way: its length, plus what every block of it costs extra. */
    static double step(double dx, double dy, double dz, double extra) {
        return Math.sqrt(dx * dx + dy * dy + dz * dz) + extra * Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
    }

    /** The route from here on, as points (x, y, z) about 4 blocks apart, up to max of them. Empty when there is none. */
    public List<double[]> route(int x, int y, int z, int max) {
        List<double[]> out = new ArrayList<>();
        int s = slot(x >> 4, z >> 4);
        if (s < 0 || chunks[s] == null) return out;
        int p = chunks[s].partAt(x & 15, y, z & 15);
        if (p < 0 || dist[s][p] >= dead) return out;
        while (out.size() < max) {
            RouteChunk c = chunks[s];
            out.add(new double[] {(x0 + s / nz) * 16.0 + c.px[p], c.py[p], (z0 + s % nz) * 16.0 + c.pz[p]});
            int n = next[s][p];
            if (n < 0) break;
            s = n >>> PART_BITS;
            p = n & PART_MASK;
        }
        return out;
    }
}

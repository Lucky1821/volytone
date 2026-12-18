package dev.volytone.brain.terrain.gen;

import it.unimi.dsi.fastutil.longs.Long2ByteLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import net.minecraft.util.math.BlockPos;

/**
 * Where the lava of a spring runs once its chunk has been loaded for a while: the rules of {@code FlowableFluid} with the
 * Nether's values (one level lost per block, looks 4 blocks away for a way down), on the predicted blocks, without touching
 * them. The falls are what matters for a flight: a column of lava from the ceiling down to the lava sea.
 */
final class LavaFlow {
    /** What a cell holds: lava can't go there, it can, or a source is there already. */
    static final int BLOCKED = -1, OPEN = 0, SOURCE = 9;
    private static final int FALLING = 8, MAX_STEPS = 6000, LOOK = 4;

    interface Cells {
        /** {@link #BLOCKED} (also where nothing is known), {@link #OPEN} or {@link #SOURCE}. */
        int at(int x, int y, int z);
    }
    private static final int[] DX = {0, 1, 0, -1}, DZ = {-1, 0, 1, 0}; // the opposite of d is d ^ 2

    private final Cells world;
    private final Long2ByteLinkedOpenHashMap flow = new Long2ByteLinkedOpenHashMap(); // what ran: 1-7 to the sides, 8 falling
    private final LongArrayFIFOQueue ticks = new LongArrayFIFOQueue();

    LavaFlow(Cells world) {
        this.world = world;
    }

    /** Every cell the lava of these springs ends up in (the springs themselves are already blocks of the world). */
    long[] run(long[] springs) {
        for (long s : springs) ticks.enqueue(s);
        for (int n = 0; n < MAX_STEPS && !ticks.isEmpty(); n++) {
            long l = ticks.dequeueLong();
            tick(BlockPos.unpackLongX(l), BlockPos.unpackLongY(l), BlockPos.unpackLongZ(l));
        }
        return flow.keySet().toLongArray();
    }

    /** BLOCKED, OPEN, or the lava there (1-7, FALLING, SOURCE). */
    private int at(int x, int y, int z) {
        byte f = flow.get(BlockPos.asLong(x, y, z));
        return f != 0 ? f : world.at(x, y, z);
    }

    private static int level(int lava) {
        return Math.min(lava, 8);
    }

    private void tick(int x, int y, int z) {
        int here = at(x, y, z);
        if (here <= 0) return;
        if (here != SOURCE) {
            int now = updated(x, y, z);
            if (now > 0 && now != here) set(x, y, z, here = now);
        }
        int below = at(x, y - 1, z);
        if (below == 0) {
            set(x, y - 1, z, FALLING);
            return;
        }
        if (here != SOURCE && below > 0) return; // runs into the lava below
        int out = here == FALLING ? 7 : level(here) - 1;
        if (out <= 0) return;
        // to the sides with the shortest way down
        int best = 1000, dirs = 0;
        for (int d = 0; d < 4; d++) {
            int nx = x + DX[d], nz = z + DZ[d], n = at(nx, y, nz);
            if (n < 0 || n == SOURCE) continue;
            int way = at(nx, y - 1, nz) >= 0 ? 0 : wayDown(nx, y, nz, 1, d ^ 2);
            if (way < best) {
                best = way;
                dirs = 0;
            }
            if (way == best && n == 0) dirs |= 1 << d;
        }
        for (int d = 0; d < 4; d++) {
            if ((dirs & 1 << d) == 0) continue;
            int nx = x + DX[d], nz = z + DZ[d], lvl = updated(nx, y, nz);
            if (lvl > 0) set(nx, y, nz, lvl);
        }
    }

    private int wayDown(int x, int y, int z, int dist, int from) {
        int best = 1000;
        for (int d = 0; d < 4; d++) {
            if (d == from) continue;
            int nx = x + DX[d], nz = z + DZ[d], n = at(nx, y, nz);
            if (n < 0 || n == SOURCE) continue;
            if (at(nx, y - 1, nz) >= 0) return dist;
            if (dist < LOOK) best = Math.min(best, wayDown(nx, y, nz, dist + 1, d ^ 2));
        }
        return best;
    }

    /** The lava a cell gets from its neighbours. */
    private int updated(int x, int y, int z) {
        if (at(x, y + 1, z) > 0) return FALLING;
        int max = 0;
        for (int d = 0; d < 4; d++) max = Math.max(max, level(at(x + DX[d], y, z + DZ[d])));
        return max - 1;
    }

    private void set(int x, int y, int z, int lava) {
        flow.put(BlockPos.asLong(x, y, z), (byte) lava);
        ticks.enqueue(BlockPos.asLong(x, y, z));
        for (int d = 0; d < 4; d++) {
            long n = BlockPos.asLong(x + DX[d], y, z + DZ[d]);
            if (flow.containsKey(n)) ticks.enqueue(n); // its neighbours take the change into account
        }
    }
}

package dev.volytone.brain.pathing;

import net.minecraft.util.math.BlockPos;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The way on foot to a block to take off from. 6b6t opens an elytra only after a jump off a block: not for someone standing in
 * a fire or coming up out of lava. So out of the fire first, then jump.
 * <p>
 * No world in here, only questions about it, so it can be tested.
 */
public final class SafeGround {
    public interface Cells {
        /** Nothing solid and no lava in this block (a fire is open: one can walk through it). */
        boolean open(int x, int y, int z);

        /** Solid: one can stand on it. */
        boolean floor(int x, int y, int z);

        /** A fire in this block. */
        boolean fire(int x, int y, int z);
    }

    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int DROP = 3;

    private SafeGround() {
    }

    /**
     * The next cell on the shortest way to a place to take off from: {@code feet} itself when that is one, null when there is
     * none within {@code range} blocks. One block up and three down at a time, never into lava.
     */
    public static BlockPos next(BlockPos feet, int range, Cells c) {
        return next(feet, range, c, p -> !c.fire(p.getX(), p.getY(), p.getZ()) && !c.fire(p.getX(), p.getY() + 1, p.getZ()));
    }

    /** The same, to the nearest place to stand that is good. */
    public static BlockPos next(BlockPos feet, int range, Cells c, Predicate<BlockPos> good) {
        Map<BlockPos, BlockPos> from = new HashMap<>();
        ArrayDeque<BlockPos> open = new ArrayDeque<>();
        from.put(feet, feet);
        open.add(feet);
        while (!open.isEmpty()) {
            BlockPos p = open.poll();
            if (stands(p.getX(), p.getY(), p.getZ(), c) && good.test(p)) {
                while (!from.get(p).equals(feet)) p = from.get(p);
                return p;
            }
            for (int[] s : SIDES) {
                BlockPos q = step(p, s[0], s[1], c);
                if (q == null || from.containsKey(q) || Math.abs(q.getX() - feet.getX()) > range || Math.abs(q.getZ() - feet.getZ()) > range) continue;
                from.put(q, p);
                open.add(q);
            }
        }
        return null;
    }

    private static boolean stands(int x, int y, int z, Cells c) {
        return c.floor(x, y - 1, z) && c.open(x, y, z) && c.open(x, y + 1, z);
    }

    /** Where one ends up walking one block that way; null when one can't. */
    private static BlockPos step(BlockPos p, int dx, int dz, Cells c) {
        int x = p.getX() + dx, y = p.getY(), z = p.getZ() + dz;
        if (stands(x, y + 1, z, c) && c.open(p.getX(), y + 2, p.getZ())) return new BlockPos(x, y + 1, z);
        if (!c.open(x, y, z) || !c.open(x, y + 1, z)) return null;
        for (int d = 0; d <= DROP; d++) {
            if (stands(x, y - d, z, c)) return new BlockPos(x, y - d, z);
            if (!c.open(x, y - d, z)) return null; // lava
        }
        return null;
    }
}

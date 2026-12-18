package dev.volytone.brain.pathing;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/**
 * Which cell a route starts in. Normally the one our feet are in - but that one only counts as open with the block above
 * it open too, and a glide (0.6 tall) also gets into 1-high spots: flat under a ceiling, or inside a fire.
 * <p>
 * The nearest open neighbour alone is not good enough there: it can be diagonally round a corner (solid above us, solid
 * beside us), and a route from it looks fine while its first step can't be flown. The bot hovered under one ceiling for 79
 * minutes that way, planning the same route from the same wrong cell. So: the nearest open neighbour we can really get
 * into, else our own cell (the search then finds its own way out of the low spot, or digs).
 * <p>
 * No world in here, only questions about it, so it can be tested against the block maps in a flight log.
 */
public final class StartCell {
    /** What a cell is. */
    public interface Cells {
        /** Feet and head block open: a route node. */
        boolean open(int x, int y, int z);

        /** This one block can be flown through (whatever is above it). */
        boolean passable(int x, int y, int z);
    }

    /** Can the gliding hitbox go from a to b in a straight line? */
    public interface Sweep {
        boolean clear(Vec3d a, Vec3d b);
    }

    /** The orders to take the x, y and z part of a move in. */
    private static final int[][] ORDERS = {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}};

    private StartCell() {
    }

    /** @param nodeY how high in its cell a route node is */
    public static BlockPos pick(Vec3d p, double nodeY, Cells cells, Sweep sweep) {
        BlockPos b = BlockPos.ofFloored(p.x, p.y + 0.05, p.z);
        if (cells.open(b.getX(), b.getY(), b.getZ())) return b;

        BlockPos near = null, nearest = null;
        double nearD = Double.MAX_VALUE, nearestD = Double.MAX_VALUE;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    int x = b.getX() + dx, y = b.getY() + dy, z = b.getZ() + dz;
                    if (!cells.open(x, y, z)) continue;
                    double d = new Vec3d(x + 0.5, y, z + 0.5).squaredDistanceTo(p);
                    if (d < nearestD) {
                        nearestD = d;
                        nearest = new BlockPos(x, y, z);
                    }
                    if (d < nearD && reachable(p, new Vec3d(x + 0.5, y + nodeY, z + 0.5), sweep)) {
                        nearD = d;
                        near = new BlockPos(x, y, z);
                    }
                }
            }
        }
        if (near != null) return near;
        if (cells.passable(b.getX(), b.getY(), b.getZ())) return b;
        return nearest != null ? nearest : b;
    }

    /** Straight there, or one axis after the other - the moves the steering has for short distances. */
    static boolean reachable(Vec3d from, Vec3d to, Sweep sweep) {
        if (sweep.clear(from, to)) return true;
        double[] d = {to.x - from.x, to.y - from.y, to.z - from.z};
        next:
        for (int[] order : ORDERS) {
            Vec3d at = from;
            for (int a : order) {
                Vec3d then = at.add(a == 0 ? d[0] : 0, a == 1 ? d[1] : 0, a == 2 ? d[2] : 0);
                if (!sweep.clear(at, then)) continue next;
                at = then;
            }
            return true;
        }
        return false;
    }
}

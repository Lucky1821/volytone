package dev.volytone.brain.pathing;

import dev.volytone.brain.terrain.TerrainProvider;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Native route -> Minecraft positions, and the check that keeps the native library from deciding anything about safety.
 *
 * What comes back from the library is only a suggestion. Before {@code FlightPathfinder} is told anything, the route is
 * walked cell by cell against what Volytone knows (REAL chunk > PREDICTED > UNKNOWN): the route is cut at the first cell
 * or segment that is blocked or UNKNOWN. UNKNOWN is never taken for air. Game thread only (it reads the world).
 */
final class NativeRouteAdapter {
    private NativeRouteAdapter() {
    }

    enum Cell { FREE, BLOCKED, UNKNOWN }

    /** The native result couldn't be a route from here: wrong packing, wrong place, absurd values. */
    static final class Rejected extends Exception {
        Rejected(String why) {
            super(why);
        }
    }

    /** A checked route. {@code validCount} leading points are known, free, and joined by clear segments. */
    static final class Route {
        final List<BlockPos> points;
        final int validCount;
        final BlockPos target;
        final boolean reachesTarget;
        final long madeTick;
        final String cutReason; // why it was cut, or null

        Route(List<BlockPos> points, int validCount, BlockPos target, boolean reachesTarget, long madeTick, String cutReason) {
            this.points = points;
            this.validCount = validCount;
            this.target = target;
            this.reachesTarget = reachesTarget;
            this.madeTick = madeTick;
            this.cutReason = cutReason;
        }
    }

    // ------------------------------------------------------------------------------------------------ cells

    /** What Volytone knows about one cell, in the same trust order as the Java pathfinder. */
    static Cell classify(World world, TerrainProvider tp, int x, int y, int z) {
        if (y < 0 || y >= 128) return Cell.BLOCKED;
        if (!world.getWorldBorder().contains(x + 0.5, z + 0.5)) return Cell.BLOCKED;
        if (world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
            BlockPos p = new BlockPos(x, y, z);
            BlockState st = world.getBlockState(p);
            return FlightPathfinder.blocks(world, p, st) ? Cell.BLOCKED : Cell.FREE;
        }
        if (tp == null) return Cell.UNKNOWN;
        return switch (tp.kindAt(x, y, z)) {
            case AIR -> Cell.FREE;
            case SOLID, LAVA -> Cell.BLOCKED;
            case UNKNOWN -> Cell.UNKNOWN;
        };
    }

    // ------------------------------------------------------------------------------------------------ decoding

    /**
     * Unpack the library's long[] (Minecraft 1.12 BlockPos.toLong packing, measured: see {@link NativeGeometry#unpackX}) and check that it can
     * be a route from {@code start} (either end may be the start: the order is fixed here).
     */
    static List<BlockPos> decode(long[] packed, BlockPos start, BlockPos target) throws Rejected {
        if (packed == null || packed.length == 0) throw new Rejected("the library returned no points");
        if (packed.length > 100_000) throw new Rejected("absurd point count " + packed.length);
        ArrayList<BlockPos> pts = new ArrayList<>(packed.length);
        for (long l : packed) {
            int x = NativeGeometry.unpackX(l), y = NativeGeometry.unpackY(l), z = NativeGeometry.unpackZ(l);
            if (y < 0 || y >= 128 || Math.abs(x) > 30_000_000 || Math.abs(z) > 30_000_000) {
                throw new Rejected("point (" + x + ", " + y + ", " + z + ") is not a Nether position: the packing is not what NativeGeometry.unpack* expects");
            }
            pts.add(new BlockPos(x, y, z));
        }
        double first = pts.get(0).getSquaredDistance(start), last = pts.get(pts.size() - 1).getSquaredDistance(start);
        if (last < first) Collections.reverse(pts); // some builds return goal -> start
        if (pts.get(0).getSquaredDistance(start) > 8 * 8) {
            throw new Rejected("the route starts " + (int) Math.sqrt(pts.get(0).getSquaredDistance(start)) + " blocks from where it was asked to start");
        }
        return pts;
    }

    // ------------------------------------------------------------------------------------------------ checking

    /** Cut the route where it first meets a blocked or unknown cell, or a segment that isn't clear. */
    static Route validate(World world, TerrainProvider tp, List<BlockPos> pts, BlockPos target, long tick) {
        int valid = 0;
        String cut = null;
        int budget = 40_000; // cells looked at in one call
        BlockPos prev = null;
        for (BlockPos p : pts) {
            Cell c = classify(world, tp, p.getX(), p.getY(), p.getZ());
            if (c != Cell.FREE) {
                cut = c == Cell.UNKNOWN ? "unknown terrain at " + p.toShortString() : "blocked at " + p.toShortString();
                break;
            }
            if (prev != null) {
                NativeGeometry.Walk w = NativeGeometry.walk(prev.getX() + 0.5, prev.getY() + 0.5, prev.getZ() + 0.5,
                    p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5, (x, y, z) -> classify(world, tp, x, y, z).ordinal()); // FREE = 0
                budget -= prev.getManhattanDistance(p) + 1;
                if (!w.clear()) {
                    cut = (w.state() == Cell.UNKNOWN.ordinal() ? "unknown terrain" : "blocked") + " between " + prev.toShortString() + " and " + p.toShortString();
                    break;
                }
                if (budget < 0) {
                    cut = "route too long to check in one go";
                    break;
                }
            }
            valid++;
            prev = p;
        }
        boolean reaches = valid == pts.size() && pts.get(pts.size() - 1).getSquaredDistance(target) <= 3 * 3;
        return new Route(pts, valid, target, reaches, tick, cut);
    }

    // ------------------------------------------------------------------------------------------------ using it

    /**
     * The point of the checked route about {@code lookBlocks} of route length ahead of the point nearest to {@code from}
     * (or the last checked point when the route ends sooner). null when nothing useful: no checked points, or the player is
     * far off the route.
     */
    static BlockPos guide(Route r, Vec3d from, double lookBlocks) {
        if (r == null || r.validCount < 2) return null;
        int nearest = 0;
        double best = Double.MAX_VALUE;
        for (int i = 0; i < r.validCount; i++) {
            double d = Vec3d.ofCenter(r.points.get(i)).squaredDistanceTo(from);
            if (d < best) {
                best = d;
                nearest = i;
            }
        }
        if (best > 48 * 48) return null; // we are nowhere near this route any more
        double run = 0;
        int i = nearest;
        while (i < r.validCount - 1 && run < lookBlocks) {
            run += Math.sqrt(r.points.get(i).getSquaredDistance(r.points.get(i + 1)));
            i++;
        }
        return i == nearest ? null : r.points.get(i);
    }
}

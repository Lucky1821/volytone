package dev.volytone.brain.pathing;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.BlockUpdateEvent;
import meteordevelopment.meteorclient.events.world.ChunkDataEvent;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.world.World;

import java.util.concurrent.ConcurrentHashMap;

/**
 * The empty cubes of {@link FlightPathfinder}, kept from one search to the next (Baritone's nether-pathfinder keeps its
 * octree the same way), in memory only. Cubes worked out from predicted terrain are kept too, until the real chunk arrives.
 * <p>
 * Whether a cube is empty depends on the blocks of its own chunk column and of the columns next to it (3 blocks round, and
 * lava up to 24 blocks above in the same column), so any block that changes, and any chunk that arrives, drops what is kept
 * for its column and the 8 round it. Each column has a version: a search notes it before looking at the blocks, and what it
 * found is only kept if nothing changed in between (the search runs on its own thread).
 * <p>
 * Subscribed to the event bus for good (VolytoneAddon), so changes are seen while no flight runs too.
 */
public final class CubeCache {
    public static final CubeCache INSTANCE = new CubeCache();

    private static final class Column {
        int version;
        final Long2ByteOpenHashMap cubes = new Long2ByteOpenHashMap();
    }

    private final ConcurrentHashMap<Long, Column> columns = new ConcurrentHashMap<>();
    private volatile World world;
    private volatile int floorClearance = Integer.MIN_VALUE;
    /** Columns kept at most (about 600 cubes each at most): past that, everything is dropped. */
    private static final int MAX_COLUMNS = 20_000;

    private CubeCache() {
    }

    static long column(int cx, int cz) {
        return (long) cx << 32 | (cz & 0xFFFFFFFFL);
    }

    /** What is kept belongs to this world and floor clearance: anything else, start again. */
    private void check(World w, int fc) {
        if (w != world || fc != floorClearance) {
            synchronized (this) {
                if (w != world || fc != floorClearance) {
                    columns.clear();
                    world = w;
                    floorClearance = fc;
                }
            }
        }
    }

    private Column col(long k) {
        if (columns.size() > MAX_COLUMNS) columns.clear();
        return columns.computeIfAbsent(k, x -> new Column());
    }

    /** The column's version, to hand back to {@link #put}. */
    int version(World w, int fc, long col) {
        check(w, fc);
        Column c = col(col);
        synchronized (c) {
            return c.version;
        }
    }

    /** 0 = not known, else FlightPathfinder's PLAIN / NOT_PLAIN. */
    byte get(World w, int fc, long col, long cube) {
        check(w, fc);
        Column c = columns.get(col);
        if (c == null) return 0;
        synchronized (c) {
            return c.cubes.get(cube);
        }
    }

    void put(World w, int fc, long col, long cube, byte v, int version) {
        check(w, fc);
        Column c = col(col);
        synchronized (c) {
            if (c.version == version) c.cubes.put(cube, v);
        }
    }

    /** Something changed in this chunk column: forget it and the 8 round it. */
    void touch(int cx, int cz) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Column c = columns.get(column(cx + dx, cz + dz));
                if (c == null) continue;
                synchronized (c) {
                    c.version++;
                    c.cubes.clear();
                }
            }
        }
    }

    /** Drop the columns further than {@code radius} chunks from this one. */
    public void trim(int cx, int cz, int radius) {
        columns.keySet().removeIf(k -> Math.max(Math.abs((int) (k >> 32) - cx), Math.abs((int) (long) k - cz)) > radius);
    }

    public int size() {
        return columns.size();
    }

    public void clear() {
        columns.clear();
    }

    @EventHandler
    private void onBlockUpdate(BlockUpdateEvent e) {
        if (e.pos != null) touch(e.pos.getX() >> 4, e.pos.getZ() >> 4);
    }

    @EventHandler
    private void onChunkData(ChunkDataEvent e) {
        if (e.chunk() != null) touch(e.chunk().getPos().x, e.chunk().getPos().z);
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent e) {
        clear();
    }
}

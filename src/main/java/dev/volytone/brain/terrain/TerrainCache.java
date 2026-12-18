package dev.volytone.brain.terrain;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The predicted chunks, with a memory ceiling. Reads (the pathfinder, thousands per search) are lock-free; only the worker
 * thread adds, and it drops the least recently used chunks when the budget is exceeded.
 */
final class TerrainCache {
    /** Rough cost of one entry on top of the bit sets: the chunk object, the boxed key, the map node. */
    private static final int ENTRY_OVERHEAD = 160;
    private static final int ENTRY_BYTES = PredictedChunk.BYTES + ENTRY_OVERHEAD;

    private final ConcurrentHashMap<Long, PredictedChunk> map = new ConcurrentHashMap<>();
    private final AtomicLong bytes = new AtomicLong();
    private final long budget;

    TerrainCache(long budgetBytes) {
        this.budget = budgetBytes;
    }

    PredictedChunk get(long key) {
        return map.get(key);
    }

    void forEach(java.util.function.BiConsumer<Long, PredictedChunk> action) {
        map.forEach(action);
    }

    boolean contains(long key) {
        return map.containsKey(key);
    }

    /** Where the player is and heads (endless prediction): eviction then drops the chunks behind first, not the oldest. */
    private volatile int pcx, pcz;
    private volatile double hx, hz;
    private volatile boolean byPlace;

    void setPlayer(int cx, int cz, double headingX, double headingZ) {
        pcx = cx;
        pcz = cz;
        hx = headingX;
        hz = headingZ;
        byPlace = true;
    }

    /**
     * Drop the chunks the corridor has left behind: more than 2 chunks behind the player (along the heading) or more than
     * so many to the side of it. Game thread (endless prediction, every few seconds). Returns how many were dropped.
     */
    int dropBehind(int px, int pz, double ex, double ez, int toSide) {
        int n = 0;
        for (var e : map.entrySet()) {
            PredictedChunk c = e.getValue();
            double dx = c.chunkX - px, dz = c.chunkZ - pz;
            double along = dx * ex + dz * ez, side = Math.abs(-dx * ez + dz * ex);
            if ((along < -2 || side > toSide) && remove(e.getKey())) n++;
        }
        return n;
    }

    /** About how many chunks fit in the budget. */
    int capacityChunks() {
        return (int) (budget / ENTRY_BYTES);
    }

    void put(PredictedChunk c) {
        long key = net.minecraft.util.math.ChunkPos.toLong(c.chunkX, c.chunkZ);
        if (map.put(key, c) == null) bytes.addAndGet(ENTRY_BYTES);
        if (bytes.get() > budget) evict();
    }

    boolean remove(long key) {
        if (map.remove(key) == null) return false;
        bytes.addAndGet(-ENTRY_BYTES);
        return true;
    }

    void clear() {
        map.clear();
        bytes.set(0);
    }

    int size() {
        return map.size();
    }

    long memoryBytes() {
        return bytes.get();
    }

    long budgetBytes() {
        return budget;
    }

    /**
     * Down to 90 % of the budget. With the player's place known: farthest behind first (distance, with chunks behind the
     * heading counting double), so the corridor ahead is kept. Otherwise oldest use first.
     */
    private void evict() {
        List<PredictedChunk> all = new ArrayList<>(map.values());
        if (byPlace) {
            final int px = pcx, pz = pcz;
            final double ex = hx, ez = hz;
            java.util.function.ToDoubleFunction<PredictedChunk> keep = c -> {
                double dx = c.chunkX - px, dz = c.chunkZ - pz;
                double along = dx * ex + dz * ez;
                return Math.hypot(dx, dz) + (along < 0 ? -along : 0); // bigger = less useful
            };
            all.sort((a, b) -> Double.compare(keep.applyAsDouble(b), keep.applyAsDouble(a)));
        }
        else all.sort((a, b) -> Integer.compare(a.lastUsed, b.lastUsed));
        long target = budget / 10 * 9;
        for (PredictedChunk c : all) {
            if (bytes.get() <= target) break;
            remove(net.minecraft.util.math.ChunkPos.toLong(c.chunkX, c.chunkZ));
        }
    }
}

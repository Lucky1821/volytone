package dev.volytone.brain.terrain;

import dev.volytone.brain.FpsLog;
import dev.volytone.modules.Volytone;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Predicted terrain for chunks the server hasn't sent: what the pathfinder asks about a cell in an unloaded chunk.
 *
 * Trust order, always: REAL (the chunk is loaded - the pathfinder reads the world, never this class) > PREDICTED (a chunk
 * in {@link TerrainCache}) > UNKNOWN (nothing known: the pathfinder treats it as unloaded, never as air). When a predicted
 * chunk's real data arrives it is compared ({@link TerrainValidator}), then dropped - the real chunk replaces it. One that
 * differs says nothing against the predictions next to it (somebody dug or built there), so those stay; but if most of the
 * last chunks differ, predicting switches itself off (wrong seed or generator).
 *
 * One worker thread with a short queue does the generating, in a band ahead of the player ({@link Corridor}), and a second one
 * gets the raw terrain of the next chunks ready for it; the game thread only reads the cache and compares chunks.
 */
public final class TerrainProvider {
    public enum Kind { UNKNOWN, AIR, SOLID, LAVA }

    private static final Logger LOG = LoggerFactory.getLogger("Volytone");
    /** Chunks asked for at a time, and the ones after them that the second thread looks at. */
    private static final int QUEUE_MAX = 6, NEXT = 24;
    /** The band: chunks to either side of its middle, and how many ahead before anything else. Set by BrainImpl (predict.width, predict.length). */
    public static volatile int HALF_WIDTH = 4, LENGTH = 125;
    /**
     * The quick prediction (NetherTerrainGenerator.coarse) for the long route: on or off, its band (chunks to either side,
     * chunks ahead) and its threads. Set by BrainImpl (predict.coarse, predict.coarse.width, predict.coarse.length,
     * predict.coarse.threads).
     */
    public static volatile boolean COARSE = false;
    public static volatile int COARSE_HALF = 16, COARSE_LENGTH = 80, COARSE_THREADS = 2;
    /** Memory for the quick predictions (8 KB each). */
    private static final long COARSE_BYTES = 64L << 20;
    /** endless-prediction goes on this far (chunks). */
    private static final int LONGEST = 1000;
    /** endless-prediction drops the chunks this far to the side of the way to the goal (and those behind). */
    private static final int ENDLESS_SIDE = 64;
    private static final int TRUST_WINDOW = 10;
    /** This many chunks that matched prove the seed: prediction isn't switched off any more. */
    private static final int PROVEN = 30;
    /** Seeds servers publish themselves, used when terrain-seed is empty. 6b6t: blog.6b6t.org, checked on 1148 of its Nether chunks. */
    private static final java.util.Map<String, Long> PUBLISHED = java.util.Map.of("6b6t.org", -4172144997902289642L);
    /** First y above the Nether's bedrock roof (the roof's top layer, y 127, is always bedrock). */
    private static final int ROOF_TOP = PredictedChunk.HEIGHT;

    private static volatile TerrainProvider CURRENT;
    private static String lastWarning = "";
    private static int nextCreateTick;
    private static int globalTicks;

    // ---------------------------------------------------------------- the instance

    private final NetherTerrainGenerator generator;
    private final TerrainCache cache;
    private double tolerance; // prediction-tolerance, follows the setting
    private final ThreadPoolExecutor worker, helper;
    private final long bornAt = System.nanoTime();
    private final Set<Long> inflight = ConcurrentHashMap.newKeySet();
    // the quick prediction: its own threads and store; chunks where only the full one will do (a structure) go to the worker
    private final TerrainCache coarseCache = new TerrainCache(COARSE_BYTES);
    private final ThreadPoolExecutor coarseWorker;
    private final int coarseThreads;
    private final Set<Long> coarseInflight = ConcurrentHashMap.newKeySet(), fullOnly = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> needFull = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicLong coarseMade = new AtomicLong(), coarseNanos = new AtomicLong();
    private final Corridor coarseCorridor = new Corridor();
    private int coarseCursor, coarseScanX, coarseScanZ, coarseReach;
    /** Chunks the generator declined to predict (uncertain): not cached, and not asked for again. */
    private final Set<Long> skipped = ConcurrentHashMap.newKeySet();
    private final AtomicInteger epoch = new AtomicInteger();
    private final AtomicLong skippedCount = new AtomicLong();
    private final AtomicLong generated = new AtomicLong(), failed = new AtomicLong(), genNanos = new AtomicLong();
    private volatile String lastError;

    // game thread only
    private int tick;
    private PredictedChunk lastChunk; // one-entry cache: neighbouring cells are in the same chunk
    private double headingX, headingZ;
    private int headingTick = -1000;
    // the corridor (feed): how long it is, how far ahead all of it is known, where the scan is and from which chunk it started
    private static final int SCAN_PER_TICK = 400;
    private final Corridor corridor = new Corridor();
    private int length, reach = 2, cursor, scanX, scanZ;
    private double feedHx, feedHz;
    private boolean invalidated;
    private long validated, invalidatedChunks;
    private double divergenceSum, divergenceMax;
    private final boolean[] recentBad = new boolean[TRUST_WINDOW];
    private int recentCount;
    private volatile String disabledReason;
    private final ArrayDeque<Long> selfTest = new ArrayDeque<>();
    /** The seed this provider predicts with (restarted when it changes). */
    private Long seed;
    /** Chunks seen loaded but empty (server placeholders), for the status. */
    private final Set<Long> placeholders = new java.util.HashSet<>();
    private int selfTestTotal;

    /** What the terrain is made from: two with the same one predict the same. */
    public String source() {
        return generator.name() + " " + seed;
    }

    /** The generator's density, for the rough map of far terrain (see FarMap); null when it has none, or isn't built yet. Never waits. */
    public dev.volytone.brain.route.FarMap.Density density() {
        if (disabledReason() != null) return null;
        try {
            if (Double.isNaN(generator.density(0, 64, 0))) return null;
        }
        catch (Throwable t) {
            return null;
        }
        return generator::density;
    }

    private TerrainProvider(NetherTerrainGenerator generator, long cacheBytes, double tolerance) {
        this.generator = generator;
        this.cache = new TerrainCache(cacheBytes);
        this.tolerance = tolerance;
        this.worker = thread("VG terrain worker", QUEUE_MAX);
        this.helper = thread("VG terrain helper", 1);
        this.coarseThreads = MathHelper.clamp(COARSE_THREADS, 1, 4);
        this.coarseWorker = thread("VG terrain quick", 4 * coarseThreads, coarseThreads);
    }

    private static ThreadPoolExecutor thread(String name, int queue) {
        return thread(name, queue, 1);
    }

    private static ThreadPoolExecutor thread(String name, int queue, int threads) {
        AtomicInteger n = new AtomicInteger();
        return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queue), r -> {
            Thread t = new Thread(r, threads == 1 ? name : name + " " + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return FpsLog.watch(t);
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    public static TerrainProvider current() {
        return CURRENT;
    }

    /**
     * A chunk the client holds but that has nothing in it. In the Nether that can't be real (y 0 and y 127 are bedrock in every
     * column): it is a placeholder the server sent - 6b6t sends empty chunks, then the real ones later (seen: predicted chunks
     * "differing 100 %" from real ones that turned out empty, while the same chunks generated offline were ~20000 blocks
     * solid). Such a chunk is treated as not loaded: predicted if possible, never compared, never flown through as air.
     * Game thread; the chunk must be loaded.
     */
    public static boolean isPlaceholder(World world, int cx, int cz) {
        if (world.getRegistryKey() != World.NETHER) return false;
        // y 16-31 is lava sea or rock in every real Nether chunk; a chunk sent with only its bedrock (seen on 6b6t: "100 %
        // different" though not all empty) has nothing there either
        ChunkSection[] secs = world.getChunk(cx, cz).getSectionArray();
        int i = (16 - world.getBottomY()) >> 4;
        if (i < 0 || i >= secs.length) return false;
        return secs[i] == null || secs[i].isEmpty();
    }

    /** Loaded with real content (not a placeholder): what the pathfinder may read from the world. */
    public static boolean realChunk(World world, int cx, int cz) {
        return world.getChunkManager().isChunkLoaded(cx, cz) && !isPlaceholder(world, cx, cz);
    }

    // ---------------------------------------------------------------- lifecycle

    /** Every client tick: the predictor exists while predict-terrain is on and you are in the Nether. */
    static void globalTick() {
        globalTicks++;
        MinecraftClient mc = MinecraftClient.getInstance();
        Volytone m = Volytone.get();
        // (allow-nether-roof: none at all on top of the roof - nothing up there to predict)
        boolean want = m != null && m.predictTerrain.get() && mc.world != null && mc.player != null
            && mc.world.getRegistryKey() == World.NETHER && !m.onNetherRoof();
        TerrainProvider p = CURRENT;
        if (!want) {
            if (p != null) {
                p.close();
                CURRENT = null;
            }
            lastWarning = "";
            return;
        }
        if (p != null && (p.cache.budgetBytes() != m.predictionCacheMb.get() * 1024L * 1024L // setting changed
            || !java.util.Objects.equals(p.seed, seedFor(m)))) { // terrain-seed changed, or another world
            p.close();
            CURRENT = p = null;
        }
        if (p == null) {
            if (globalTicks < nextCreateTick) return;
            nextCreateTick = globalTicks + 100;
            p = create(m);
            CURRENT = p;
            if (p == null) return;
        }
        p.tolerance = m.predictionTolerance.get() / 100.0;
        p.tick(mc.world, mc.player);
    }

    /**
     * The seed to predict with: in singleplayer the world's own (terrain-seed is ignored there, so a server's seed left in the
     * setting can't spoil a test in a single-player world), otherwise terrain-seed, or the one the server publishes when that
     * is empty. Null when it isn't usable.
     */
    private static Long seedFor(Volytone m) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.isIntegratedServerRunning() && mc.getServer() != null) {
            try {
                return mc.getServer().getOverworld().getSeed();
            }
            catch (RuntimeException ignored) {
                // not ready yet: fall back to the setting
            }
        }
        try {
            String s = m.terrainSeed.get().trim();
            return s.isEmpty() ? publishedSeed() : Long.valueOf(s);
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    /** The seed this server publishes, if it is one we know. */
    private static Long publishedSeed() {
        var server = MinecraftClient.getInstance().getCurrentServerEntry();
        if (server == null || server.address == null) return null;
        String host = server.address.toLowerCase(java.util.Locale.ROOT).replaceFirst(":\\d+$", "").replaceFirst("\\.$", "");
        for (var e : PUBLISHED.entrySet()) if (host.equals(e.getKey()) || host.endsWith("." + e.getKey())) return e.getValue();
        return null;
    }

    private static TerrainProvider create(Volytone m) {
        String s = m.terrainSeed.get().trim();
        Long found = seedFor(m);
        if (found == null) {
            warnOnce(m, s.isEmpty() ? "Predict terrain: set terrain-seed (the world seed of the server)."
                : "Predict terrain: terrain-seed must be a number (the seed as a signed 64-bit integer).");
            return null;
        }
        long seed = found;
        Long published = publishedSeed();
        if (published != null && published != seed) m.warning("Predict terrain: terrain-seed is %d, but this server publishes %d. Empty terrain-seed to use that one.", seed, published);
        boolean single = MinecraftClient.getInstance().isIntegratedServerRunning();
        if (single && !s.equals(Long.toString(seed))) m.chatter("Predict terrain: singleplayer - using this world's seed (%d), not terrain-seed.", seed);
        NetherTerrainGenerator g;
        try {
            g = NetherGeneratorFactory.create(seed);
        }
        catch (Throwable t) {
            warnOnce(m, "Predict terrain: the generator failed to start: " + t);
            return null;
        }
        if (g == null) {
            warnOnce(m, "Predict terrain: " + NetherGeneratorFactory.unavailableReason());
            return null;
        }
        long bytes = Math.max(16, Math.min(128, m.predictionCacheMb.get())) * 1024L * 1024L;
        LOG.info("[VG] predict terrain on: seed {} ({}), generator {}, cache {} MB", seed, single ? "this singleplayer world" : s.isEmpty() ? "published by the server" : "terrain-seed", g.name(), bytes >> 20);
        TerrainProvider tp = new TerrainProvider(g, bytes, m.predictionTolerance.get() / 100.0);
        tp.seed = seed;
        tp.warmUp(MinecraftClient.getInstance().player.getChunkPos());
        return tp;
    }

    /**
     * Build the generator now, with the chunk you stand in as a first job: in a client that just started that takes seconds
     * (9 measured), which would otherwise fall into the start of the first flight.
     */
    private void warmUp(ChunkPos at) {
        worker.execute(() -> {
            long t0 = System.nanoTime();
            try {
                generator.generate(at.x, at.z, new PredictedChunk(at.x, at.z));
                LOG.info("[VG] predict terrain ready after {} ms", (System.nanoTime() - t0) / 1_000_000);
            }
            catch (Throwable t) {
                lastError = t.toString();
            }
        });
    }

    private static void warnOnce(Volytone m, String text) {
        if (text.equals(lastWarning)) return;
        lastWarning = text;
        m.warning("%s", text);
    }

    void close() {
        epoch.incrementAndGet();
        preparing.incrementAndGet();
        stop(worker);
        stop(helper);
        stop(coarseWorker);
        cache.clear();
        coarseCache.clear();
        fullOnly.clear();
        needFull.clear();
        skipped.clear();
        selfTest.clear();
        try {
            generator.close();
        }
        catch (Throwable ignored) {
        }
    }

    /**
     * No more work for these threads: what waits is dropped, what runs comes to its end. Never by an interrupt: a chunk may be
     * reading a structure from the game's jar, and an interrupted read closes that jar for the whole game (textures too).
     */
    private static void stop(ThreadPoolExecutor threads) {
        threads.getQueue().clear();
        threads.shutdown();
    }

    // ---------------------------------------------------------------- what the pathfinder asks

    /** PREDICTED answer for a cell of an unloaded chunk (game thread). UNKNOWN: nothing is known, don't assume air. */
    public Kind kindAt(int x, int y, int z) {
        // Above the bedrock roof (y 127) the vanilla Nether is empty whatever the seed, structure or biome: flying on the
        // roof can plan past the render distance even where nothing is predicted. Player builds up there are only seen
        // once their chunk loads (the pathfinder then reads the real chunk, and steering never enters an unloaded one).
        if (y >= ROOF_TOP && y < ROOF_TOP + 128) return Kind.AIR;
        // The top layer of the roof (y 127) and the bottom layer of the floor (y 0) are bedrock in every column (vanilla
        // surface rules: the random bedrock gradient only covers y 123-126 and 1-4).
        if (y == ROOF_TOP - 1 || y == 0) return Kind.SOLID;
        if (disabledReason != null || y < 0 || y >= PredictedChunk.HEIGHT) return Kind.UNKNOWN;
        int cx = x >> 4, cz = z >> 4;
        PredictedChunk c = lastChunk;
        if (c == null || c.chunkX != cx || c.chunkZ != cz) {
            c = cache.get(ChunkPos.toLong(cx, cz));
            if (c == null) return Kind.UNKNOWN;
            lastChunk = c;
        }
        c.lastUsed = tick;
        int lx = x & 15, lz = z & 15;
        if (c.isLava(lx, y, lz)) return Kind.LAVA;
        if (c.isSolid(lx, y, lz)) return Kind.SOLID;
        return Kind.AIR;
    }

    /** The predicted chunk, or null (game thread or any thread: the cache is lock-free). Used to mirror predictions into the native pathfinder. */
    /** The same, for {@link #kindAt} done by hand: it counts as used. */
    public PredictedChunk chunkInUse(int cx, int cz) {
        PredictedChunk c = predictedChunk(cx, cz);
        if (c != null) c.lastUsed = tick;
        return c;
    }

    public PredictedChunk predictedChunk(int cx, int cz) {
        if (disabledReason != null) return null;
        return cache.get(ChunkPos.toLong(cx, cz));
    }

    /** Every cached prediction (key = ChunkPos.toLong), any thread. */
    public void forEachPredicted(java.util.function.BiConsumer<Long, PredictedChunk> action) {
        if (disabledReason == null) cache.forEach(action);
    }

    /** Every quick prediction (key = ChunkPos.toLong), any thread: for the long route only, never to fly through. */
    public void forEachCoarse(java.util.function.BiConsumer<Long, PredictedChunk> action) {
        if (disabledReason == null) coarseCache.forEach(action);
    }

    /** True once after prediction has switched itself off: the route may rest on it, plan it again. */
    public boolean takeInvalidation() {
        boolean r = invalidated;
        invalidated = false;
        return r;
    }

    // what the flight did with it (game thread)
    private long searches, searchesUsing, lastSearchCells;
    private int lastSearchRadius, lastSearchLen;

    /** BrainImpl, after every path search: how many cells of it came from prediction (or the roof rule). */
    public void noteSearch(int predictedCells, int radius, int pathLen) {
        searches++;
        if (predictedCells > 0) searchesUsing++;
        lastSearchCells = predictedCells;
        lastSearchRadius = radius;
        lastSearchLen = pathLen;
    }

    public String disabledReason() {
        return disabledReason;
    }

    /** Where the flight is heading (block offset from the player to the goal); the corridor is generated that way. */
    public void setHeading(double dx, double dz) {
        double len = Math.hypot(dx, dz);
        if (len < 1) return;
        headingX = dx / len;
        headingZ = dz / len;
        goalAhead = len / 16;
        headingTick = tick;
    }

    private double goalAhead = Double.MAX_VALUE; // chunks

    /** The flight is over: nothing more to predict. */
    public void clearHeading() {
        headingTick = -1000;
        want(new long[0], new long[0]); // (the old route's: the next flight would start with them)
        preparing.incrementAndGet(); // (the second thread stops after the chunk it is at; not by an interrupt, see stop)
    }

    /** Goes up when what the second thread was given last is no use any more. */
    private final AtomicInteger preparing = new AtomicInteger();

    // ---------------------------------------------------------------- tick (game thread)

    private void tick(World world, ClientPlayerEntity player) {
        tick++;
        if (disabledReason != null) return;
        if (tick % 5 == 0) validate(world, player);
        feed(world, player);
        feedCoarse(world, player);
    }

    /** Predicted chunks that have loaded for real: compare, then let the real chunk take over. */
    private void validate(World world, ClientPlayerEntity player) {
        MinecraftClient mc = MinecraftClient.getInstance();
        int r = mc.options.getClampedViewDistance() + 1;
        ChunkPos pc = player.getChunkPos();
        int budget = 2; // chunks compared per pass: ~1-2 ms each
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int cx = pc.x + dx, cz = pc.z + dz;
                long key = ChunkPos.toLong(cx, cz);
                PredictedChunk p = cache.get(key);
                if (p == null || !world.getChunkManager().isChunkLoaded(cx, cz)) continue;
                if (isPlaceholder(world, cx, cz)) { // empty placeholder from the server: nothing to compare with yet
                    if (placeholders.size() < 100_000) placeholders.add(key);
                    continue;
                }
                if (budget-- <= 0) return;
                judge(world, key, p);
                if (disabledReason != null) return;
            }
        }
    }

    private void judge(World world, long key, PredictedChunk p) {
        double d = TerrainValidator.divergence(world, p);
        if (Double.isNaN(d)) { // the server sent it empty: keep the prediction, judge it once the real chunk comes
            if (placeholders.size() < 100_000) placeholders.add(key);
            return;
        }
        validated++;
        divergenceSum += d;
        divergenceMax = Math.max(divergenceMax, d);
        boolean bad = d > tolerance;
        recentBad[(int) ((validated - 1) % TRUST_WINDOW)] = bad;
        recentCount = (int) Math.min(TRUST_WINDOW, validated);
        cache.remove(key); // the real chunk is there now
        lastChunk = null;
        if (bad) {
            // (only this one: BrainImpl sees for itself whether the route still runs through open blocks)
            invalidatedChunks++;
            LOG.info("[VG] predicted chunk {} {} differs {}% from the real one", p.chunkX, p.chunkZ, (int) (d * 100));
            int badCount = 0;
            for (int i = 0; i < recentCount; i++) if (recentBad[i]) badCount++;
            // once enough chunks matched the seed is right, and a row of bad ones is a place players dug out or built over
            if (recentCount >= TRUST_WINDOW && badCount >= 7 && validated - invalidatedChunks < PROVEN) {
                Long published = publishedSeed();
                disabledReason = badCount + " of the last " + TRUST_WINDOW + " predicted chunks differed from the real ones by more than " + (int) (tolerance * 100)
                    + "% - the seed or the generator doesn't match this world. " + (published != null && !published.equals(seed)
                    ? "This server publishes the seed " + published + ": empty terrain-seed to use it."
                    : "Prediction is off until you toggle predict-terrain.");
                LOG.warn("[VG] {}", disabledReason);
                invalidated = true;
                cache.clear();
                Volytone m = Volytone.get();
                if (m != null) m.warning("Predict terrain: %s", disabledReason);
            }
        }
    }

    /**
     * Keep the worker busy (a few jobs at a time): the self-test first, then the band ahead of the player, nearest chunk first
     * ({@link Corridor}). The scan for missing ones starts again whenever the player gets into another chunk, and goes on a
     * few hundred chunks per tick - most of them are there already.
     * <p>
     * Both modes do the same first: the band as long as prediction-lookahead, and the long route's requests that close. Once
     * all of that is known, endless-prediction makes the band longer bit by bit and serves the route's farther requests, as
     * long as the cache has room (chunks behind the player are dropped first); without endless-prediction it stops there.
     */
    private void feed(World world, ClientPlayerEntity player) {
        while (queued() < QUEUE_MAX) {
            Long k = selfTest.poll();
            if (k == null) break;
            submit(k);
        }
        if (tick - headingTick > 40) return;
        Volytone m = Volytone.get();
        boolean endless = m.endlessPrediction.get();
        int half = HALF_WIDTH, room = (int) (cache.capacityChunks() * 0.8) / (2 * half + 1);
        // both start with the same work: prediction-lookahead; endless only goes farther once that much is known
        int near = Math.max(2, Math.min(m.predictionLookahead.get(), room)), first = near;
        if (headingX * feedHx + headingZ * feedHz < 0.9) { // a new direction: the old corridor is no use
            reach = 2;
            length = first;
        }
        feedHx = headingX;
        feedHz = headingZ;
        length = endless ? Math.max(first, Math.min(length, Math.min(room, LONGEST))) : first;

        ChunkPos pc = player.getChunkPos();
        // how far the long route's requests are served: endless asks for more only once the near band is known
        int limit = (endless && reach >= near ? Math.max(length, LENGTH) : near) + half;
        coarseCache.setPlayer(pc.x, pc.z, headingX, headingZ);
        if (endless) {
            cache.setPlayer(pc.x, pc.z, headingX, headingZ);
            // make room ahead: what is behind or off to the side is of no use any more
            // (only far to the side: a detour of the long route goes hundreds of blocks off the straight line, and dropping
            // those chunks had them asked for and made again and again)
            if (tick % 100 == 0 && cache.size() > cache.capacityChunks() / 2 && cache.dropBehind(pc.x, pc.z, headingX, headingZ, ENDLESS_SIDE) > 0) lastChunk = null;
        }
        // what the long route asked for comes first: what it goes through soon, then the chunks the quick prediction left
        // to this one, then (without the quick one) those where it leaves the known terrain
        while (wantedAt < wanted.length && queued() < QUEUE_MAX) {
            long key = wanted[wantedAt++];
            int cx = ChunkPos.getPackedX(key), cz = ChunkPos.getPackedZ(key);
            if (Math.hypot(cx - pc.x, cz - pc.z) > limit) continue; // (asked for again with the next route)
            if (missing(world, key, cx, cz)) submit(key);
        }
        for (Long key; queued() < QUEUE_MAX && (key = needFull.poll()) != null; ) {
            int cx = ChunkPos.getPackedX(key), cz = ChunkPos.getPackedZ(key);
            if (Math.hypot(cx - pc.x, cz - pc.z) <= COARSE_LENGTH + COARSE_HALF && missing(world, key, cx, cz)) submit(key);
        }
        if (!COARSE) {
            while (wantedCoarseAt < wantedCoarse.length && queued() < QUEUE_MAX) {
                long key = wantedCoarse[wantedCoarseAt++];
                int cx = ChunkPos.getPackedX(key), cz = ChunkPos.getPackedZ(key);
                if (Math.hypot(cx - pc.x, cz - pc.z) > limit) continue;
                if (missing(world, key, cx, cz)) submit(key);
            }
        }
        boolean other = corridor.set(headingX, headingZ, half, length);
        corridor.follow(player.getX() / 16, player.getZ() / 16);
        int bx = corridor.baseX(), bz = corridor.baseZ();
        if (other || bx != scanX || bz != scanZ || tick % 100 == 0) {
            cursor = 0;
            scanX = bx;
            scanZ = bz;
        }
        // past the goal only as far as a search may go: the band ran on behind it, nearly all of it for the last 2000 blocks (what
        // a long route wants to go through further back it asks for, see above)
        int end = corridor.until(goalAhead + m.searchRadius.get() / 16 + 1);
        for (int scanned = 0; scanned < SCAN_PER_TICK; scanned++) {
            if (cursor >= end) { // all of it is known
                reach = length;
                if (end == corridor.size() && endless && length < Math.min(room, LONGEST) && cache.size() < cache.capacityChunks() * 0.8) length += 5;
                return;
            }
            int cx = bx + corridor.dx(cursor), cz = bz + corridor.dz(cursor);
            long key = ChunkPos.toLong(cx, cz);
            if (missing(world, key, cx, cz)) {
                if (queued() >= QUEUE_MAX) { // resume here
                    reach = corridor.ahead(cursor);
                    prepare(world, bx, bz, end);
                    return;
                }
                submit(key);
            }
            cursor++;
        }
    }

    /** Let the second thread get on with what the worker will need next: the chunks it has been given, and those after them. */
    private void prepare(World world, int bx, int bz, int end) {
        if (helper.getActiveCount() > 0 || !helper.getQueue().isEmpty()) return;
        long[] next = new long[QUEUE_MAX + NEXT];
        int n = 0;
        for (int i = Math.max(0, cursor - 4 * QUEUE_MAX); i < end && n < next.length && i < cursor + SCAN_PER_TICK; i++) {
            int cx = bx + corridor.dx(i), cz = bz + corridor.dz(i);
            long key = ChunkPos.toLong(cx, cz);
            if (i < cursor ? inflight.contains(key) : !cache.contains(key) && !skipped.contains(key) && !realChunk(world, cx, cz)) next[n++] = key;
        }
        long[] keys = java.util.Arrays.copyOf(next, n);
        int now = preparing.get();
        try {
            helper.execute(() -> {
                try {
                    generator.prepare(keys, () -> now != preparing.get());
                }
                catch (Throwable t) {
                    lastError = t.toString();
                }
            });
        }
        catch (RejectedExecutionException ignored) {
            // closed meanwhile
        }
    }

    /**
     * What the long route asked for ({@link #want}): the chunks for the quick prediction, those for the full one, and how many
     * of each have been looked at.
     */
    private long[] wanted = new long[0], wantedCoarse = new long[0];
    private int wantedAt, wantedCoarseAt;

    /**
     * Predict these chunks (ChunkPos.toLong) before any others of the bands: the long route goes on through them. Quickly
     * where it leaves what is known (fully, without the quick prediction), fully where the flight gets to soon. Game thread.
     */
    public void want(long[] quick, long[] full) {
        wanted = full;
        wantedAt = 0;
        wantedCoarse = quick;
        wantedCoarseAt = 0;
    }

    /** Is there nothing left to do for the last {@link #want}? */
    public boolean wantedDone() {
        if (disabledReason != null) return true;
        if (wantedAt < wanted.length || wantedCoarseAt < wantedCoarse.length) return false;
        for (long key : wanted) if (inflight.contains(key)) return false;
        for (long key : wantedCoarse) if (inflight.contains(key) || coarseInflight.contains(key)) return false;
        return true;
    }

    /**
     * Keep the quick prediction's threads busy: what the long route asked for, then a wide band ahead of the player, nearest
     * chunk first. Wider than the full one, as it costs about a seventh: the long route sees what lies beyond a wall across
     * the way, and how far round it goes.
     */
    private void feedCoarse(World world, ClientPlayerEntity player) {
        if (!COARSE || tick - headingTick > 40) return;
        int most = 4 * coarseThreads;
        while (wantedCoarseAt < wantedCoarse.length && coarseQueued() < most) {
            long key = wantedCoarse[wantedCoarseAt++];
            if (missingCoarse(world, key)) submitCoarse(key);
        }
        boolean other = coarseCorridor.set(headingX, headingZ, COARSE_HALF, COARSE_LENGTH);
        coarseCorridor.follow(player.getX() / 16, player.getZ() / 16);
        int bx = coarseCorridor.baseX(), bz = coarseCorridor.baseZ();
        if (other || bx != coarseScanX || bz != coarseScanZ || tick % 100 == 0) {
            coarseCursor = 0;
            coarseScanX = bx;
            coarseScanZ = bz;
        }
        for (int scanned = 0; scanned < SCAN_PER_TICK; scanned++) {
            if (coarseCursor >= coarseCorridor.size()) {
                coarseReach = COARSE_LENGTH;
                return;
            }
            long key = ChunkPos.toLong(bx + coarseCorridor.dx(coarseCursor), bz + coarseCorridor.dz(coarseCursor));
            if (missingCoarse(world, key)) {
                if (coarseQueued() >= most) {
                    coarseReach = coarseCorridor.ahead(coarseCursor);
                    return;
                }
                submitCoarse(key);
            }
            coarseCursor++;
        }
    }

    private int coarseQueued() {
        return coarseWorker.getQueue().size() + coarseWorker.getActiveCount();
    }

    /** Does this chunk need the quick prediction still? Not where the full one is there or coming, nor where it is seen. */
    private boolean missingCoarse(World world, long key) {
        int cx = ChunkPos.getPackedX(key), cz = ChunkPos.getPackedZ(key);
        return !coarseCache.contains(key) && !cache.contains(key) && !coarseInflight.contains(key) && !inflight.contains(key) && !fullOnly.contains(key)
            && !skipped.contains(key) && !realChunk(world, cx, cz) && world.getWorldBorder().contains(cx * 16 + 8, cz * 16 + 8);
    }

    private void submitCoarse(long key) {
        if (!coarseInflight.add(key)) return;
        int ep = epoch.get();
        int cx = ChunkPos.getPackedX(key), cz = ChunkPos.getPackedZ(key);
        try {
            coarseWorker.execute(() -> {
                try {
                    long t0 = System.nanoTime();
                    PredictedChunk c = new PredictedChunk(cx, cz);
                    boolean done = generator.coarse(cx, cz, c);
                    coarseNanos.addAndGet(System.nanoTime() - t0);
                    if (!done) { // a structure: the worker does it fully, when it has time
                        if (fullOnly.size() > 8192) fullOnly.clear();
                        fullOnly.add(key);
                        needFull.add(key);
                    }
                    else if (ep == epoch.get()) {
                        c.coarse = true;
                        coarseMade.incrementAndGet();
                        coarseCache.put(c);
                    }
                }
                catch (Throwable t) {
                    failed.incrementAndGet();
                    lastError = t.toString();
                }
                finally {
                    coarseInflight.remove(key);
                }
            });
        }
        catch (RejectedExecutionException e) {
            coarseInflight.remove(key);
        }
    }

    /** Does this chunk have to be predicted still? */
    private boolean missing(World world, long key, int cx, int cz) {
        return !cache.contains(key) && !inflight.contains(key) && !skipped.contains(key) && !realChunk(world, cx, cz)
            && world.getWorldBorder().contains(cx * 16 + 8, cz * 16 + 8);
    }

    /** Half the width of the predicted band (the quick one's, when it is on), in blocks. */
    public double halfWidth() {
        return (COARSE ? Math.max(HALF_WIDTH, COARSE_HALF) : HALF_WIDTH) * 16 + 8;
    }

    /** How far its middle is to the right of somebody at (x, z), in blocks: it doesn't follow every move to the side. */
    public double side(double x, double z) {
        return (COARSE && COARSE_HALF >= HALF_WIDTH ? coarseCorridor : corridor).side(x / 16, z / 16) * 16;
    }

    /** How many chunks ahead the predicted corridor currently reaches (BrainImpl widens its search with it). */
    public int reachChunks() {
        return reach;
    }

    private int queued() {
        return worker.getQueue().size() + worker.getActiveCount();
    }

    private void submit(long key) {
        if (!inflight.add(key)) return;
        int ep = epoch.get();
        int cx = ChunkPos.getPackedX(key), cz = ChunkPos.getPackedZ(key);
        double hx = feedHx, hz = feedHz;
        try {
            worker.execute(() -> {
                try {
                    long t0 = System.nanoTime();
                    PredictedChunk c = new PredictedChunk(cx, cz);
                    if (hx != 0 || hz != 0) generator.heading(hx, hz);
                    generator.generate(cx, cz, c);
                    genNanos.addAndGet(System.nanoTime() - t0);
                    generated.incrementAndGet();
                    if (c.isUncertain()) {
                        skippedCount.incrementAndGet();
                        if (skipped.size() > 8192) skipped.clear();
                        skipped.add(key);
                    }
                    else if (ep == epoch.get()) {
                        cache.put(c);
                        coarseCache.remove(key); // (the full one is better)
                    }
                }
                catch (Throwable t) {
                    failed.incrementAndGet();
                    lastError = t.toString();
                }
                finally {
                    inflight.remove(key);
                }
            });
        }
        catch (RejectedExecutionException e) {
            inflight.remove(key);
        }
    }

    // ---------------------------------------------------------------- self-test and status

    /**
     * .vgoto predict test: generate the chunks around you that are loaded for real; they are compared as usual, so the
     * statistics then say how well the generator matches this server.
     */
    public void startSelfTest(World world, ClientPlayerEntity player, int radius) {
        selfTest.clear();
        ChunkPos pc = player.getChunkPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (world.getChunkManager().isChunkLoaded(pc.x + dx, pc.z + dz)) selfTest.add(ChunkPos.toLong(pc.x + dx, pc.z + dz));
            }
        }
        selfTestTotal = selfTest.size();
        validated = invalidatedChunks = 0;
        divergenceSum = divergenceMax = 0;
        recentCount = 0;
        disabledReason = null;
    }

    public List<String> describe() {
        List<String> l = new ArrayList<>();
        long gen = generated.get();
        l.add(String.format("generator: %s", generator.name()));
        double up = (System.nanoTime() - bornAt) / 1e9;
        l.add(String.format("worker: %d/1 busy, queue %d/%d, generated %d (%.2f ms each, %.1f a second, busy %.0f%% of %.0f s), failed %d", worker.getActiveCount(),
            worker.getQueue().size(), QUEUE_MAX, gen, gen == 0 ? 0.0 : genNanos.get() / 1e6 / gen, gen / up, genNanos.get() / 1e9 / up * 100, up, failed.get()));
        l.add(String.format("cache: %d chunks, %.1f MB of %d MB", cache.size(), cache.memoryBytes() / 1048576.0, cache.budgetBytes() >> 20));
        l.add(String.format("corridor: %d chunks wide, all known for %d chunks ahead (%d blocks)%s", 2 * HALF_WIDTH + 1, reach, reach * 16,
            Volytone.get().endlessPrediction.get() ? ", endless: grows while the cache has room" : ", fixed by prediction-lookahead"));
        long qm = coarseMade.get();
        if (COARSE) l.add(String.format("quick prediction: %d chunks (%.2f ms each, %d threads), %d kept, band %d chunks wide, all known for %d chunks ahead; %d left to the full one (structures)",
            qm, qm == 0 ? 0.0 : coarseNanos.get() / 1e6 / qm, coarseThreads, coarseCache.size(), 2 * COARSE_HALF + 1, coarseReach, fullOnly.size()));
        l.add(String.format("compared with the real chunks: %d, differing: %d, mean difference %.1f%%, worst %.1f%%", validated, invalidatedChunks,
            validated == 0 ? 0.0 : divergenceSum / validated * 100, divergenceMax * 100));
        String problems = generator.problems();
        if (skippedCount.get() > 0 || !problems.isEmpty()) l.add(String.format("left unknown: %d chunks%s", skippedCount.get(), problems.isEmpty() ? "" : " (" + problems + ")"));
        if (!placeholders.isEmpty()) l.add(String.format("empty placeholder chunks sent by the server (not compared, predicted instead): %d", placeholders.size()));
        if (selfTestTotal > 0) l.add(String.format("self-test: %d of %d chunks left to generate", selfTest.size(), selfTestTotal));
        if (searches == 0) l.add("flight: no path search yet with prediction running");
        else l.add(String.format("flight: %d of %d path searches used predicted cells; last one: %d predicted cells, radius %d, path %d nodes",
            searchesUsing, searches, lastSearchCells, lastSearchRadius, lastSearchLen));
        if (lastError != null) l.add("last generator error: " + lastError);
        if (disabledReason != null) l.add("OFF: " + disabledReason);
        return l;
    }
}

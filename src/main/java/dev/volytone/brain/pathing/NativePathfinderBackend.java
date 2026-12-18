package dev.volytone.brain.pathing;

import dev.volytone.brain.terrain.PredictedChunk;
import dev.volytone.brain.terrain.TerrainProvider;
import dev.volytone.modules.Volytone;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Nether Pathfinder (babbaj, native A*) as the long-distance planner, fed with what Volytone knows.
 *
 * <pre>
 *   TerrainProvider (REAL chunks, PREDICTED chunks)  --encode-->  native context  --A*-->  long[]
 *   long[] --NativeRouteAdapter (decode, walk every cell against REAL > PREDICTED > UNKNOWN, cut)--> checked route
 *   checked route --guide()--> a far point that BrainImpl hands to FlightPathfinder as its heuristic target
 * </pre>
 *
 * FlightPathfinder stays the one that decides where the elytra goes; the native route only says which way round the caves.
 *
 * Safety rules, all enforced here:
 * <ul>
 * <li>A chunk the native context has not been given is never left to the library: before every request the chunks around the
 *     route are filled with {@link NativeChunkEncoder#solidFill()} (the library would otherwise invent terrain from the seed
 *     with its own, older generator).</li>
 * <li>A real chunk always overwrites a prediction; a prediction that was dropped or evicted is overwritten with solid.</li>
 * <li>The array layout and the meaning of {@code true} are measured, not assumed ({@link NativeGeometry#calibrate}); until that
 *     passed nothing is inserted.</li>
 * <li>Every native call is bound by reflection with its exact signature checked. A signature that doesn't match turns the
 *     backend off with the list of what the jar really has.</li>
 * <li>All native calls run on one thread, in order (inserts before the path request that needs them).</li>
 * </ul>
 *
 * NOT VERIFIED (the jar was not available when this was written, see the SIGNATURES block): the {@code pathFind} overload and
 * the result type. Until {@link Signatures#PATHFIND_DESCRIPTOR} and {@link Signatures#PATHFIND_TAIL} are filled in from
 * {@code javap -s}, the backend does everything else (context, calibration, chunk sync) and reports "pathFind not configured".
 */
public final class NativePathfinderBackend {
    private static final Logger LOG = LoggerFactory.getLogger("Volytone");

    // ====================================================================================================== SIGNATURES
    /**
     * Everything about the native library's Java API that is not measured at run time. Source of each value: NONE of the files
     * supplied contains the nether-pathfinder 1.6 API, so unset values are null (distinct from any real value) and the class
     * and method names below are only used to look things up, then checked.
     *
     * To fill it in: {@code javap -cp nether-pathfinder-1.6.jar -s -public dev.babbaj.pathfinder.NetherPathfinder} (or run the game once:
     * {@code .vgoto predict native} prints every {@code pathFind} overload with its descriptor).
     */
    static final class Signatures {
        private Signatures() {
        }

        /** Class holding the static native methods (recalled, checked at run time). */
        static final String CLASS_NAME = "dev.babbaj.pathfinder.NetherPathfinder";
        /** Exact descriptor of the pathFind overload to use, e.g. "(JIIIIII...)Lsome/Result;". null = not configured. */
        static final String PATHFIND_DESCRIPTOR = "(JIIIIIIZZIZD)Ldev/babbaj/pathfinder/PathSegment;";
        /**
         * Values for the parameters of that overload AFTER the context and the six ints (start xyz, goal xyz), in order, boxed
         * as the parameter types say (Boolean for Z, Integer for I ...). null = not configured.
         */
        static final Object[] PATHFIND_TAIL = {Boolean.FALSE, Boolean.TRUE, Integer.valueOf(2000), Boolean.FALSE, Double.valueOf(0.0)};
        /** Name of the public long[] field (or no-argument method) on the result; null = use the only long[] member there is. */
        static final String RESULT_PACKED_MEMBER = "packed";
    }

    // ====================================================================================================== statics

    public enum State { STARTING, READY, UNAVAILABLE }

    private static volatile NativePathfinderBackend CURRENT;
    private static volatile boolean hasGoal;
    private static volatile double goalX, goalZ;
    private static volatile int goalSerial;
    private static int globalTicks, nextCreateTick;
    private static String lastWarning = "";
    private static volatile String lastStatus = "native pathfinder off";

    /**
     * SET ASIDE: false = the native pathfinder never starts, whatever the settings say, and the library is not in the jar
     * (build.gradle). The code is kept as it is. To bring it back: set this to true, put the nether-pathfinder line back in
     * build.gradle and make the native-pathfinder setting visible again (Volytone).
     */
    public static final boolean ENABLED = false;

    public static NativePathfinderBackend current() {
        return CURRENT;
    }

    /** Where the flight is heading; the backend plans towards it (BrainImpl.tick). */
    public static void setGoal(double x, double z) {
        if (!hasGoal || Math.abs(goalX - x) > 2 || Math.abs(goalZ - z) > 2) goalSerial++;
        goalX = x;
        goalZ = z;
        hasGoal = true;
    }

    public static void clearGoal() {
        hasGoal = false;
    }

    /**
     * A point on the checked native route, about {@code lookBlocks} ahead of the player; null when there is none (backend off,
     * no route yet, route stale, player off the route). Game thread.
     */
    public static BlockPos guide(Vec3d from, double lookBlocks) {
        NativePathfinderBackend b = CURRENT;
        if (b == null || b.state != State.READY) return null;
        NativeRouteAdapter.Route r = b.route;
        if (r == null || b.tick - r.madeTick > 400) return null;
        return NativeRouteAdapter.guide(r, from, lookBlocks);
    }

    public static List<String> describeAll() {
        NativePathfinderBackend b = CURRENT;
        if (b == null) {
            List<String> l = new ArrayList<>();
            l.add(lastStatus);
            return l;
        }
        return b.describe();
    }

    /** Every client tick, after the terrain provider's: the backend exists while predict-terrain and native-pathfinder are on in the Nether. */
    public static void globalTick() {
        if (!ENABLED) {
            lastStatus = "12 pathfinder (native Nether Pathfinder) set aside (disabled in this build)";
            return;
        }
        globalTicks++;
        MinecraftClient mc = MinecraftClient.getInstance();
        Volytone m = Volytone.get();
        TerrainProvider tp = TerrainProvider.current();
        boolean want = m != null && m.predictTerrain.get() && m.nativePathfinder.get() && tp != null
            && mc.world != null && mc.player != null && mc.world.getRegistryKey() == World.NETHER;
        NativePathfinderBackend b = CURRENT;
        // A backend that failed stays as it is (state UNAVAILABLE, reason in .vgoto predict native) until the settings are
        // toggled or the terrain provider is replaced; it is not rebuilt every few seconds.
        if (b != null && (!want || b.owner != tp)) {
            b.close();
            CURRENT = b = null;
        }
        if (!want) {
            lastStatus = "native pathfinder off (needs predict-terrain + native-pathfinder, in the Nether)";
            lastWarning = "";
            return;
        }
        if (b == null) {
            if (globalTicks < nextCreateTick) return;
            nextCreateTick = globalTicks + 200;
            long seed;
            try {
                seed = Long.parseLong(m.terrainSeed.get().trim());
            }
            catch (NumberFormatException e) {
                lastStatus = "native pathfinder: terrain-seed is not a number";
                return;
            }
            CURRENT = b = new NativePathfinderBackend(seed, tp);
        }
        if (b.state == State.READY) b.tick(mc.world, mc.player, tp, m);
    }

    // ====================================================================================================== instance

    private static final byte FILL = 0, PRED = 1, REAL = 2;

    private static final class Sync {
        final byte kind;
        final PredictedChunk ref;

        Sync(byte kind, PredictedChunk ref) {
            this.kind = kind;
            this.ref = ref;
        }
    }

    private static final class Raw {
        final long[] packed;
        final BlockPos start, target;

        Raw(long[] packed, BlockPos start, BlockPos target) {
            this.packed = packed;
            this.start = start;
            this.target = target;
        }
    }

    private final long seed;
    private final TerrainProvider owner;
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "VG native pathfinder");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private volatile State state = State.STARTING;
    private volatile String problem;
    private volatile NativeApi api;
    private volatile long ctx;
    private volatile NativeChunkEncoder enc;
    private volatile String calibrationSummary = "not run yet";

    // game thread only
    private int tick;
    private final HashMap<Long, Sync> synced = new HashMap<>();
    private int lastRequestTick = -1000, lastGoalSerial = -1;
    private int rejectedInARow;

    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicReference<Raw> pending = new AtomicReference<>();
    private volatile NativeRouteAdapter.Route route;
    private volatile String lastRouteNote = "no route yet";
    private volatile String lastError;
    private volatile long inserted, insertFailed, requests, routesChecked, routesRejected, nativeNanos;

    private NativePathfinderBackend(long seed, TerrainProvider owner) {
        this.seed = seed;
        this.owner = owner;
        exec.execute(this::init);
    }

    private void fail(String why) {
        problem = why;
        state = State.UNAVAILABLE;
        LOG.warn("[VG] native pathfinder unavailable: {}", why);
        MinecraftClient.getInstance().execute(() -> {
            Volytone m = Volytone.get();
            if (m != null && !why.equals(lastWarning)) {
                lastWarning = why;
                m.warning("Native pathfinder off: %s", why);
            }
        });
    }

    /** Native thread: bind, calibrate on a throw-away context, then create the real one. */
    private void init() {
        try {
            NativeApi a = NativeApi.bind();
            long probeCtx = a.newContext(0L);
            NativeGeometry.Calibration cal;
            try {
                cal = NativeGeometry.calibrate(new NativeGeometry.Probe() {
                    @Override
                    public void insert(boolean[] data) throws Exception {
                        a.insertChunkData(probeCtx, 0, 0, data);
                    }

                    @Override
                    public boolean visible(double x0, double y0, double z0, double x1, double y1, double z1) throws Exception {
                        return a.isVisible(probeCtx, x0, y0, z0, x1, y1, z1);
                    }
                });
            }
            finally {
                a.freeContext(probeCtx);
            }
            if (!cal.ok()) {
                fail("calibration failed: " + cal.error());
                return;
            }
            calibrationSummary = "chunk layout " + cal.layout() + ", true = solid, insert replaces and copies (measured)";
            this.api = a;
            this.ctx = a.newContext(seed);
            this.enc = new NativeChunkEncoder(cal.layout());
            LOG.info("[VG] native pathfinder ready: {}; pathFind {}", calibrationSummary, a.pathFindReady() ? "configured" : "NOT configured: " + a.pathFindReason());
            state = State.READY;
            if (!a.pathFindReady()) {
                String why = a.pathFindReason();
                MinecraftClient.getInstance().execute(() -> {
                    Volytone m = Volytone.get();
                    if (m != null) m.warning("Native pathfinder: calibrated, but pathFind is not configured yet - %s (run .vgoto predict native)", why);
                });
            }
        }
        catch (Throwable t) {
            fail(t instanceof NativeApi.BindFailure ? t.getMessage() : t.toString());
        }
    }

    private void close() {
        state = State.UNAVAILABLE;
        route = null;
        pending.set(null);
        NativeApi a = api;
        long c = ctx;
        if (a != null && c != 0) {
            if (busy.get()) {
                try {
                    a.cancel(c); // so that a long search doesn't hold the free-up
                }
                catch (Throwable ignored) {
                }
            }
            exec.execute(() -> {
                try {
                    a.freeContext(c);
                }
                catch (Throwable ignored) {
                }
            });
        }
        exec.shutdown();
    }

    // ------------------------------------------------------------------------------------------------ tick (game thread)

    private void tick(World world, ClientPlayerEntity player, TerrainProvider tp, Volytone m) {
        tick++;
        if (tick % 4 == 0) {
            int r = Math.min(MinecraftClient.getInstance().options.getClampedViewDistance() + 1, 24);
            ChunkPos pc = player.getChunkPos();
            int realBudget = 2;
            for (int dx = -r; dx <= r && realBudget > 0; dx++) {
                for (int dz = -r; dz <= r && realBudget > 0; dz++) realBudget -= ensure(world, tp, pc.x + dx, pc.z + dz, realBudget);
            }
        }
        if (tick % 8 == 2) syncPredictions(world, tp);
        consumePending(world, tp);
        maybeRequest(world, player, tp, m);
    }

    /**
     * Make sure the native context holds the best thing known about this chunk: REAL (if loaded) over PREDICTED over solid.
     * Returns the number of real chunks encoded (the game thread pays for those).
     */
    private int ensure(World world, TerrainProvider tp, int cx, int cz, int realBudget) {
        long key = ChunkPos.toLong(cx, cz);
        Sync s = synced.get(key);
        NativeChunkEncoder e = enc;
        if (e == null) return 0;
        if (world.getChunkManager().isChunkLoaded(cx, cz)) {
            if (s != null && s.kind == REAL) return 0;
            if (realBudget <= 0) return 0;
            boolean[] data = e.encodeReal(world, cx, cz);
            queueInsert(cx, cz, data);
            synced.put(key, new Sync(REAL, null));
            return 1;
        }
        PredictedChunk pc = tp.predictedChunk(cx, cz);
        if (pc != null) {
            if (s != null && s.kind == PRED && s.ref == pc) return 0;
            if (s != null && s.kind == REAL) return 0; // the client unloaded it; what we saw is still real
            queueInsert(cx, cz, () -> e.encode(pc));
            synced.put(key, new Sync(PRED, pc));
            return 0;
        }
        if (s == null || s.kind == PRED) { // nobody knows it (or the prediction was dropped): solid, never air
            queueInsert(cx, cz, e.solidFill());
            synced.put(key, new Sync(FILL, null));
        }
        return 0;
    }

    private void syncPredictions(World world, TerrainProvider tp) {
        ArrayList<Long> keys = new ArrayList<>();
        tp.forEachPredicted((k, pc) -> {
            if (keys.size() < 128) keys.add(k);
        });
        for (long k : keys) ensure(world, tp, ChunkPos.getPackedX(k), ChunkPos.getPackedZ(k), 0);
        // predictions that were dropped or evicted since: overwrite with solid
        ArrayList<Long> stale = new ArrayList<>();
        for (var en : synced.entrySet()) if (en.getValue().kind == PRED && tp.predictedChunk(ChunkPos.getPackedX(en.getKey()), ChunkPos.getPackedZ(en.getKey())) != en.getValue().ref) stale.add(en.getKey());
        for (long k : stale) ensure(world, tp, ChunkPos.getPackedX(k), ChunkPos.getPackedZ(k), 0);
        if (synced.size() > 60_000) synced.clear(); // far more than any flight keeps in view; the context is rebuilt lazily as chunks come round again
    }

    private interface DataSupplier {
        boolean[] get();
    }

    private void queueInsert(int cx, int cz, boolean[] data) {
        queueInsert(cx, cz, () -> data);
    }

    private void queueInsert(int cx, int cz, DataSupplier data) {
        NativeApi a = api;
        long c = ctx;
        try {
            exec.execute(() -> {
                try {
                    a.insertChunkData(c, cx, cz, data.get());
                    inserted++;
                }
                catch (Throwable t) {
                    insertFailed++;
                    lastError = "insertChunkData: " + t;
                }
            });
        }
        catch (RuntimeException rejected) {
            // executor shut down: closing
        }
    }

    // ------------------------------------------------------------------------------------------------ requests

    private void maybeRequest(World world, ClientPlayerEntity player, TerrainProvider tp, Volytone m) {
        NativeApi a = api;
        if (a == null || !a.pathFindReady() || !hasGoal || busy.get()) return;
        if (tick - lastRequestTick < 40 && goalSerial == lastGoalSerial) return;
        if (tick - lastRequestTick < 10) return;
        BlockPos start = BlockPos.ofFloored(player.getX(), player.getY() + 0.05, player.getZ());
        if (NativeRouteAdapter.classify(world, tp, start.getX(), start.getY(), start.getZ()) != NativeRouteAdapter.Cell.FREE) return;
        BlockPos target = pickTarget(world, tp, player, m);
        lastRequestTick = tick;
        lastGoalSerial = goalSerial;
        if (target == null) {
            lastRouteNote = "no known open spot ahead to plan to";
            return;
        }
        // Everything the search could touch must be in the context before it runs: unknown chunks become solid, not generated.
        int minCx = (Math.min(start.getX(), target.getX()) >> 4) - 2, maxCx = (Math.max(start.getX(), target.getX()) >> 4) + 2;
        int minCz = (Math.min(start.getZ(), target.getZ()) >> 4) - 2, maxCz = (Math.max(start.getZ(), target.getZ()) >> 4) + 2;
        if ((long) (maxCx - minCx + 1) * (maxCz - minCz + 1) > 4096) {
            lastRouteNote = "planning area too large";
            return;
        }
        int realBudget = 8;
        for (int cx = minCx; cx <= maxCx; cx++) for (int cz = minCz; cz <= maxCz; cz++) realBudget -= ensure(world, tp, cx, cz, realBudget);
        busy.set(true);
        requests++;
        final BlockPos s = start, t = target;
        long c = ctx;
        try {
            exec.execute(() -> {
                try {
                    long t0 = System.nanoTime();
                    long[] packed = a.pathFind(c, s, t);
                    nativeNanos += System.nanoTime() - t0;
                    pending.set(new Raw(packed, s, t));
                }
                catch (Throwable th) {
                    lastError = "pathFind: " + th;
                    pending.set(new Raw(null, s, t));
                }
                finally {
                    busy.set(false);
                }
            });
        }
        catch (RuntimeException e) {
            busy.set(false);
        }
    }

    /** A free 3x3x3 spot, as far along the way to the goal as known terrain allows, at about cruise height. */
    private BlockPos pickTarget(World world, TerrainProvider tp, ClientPlayerEntity p, Volytone m) {
        double dx = goalX - p.getX(), dz = goalZ - p.getZ();
        double dist = Math.hypot(dx, dz);
        if (dist < 48) return null;
        double hx = dx / dist, hz = dz / dist;
        double reach = Math.min(dist, Math.max(64, m.predictionLookahead.get() * 16 - 32));
        int cruise = 95;
        for (double d = reach; d >= 48; d -= 16) {
            int bx = MathHelper.floor(p.getX() + hx * d), bz = MathHelper.floor(p.getZ() + hz * d);
            if (NativeRouteAdapter.classify(world, tp, bx, 64, bz) == NativeRouteAdapter.Cell.UNKNOWN) continue; // whole column unknown
            for (int r = 0; r <= 6; r += 2) {
                for (int k = 0; k < (r == 0 ? 1 : RING.length); k++) {
                    int ox = r == 0 ? 0 : RING[k][0] * r, oz = r == 0 ? 0 : RING[k][1] * r;
                    for (int dy = 0; dy <= 60; dy += 4) {
                        for (int sg = -1; sg <= 1; sg += 2) {
                            if (dy == 0 && sg == 1) continue;
                            int y = cruise + sg * dy;
                            if (y < 6 || y > 121) continue;
                            if (openBox(world, tp, bx + ox, y, bz + oz)) return new BlockPos(bx + ox, y, bz + oz);
                        }
                    }
                }
            }
        }
        return null;
    }

    private static final int[][] RING = {{1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}, {0, -1}, {1, -1}};

    private static boolean openBox(World world, TerrainProvider tp, int x, int y, int z) {
        if (NativeRouteAdapter.classify(world, tp, x, y, z) != NativeRouteAdapter.Cell.FREE) return false;
        for (int ix = -1; ix <= 1; ix++) for (int iy = -1; iy <= 1; iy++) for (int iz = -1; iz <= 1; iz++) {
            if (NativeRouteAdapter.classify(world, tp, x + ix, y + iy, z + iz) != NativeRouteAdapter.Cell.FREE) return false;
        }
        return true;
    }

    private void consumePending(World world, TerrainProvider tp) {
        Raw r = pending.getAndSet(null);
        if (r == null) return;
        routesChecked++;
        try {
            if (r.packed == null) throw new NativeRouteAdapter.Rejected("the native call failed: " + lastError);
            List<BlockPos> pts = NativeRouteAdapter.decode(r.packed, r.start, r.target);
            NativeRouteAdapter.Route rt = NativeRouteAdapter.validate(world, tp, pts, r.target, tick);
            route = rt;
            rejectedInARow = 0;
            lastRouteNote = String.format("%d points, %d checked%s%s", pts.size(), rt.validCount, rt.reachesTarget ? ", reaches the target" : "",
                rt.cutReason == null ? "" : "; cut: " + rt.cutReason);
        }
        catch (NativeRouteAdapter.Rejected e) {
            routesRejected++;
            lastRouteNote = "rejected: " + e.getMessage();
            if (++rejectedInARow >= 3) fail("the native result keeps being rejected (" + e.getMessage() + ") - check Signatures in NativePathfinderBackend");
        }
    }

    // ------------------------------------------------------------------------------------------------ status

    private List<String> describe() {
        List<String> l = new ArrayList<>();
        l.add("native pathfinder: " + state + (problem != null ? " - " + problem : ""));
        l.add("calibration: " + calibrationSummary);
        NativeApi a = api;
        if (a != null) {
            l.add("pathFind: " + (a.pathFindReady() ? "configured" : "NOT configured - " + a.pathFindReason()));
            for (String s : a.overloads()) l.add("  " + s);
        }
        l.add(String.format("chunks given to the native context: %d (failed %d), tracked %d", inserted, insertFailed, synced.size()));
        l.add(String.format("requests %d, checked %d, rejected %d, native time %.1f ms each", requests, routesChecked, routesRejected,
            requests == 0 ? 0.0 : nativeNanos / 1e6 / requests));
        l.add("last route: " + lastRouteNote);
        if (lastError != null) l.add("last native error: " + lastError);
        return l;
    }

    // ====================================================================================================== reflection

    /** The static native methods of the library, bound by name and exact signature. */
    private static final class NativeApi {
        static final class BindFailure extends Exception {
            BindFailure(String m) {
                super(m);
            }
        }

        private final Method newContext, freeContext, insertChunkData, isVisible, cancel, pathFind;
        private final boolean visibleHasMode;
        private final int cacheMissSolid;
        private final String pathFindReason;
        private final List<String> overloads;
        private final String packedMember;

        private NativeApi(Method nc, Method fc, Method ic, Method iv, boolean mode, int miss, Method cancel, Method pf, String pfReason, List<String> overloads) {
            this.newContext = nc;
            this.freeContext = fc;
            this.insertChunkData = ic;
            this.isVisible = iv;
            this.visibleHasMode = mode;
            this.cacheMissSolid = miss;
            this.cancel = cancel;
            this.pathFind = pf;
            this.pathFindReason = pfReason;
            this.overloads = overloads;
            this.packedMember = Signatures.RESULT_PACKED_MEMBER;
        }

        static NativeApi bind() throws BindFailure {
            Class<?> c;
            try {
                c = Class.forName(Signatures.CLASS_NAME);
            }
            catch (ClassNotFoundException e) {
                throw new BindFailure(Signatures.CLASS_NAME + " is not on the class path: is dev.babbaj:nether-pathfinder:1.6 included in the jar (build.gradle), and is the class name right?");
            }
            List<String> all = new ArrayList<>();
            for (Method m : c.getMethods()) if (Modifier.isStatic(m.getModifiers())) all.add(m.getName() + " " + descriptor(m));
            java.util.Collections.sort(all);
            Method nc = exact(c, all, "newContext", long.class, String.class, int.class, int.class, boolean.class);
            Method fc = exact(c, all, "freeContext", long.class);
            Method ic = exact(c, all, "insertChunkData", long.class, int.class, int.class, boolean[].class);
            if (nc.getReturnType() != long.class) throw new BindFailure("newContext does not return long: " + descriptor(nc));
            Method iv = null;
            boolean mode = false;
            int miss = 0;
            try {
                iv = c.getMethod("isVisible", long.class, double.class, double.class, double.class, double.class, double.class, double.class);
            }
            catch (NoSuchMethodException e) {
                try {
                    iv = c.getMethod("isVisible", long.class, int.class, double.class, double.class, double.class, double.class, double.class, double.class);
                    mode = true;
                    miss = c.getField("CACHE_MISS_SOLID").getInt(null);
                }
                catch (ReflectiveOperationException e2) {
                    throw new BindFailure("no usable isVisible (long, [int mode,] 6 doubles) and CACHE_MISS_SOLID in " + c.getName() + "; static methods: " + all);
                }
            }
            if (iv.getReturnType() != boolean.class) throw new BindFailure("isVisible does not return boolean: " + descriptor(iv));
            Method cancel = null;
            try {
                cancel = c.getMethod("cancel", long.class);
            }
            catch (NoSuchMethodException ignored) {
            }
            // pathFind: only the overload that was configured, only with the matching descriptor
            List<String> pf = new ArrayList<>();
            Method chosen = null;
            for (Method m : c.getMethods()) {
                if (m.getName().equals("pathFind") && Modifier.isStatic(m.getModifiers())) {
                    pf.add("pathFind " + descriptor(m));
                    if (Signatures.PATHFIND_DESCRIPTOR != null && descriptor(m).equals(Signatures.PATHFIND_DESCRIPTOR)) chosen = m;
                }
            }
            String reason = null;
            if (Signatures.PATHFIND_DESCRIPTOR == null || Signatures.PATHFIND_TAIL == null) {
                reason = "Signatures.PATHFIND_DESCRIPTOR / PATHFIND_TAIL are not set (pick one of the overloads listed below and fill both in)";
                chosen = null;
            }
            else if (chosen == null) reason = "no pathFind overload has the descriptor " + Signatures.PATHFIND_DESCRIPTOR;
            else {
                Class<?>[] p = chosen.getParameterTypes();
                boolean ok = p.length == 7 + Signatures.PATHFIND_TAIL.length && p[0] == long.class;
                for (int i = 1; ok && i <= 6; i++) ok = p[i] == int.class;
                if (!ok) {
                    reason = "the configured pathFind does not start with (long, 6 ints) followed by " + Signatures.PATHFIND_TAIL.length + " more parameters";
                    chosen = null;
                }
            }
            return new NativeApi(nc, fc, ic, iv, mode, miss, cancel, chosen, reason, pf);
        }

        private static Method exact(Class<?> c, List<String> all, String name, Class<?>... params) throws BindFailure {
            try {
                return c.getMethod(name, params);
            }
            catch (NoSuchMethodException e) {
                throw new BindFailure("no " + name + java.util.Arrays.toString(params) + " in " + c.getName() + "; static methods there: " + all);
            }
        }

        static String descriptor(Method m) {
            return java.lang.invoke.MethodType.methodType(m.getReturnType(), m.getParameterTypes()).toMethodDescriptorString();
        }

        boolean pathFindReady() {
            return pathFind != null;
        }

        String pathFindReason() {
            return pathFindReason;
        }

        List<String> overloads() {
            return overloads;
        }

        long newContext(long seed) throws Exception {
            return (Long) call(newContext, seed, null, 1, 128, false); // seed, no cache dir, Nether, 128 high, no allocator
        }

        void freeContext(long ctx) throws Exception {
            call(freeContext, ctx);
        }

        void cancel(long ctx) throws Exception {
            if (cancel != null) call(cancel, ctx);
        }

        void insertChunkData(long ctx, int cx, int cz, boolean[] data) throws Exception {
            call(insertChunkData, ctx, cx, cz, data);
        }

        boolean isVisible(long ctx, double x0, double y0, double z0, double x1, double y1, double z1) throws Exception {
            Object r = visibleHasMode ? call(isVisible, ctx, cacheMissSolid, x0, y0, z0, x1, y1, z1) : call(isVisible, ctx, x0, y0, z0, x1, y1, z1);
            return (Boolean) r;
        }

        /** The packed long[] of the route from start to goal; an empty array when there is none. */
        long[] pathFind(long ctx, BlockPos s, BlockPos g) throws Exception {
            Object[] args = new Object[7 + Signatures.PATHFIND_TAIL.length];
            args[0] = ctx;
            args[1] = s.getX();
            args[2] = s.getY();
            args[3] = s.getZ();
            args[4] = g.getX();
            args[5] = g.getY();
            args[6] = g.getZ();
            System.arraycopy(Signatures.PATHFIND_TAIL, 0, args, 7, Signatures.PATHFIND_TAIL.length);
            Object res = call(pathFind, args);
            if (res == null) return new long[0];
            if (res instanceof long[] l) return l;
            return extractPacked(res);
        }

        private long[] extractPacked(Object res) throws Exception {
            Class<?> rc = res.getClass();
            List<Object> found = new ArrayList<>();
            for (java.lang.reflect.Field f : rc.getFields()) {
                if (f.getType() == long[].class && (packedMember == null || f.getName().equals(packedMember))) found.add(f.get(res));
            }
            for (Method m : rc.getMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == long[].class && !Modifier.isStatic(m.getModifiers())
                    && (packedMember == null || m.getName().equals(packedMember))) found.add(m.invoke(res));
            }
            if (found.size() != 1) throw new IllegalStateException("expected exactly one long[] member on " + rc.getName() + ", found " + found.size() + " (set Signatures.RESULT_PACKED_MEMBER)");
            Object v = found.get(0);
            return v == null ? new long[0] : (long[]) v;
        }

        private static Object call(Method m, Object... args) throws Exception {
            try {
                return m.invoke(null, args);
            }
            catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception ex) throw ex;
                if (cause instanceof Error er) throw er;
                throw e;
            }
        }
    }
}

package dev.volytone.brain.route;

import dev.volytone.brain.FpsLog;
import dev.volytone.brain.pathing.FlightPathfinder;
import dev.volytone.brain.terrain.PredictedChunk;
import dev.volytone.brain.terrain.TerrainProvider;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.PalettedContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The long route of a flight through the Nether's caves: which way to go for the next thousand blocks or two.
 * <p>
 * The game thread hands over copies of the chunks as they load ({@link #tick}). Everything else happens on a thread of its
 * own, at low priority: reading them, remembering them after they are left behind, adding the predicted ones, and working out
 * the cheapest way through all of it every few seconds. What comes out is a {@link RouteField}, which never changes any more.
 */
public final class RoutePlanner {
    /**
     * The numbers it works with.
     *
     * @param ahead        how much of the way to look at (blocks)
     * @param every        ticks from one route to the next
     * @param unknown      how many times more than an average block of way one costs where nothing is known
     * @param leave        what it costs to leave the known terrain at all (blocks of way)
     * @param near         how far along the route (blocks) the full prediction is asked for, where only the quick one is known
     * @param exploreEvery ticks from one route to the next at least, while the chunks it asked for come in
     * @param most         chunks remembered at most
     * @param farLength    how far ahead the rough map of the terrain reaches (blocks; 0: no rough map)
     * @param farHalf      ... and how far to each side of the line to the goal
     */
    public record Rules(double wall, int floorClearance, double floorWeight, double ceilingWeight, double floorTouch, double lava, double tight, double ahead, int every,
                        double unknown, double leave, double near, int exploreEvery, int most, double farLength, double farHalf) {
        private RouteChunk.Costs costs() {
            return new RouteChunk.Costs(wall, floorClearance, floorWeight, ceilingWeight, floorTouch, lava, tight);
        }
    }

    /**
     * Where to go.
     *
     * @param y      feet height, NaN when any will do
     * @param spots  once its surroundings have loaded: the feet blocks (BlockPos.asLong) any of which will do, otherwise null
     * @param costs  what is wrong with each of them, in blocks of way
     */
    public record Goal(double x, double z, double y, long[] spots, float[] costs) {
        boolean samePlace(Goal o) {
            return o != null && x == o.x && z == o.z && Double.compare(y, o.y) == 0;
        }
    }

    private record Copy(int cx, int cz, List<PalettedContainer<BlockState>> sections) {
    }

    /** wanted: the chunks to predict for this route, quick [0] and full [1]. */
    private record Answer(int number, Goal goal, RouteField field, long[][] wanted) {
    }

    private static final Logger LOG = LoggerFactory.getLogger("Volytone");
    private static final int SECTIONS = PredictedChunk.HEIGHT / 16;
    /** Chunks copied per tick at most: everything around is there within a second of the start. */
    private static final int PER_TICK = 40;
    /** Ticks before a loaded chunk is read again: players, lava and the server change things. */
    private static final int AGAIN = 300;
    /** What an average block of the way costs; blocks it costs to leave what is known sideways. */
    private static final double PER_BLOCK = 1.25, LEAVE_SIDE = 150;
    private static final long[][] NOTHING = {new long[0], new long[0]};
    /** How far to the side and back to look, and how much worse than here a place may be (blocks). */
    private static final double SIDE = 1000, BACK = 400, BEYOND = 150;

    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread t = new Thread(r, "VG route planner");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return FpsLog.watch(t);
    });

    // ---------------------------------------------------------------- game thread

    /** When each loaded chunk around was copied. */
    private final Long2IntOpenHashMap copied = new Long2IntOpenHashMap();
    private int tick, planAt, asked, wanted, askedAt, explored;
    private boolean exploring;
    private Goal goal;
    private boolean complete;
    /** Dead ends found on this flight (x, y, z, radius, cost each), newest last; and the copy the planner's thread reads. */
    private final List<double[]> deadEnds = new ArrayList<>();
    private volatile double[] avoidNow = new double[0];
    /** Dead ends remembered at most. */
    private static final int MOST_DEAD_ENDS = 24;

    /**
     * A dead end at this place: from now on the long route keeps away from it (cost extra blocks of way at the place itself, less
     * further out, nothing beyond radius), and it is worked out again right away. Close to one known already, that one only
     * gets dearer: going back there twice is worse than once.
     */
    public void avoid(double x, double y, double z, double radius, double cost, boolean now) {
        double[] same = null;
        for (double[] d : deadEnds) {
            if (Math.sqrt((d[0] - x) * (d[0] - x) + (d[1] - y) * (d[1] - y) + (d[2] - z) * (d[2] - z)) < Math.max(d[3], radius) / 2) {
                same = d;
                break;
            }
        }
        if (same != null) {
            same[4] += cost;
            same[3] = Math.max(same[3], radius);
        }
        else {
            deadEnds.add(new double[] {x, y, z, radius, cost});
            if (deadEnds.size() > MOST_DEAD_ENDS) deadEnds.remove(0);
        }
        double[] all = new double[deadEnds.size() * 5];
        for (int i = 0; i < deadEnds.size(); i++) System.arraycopy(deadEnds.get(i), 0, all, i * 5, 5);
        avoidNow = all;
        if (now) { // (otherwise with the next route, in a few seconds)
            planAt = tick;
            wanted = asked + 1;
        }
    }

    /** How many dead ends are remembered. */
    public int deadEnds() {
        return deadEnds.size();
    }

    public RoutePlanner() {
        copied.defaultReturnValue(-1);
    }

    /**
     * Every tick of a flight below the Nether's roof.
     *
     * @param view     chunks around the player that may be loaded
     * @param goal     a new one only when something about it has changed
     * @param terrain  the predicted terrain, null without
     */
    public void tick(World world, Vec3d pos, int view, Goal goal, TerrainProvider terrain, Rules rules) {
        tick++;
        int pcx = (int) Math.floor(pos.x) >> 4, pcz = (int) Math.floor(pos.z) >> 4;
        List<Copy> copies = collect(world, pcx, pcz, view);
        try {
            if (!copies.isEmpty()) worker.execute(() -> read(copies));
            if (goal != this.goal) {
                if (!goal.samePlace(this.goal)) wanted = asked + 1;
                this.goal = goal;
                planAt = tick;
            }
            if (terrain != null) explore(terrain, rules);
            far(pos, this.goal, terrain, rules);
            // (one at a time, and the first one when everything that has loaded is in, or after a second)
            boolean busy = answer.number < asked && failures < 3;
            if (busy || tick < planAt || !complete && tick < 20) return;
            int number = ++asked;
            askedAt = tick;
            planAt = tick + Math.max(10, rules.every);
            double half = terrain == null ? Double.NaN : terrain.halfWidth(), side = terrain == null ? 0 : terrain.side(pos.x, pos.z);
            double[] avoid = avoidNow;
            worker.execute(() -> plan(number, pos, goal, half, side, terrain, rules, avoid));
        }
        catch (RejectedExecutionException ignored) {
            // closed meanwhile
        }
    }

    /** Have the chunks predicted that the newest route would go on through, and look again as soon as they are known. */
    private void explore(TerrainProvider terrain, Rules rules) {
        Answer a = answer;
        if (a.number > explored) {
            explored = a.number;
            exploring = goal.samePlace(a.goal) && a.wanted[0].length + a.wanted[1].length > 0;
            long[][] w = exploring ? a.wanted : NOTHING;
            terrain.want(w[0], w[1]);
        }
        else if (exploring && terrain.wantedDone()) {
            exploring = false;
            planAt = Math.min(planAt, Math.max(tick, askedAt + Math.max(1, rules.exploreEvery)));
        }
    }

    /** Copies of the chunks that have loaded since the last tick, nearest first, and of one that was copied long ago. */
    private List<Copy> collect(World world, int pcx, int pcz, int view) {
        List<Copy> out = new ArrayList<>();
        if (tick % 20 == 0) {
            copied.keySet().removeIf((long key) -> {
                int cx = (int) key, cz = (int) (key >> 32);
                return Math.max(Math.abs(cx - pcx), Math.abs(cz - pcz)) > view + 2 || !world.getChunkManager().isChunkLoaded(cx, cz);
            });
        }
        complete = true;
        long old = 0;
        int oldAt = tick - AGAIN;
        for (int r = 0; r <= view; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz += Math.abs(dx) == r || r == 0 ? 1 : 2 * r) {
                    int cx = pcx + dx, cz = pcz + dz;
                    if (!TerrainProvider.realChunk(world, cx, cz)) continue;
                    long key = RouteMap.key(cx, cz);
                    int at = copied.get(key);
                    if (at >= 0) {
                        if (at < oldAt) {
                            oldAt = at;
                            old = key;
                        }
                    }
                    else if (out.size() < PER_TICK) {
                        out.add(copy(world, cx, cz));
                        copied.put(key, tick);
                    }
                    else complete = false;
                }
            }
        }
        if (oldAt < tick - AGAIN && out.size() < PER_TICK) {
            out.add(copy(world, (int) old, (int) (old >> 32)));
            copied.put(old, tick);
        }
        return out;
    }

    private static Copy copy(World world, int cx, int cz) {
        ChunkSection[] all = world.getChunk(cx, cz).getSectionArray();
        int first = -world.getBottomY() >> 4; // the one that starts at y 0
        List<PalettedContainer<BlockState>> sections = new ArrayList<>(SECTIONS);
        for (int i = first; i < first + SECTIONS; i++) {
            ChunkSection s = i < 0 || i >= all.length ? null : all[i];
            sections.add(s == null || s.isEmpty() ? null : s.getBlockStateContainer().copy());
        }
        return new Copy(cx, cz, sections);
    }

    /** A chunk turned out different from what was expected: read it (again) and work the route out anew, right away. */
    public void changed(int cx, int cz) {
        copied.remove(RouteMap.key(cx, cz));
        planAt = tick;
        wanted = asked + 1;
    }

    /** Is the answer to the last {@link #changed}, or the first one to a new goal, still missing? */
    public boolean late() {
        return answer.number < wanted && failures < 3;
    }

    /** The newest route, null when there is none. */
    public RouteField field() {
        Answer a = answer;
        return goal != null && goal.samePlace(a.goal) ? a.field : null;
    }

    public void close() {
        worker.shutdownNow();
        farWorker.shutdownNow();
        Far m = farNow;
        if (m != null && (lastMap == null || !m.terrain.equals(lastTerrain) || m.map.cells >= lastMap.cells / 2)) {
            lastTerrain = null; // (never this map under the other one's name)
            lastMap = m.map.terrainOnly();
            lastTerrain = m.terrain;
        }
    }

    // ---------------------------------------------------------------- the rough map, on a thread of its own

    private final ThreadPoolExecutor farWorker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread t = new Thread(r, "VG far map");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return FpsLog.watch(t);
    });
    /** A rough map, the goal and the place it was made for, and the terrain it was made from ({@link TerrainProvider#source}). */
    private record Far(FarMap map, Goal goal, double fromX, double fromZ, String terrain) {
    }

    /**
     * The last flight's: after a pause, or for the next goal from here, most of the new one is in it (it took 10 to 20 s). Not a
     * much smaller one's after it: that is only the way back to where it was paused.
     */
    private static volatile FarMap lastMap;
    private static volatile String lastTerrain;

    /** The newest one (in one piece: the planner's thread must not take a map for another goal's), and whether one is being made. */
    private volatile Far farNow;
    private volatile boolean farBusy;
    private volatile String farState = "";

    /** A rough map for this goal that still reaches well ahead, or one being made. */
    private void far(Vec3d pos, Goal goal, TerrainProvider terrain, Rules rules) {
        if (farBusy || rules.farLength <= 0 || terrain == null || goal == null) return;
        Far m = farNow;
        if (m != null && goal.samePlace(m.goal)) {
            double hx = goal.x - m.fromX, hz = goal.z - m.fromZ, len = Math.hypot(hx, hz);
            double done = len < 1 ? 0 : ((pos.x - m.fromX) * hx + (pos.z - m.fromZ) * hz) / len;
            // (the goal is in it, or half of it is still ahead)
            if (len <= rules.farLength || done < rules.farLength / 2) return;
        }
        FarMap.Density d = terrain.density();
        if (d == null) return; // (none, or not built yet: asked again next tick)
        farBusy = true;
        double fx = pos.x, fz = pos.z;
        String source = terrain.source();
        FarMap last = m != null && source.equals(m.terrain) ? m.map : null, before = source.equals(lastTerrain) ? lastMap : null;
        try {
            farWorker.execute(() -> {
                try {
                    FarMap made = new FarMap(fx, fz, goal.x, goal.z, rules.farLength, rules.farHalf);
                    made.build(d, last == null || before != null && made.shares(before) > made.shares(last) ? before : last);
                    farNow = new Far(made, goal, fx, fz, source);
                    farState = String.format(", rough map %.0f x %.0f blocks in %.1f s", Math.min(rules.farLength, Math.hypot(goal.x - fx, goal.z - fz)), 2 * rules.farHalf, (made.sampleNanos + made.solveNanos) / 1e9);
                    LOG.info("[VG] rough map of the terrain ahead: {} points for {} cells ({} kept from the last one) in {} s, costs in {} s", made.samples, made.cells, made.kept, String.format("%.1f", made.sampleNanos / 1e9), String.format("%.1f", made.solveNanos / 1e9));
                    if (FarMap.ADAPT_CHECK) LOG.info("[VG] rough map, one point a cell: {}", made.checkReport());
                }
                catch (CancellationException e) {
                    // closed meanwhile: nobody needs it any more
                }
                catch (Throwable t) {
                    lastError = "rough map: " + t;
                    LOG.warn("[VG] the rough map could not be made", t);
                }
                finally {
                    farBusy = false;
                }
            });
        }
        catch (RejectedExecutionException e) {
            farBusy = false;
        }
    }

    // ---------------------------------------------------------------- its own thread

    private final Reference2ByteOpenHashMap<BlockState> kinds = new Reference2ByteOpenHashMap<>();
    private RouteMap map;
    private TerrainProvider predictedBy;

    private volatile Answer answer = new Answer(0, null, null, NOTHING);
    private volatile int failures;
    private volatile String state = "", lastError;

    private void read(List<Copy> copies) {
        for (Copy c : copies) {
            try {
                PredictedChunk p = new PredictedChunk(c.cx, c.cz);
                BlockState last = null;
                int kind = 0;
                for (int i = 0; i < SECTIONS; i++) {
                    PalettedContainer<BlockState> s = c.sections.get(i);
                    if (s == null) continue;
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                BlockState st = s.get(x, y, z);
                                if (st != last) {
                                    last = st;
                                    kind = kind(st);
                                }
                                if (kind == 1) p.setSolid(x, i << 4 | y, z);
                                else if (kind == 2) p.setLava(x, i << 4 | y, z);
                            }
                        }
                    }
                }
                if (map != null) map.put(p, true);
                else early.add(p);
            }
            catch (Throwable t) {
                lastError = "reading a chunk: " + t;
            }
        }
    }

    /** Chunks read before the first plan says what things cost. */
    private final List<PredictedChunk> early = new ArrayList<>();

    /** 0 open, 1 in the way, 2 lava or fire: what {@link FlightPathfinder} makes of it. */
    private int kind(BlockState st) {
        if (st.isAir()) return 0;
        if (kinds.containsKey(st)) return kinds.getByte(st);
        int k;
        try {
            k = st.getFluidState().isIn(FluidTags.LAVA) || st.isOf(Blocks.FIRE) || st.isOf(Blocks.SOUL_FIRE) ? 2
                : FlightPathfinder.blocks(EmptyBlockView.INSTANCE, BlockPos.ORIGIN, st) ? 1 : 0;
        }
        catch (RuntimeException e) {
            k = 1; // a block of some mod that needs its world to say how big it is
        }
        kinds.put(st, (byte) k);
        return k;
    }

    private void plan(int number, Vec3d pos, Goal goal, double bandHalf, double bandSide, TerrainProvider terrain, Rules rules, double[] avoid) {
        RouteField f = null;
        long[][] want = NOTHING;
        try {
            long t0 = System.nanoTime();
            if (map == null) {
                map = new RouteMap(rules.costs());
                for (PredictedChunk p : early) map.put(p, true);
                early.clear();
            }
            map.costs(rules.costs());
            map.avoid(avoid);
            Far fm = farNow;
            map.far(fm != null && goal.samePlace(fm.goal) && rules.farLength > 0 ? fm.map : null);
            if (terrain != predictedBy) map.dropPredicted();
            predictedBy = terrain;
            double hx = goal.x - pos.x, hz = goal.z - pos.z, len = Math.hypot(hx, hz);
            double ux = len < 1 ? 0 : hx / len, uz = len < 1 ? 0 : hz / len;
            if (terrain != null) {
                // (the full predictions first: a quick one never replaces them)
                terrain.forEachPredicted((key, c) -> {
                    double along = (c.chunkX * 16 + 8 - pos.x) * ux + (c.chunkZ * 16 + 8 - pos.z) * uz;
                    if (along < rules.ahead && along > -BACK) map.put(c, RouteMap.FULL);
                });
                terrain.forEachCoarse((key, c) -> {
                    double along = (c.chunkX * 16 + 8 - pos.x) * ux + (c.chunkZ * 16 + 8 - pos.z) * uz;
                    if (along < rules.ahead && along > -BACK) map.put(c, RouteMap.COARSE);
                });
            }
            map.trim((int) Math.floor(pos.x) >> 4, (int) Math.floor(pos.z) >> 4, ux, uz, rules.most, BACK / 16 + 2);
            f = map.solve(pos.x, pos.y + 0.05, pos.z, goal.x, goal.z, goal.y, goal.spots, goal.costs, SIDE, BACK, rules.ahead, PER_BLOCK, rules.unknown, rules.leave, LEAVE_SIDE, bandHalf, bandSide, BEYOND);
            if (f != null && terrain != null) want = map.wanted(f, (int) Math.floor(pos.x), (int) Math.floor(pos.y + 0.05), (int) Math.floor(pos.z), rules.near);
            int real = map.realSize(), coarse = map.coarseSize();
            state = String.format("%d chunks known (%d seen, %d predicted, %d of them quickly), worked out in %d ms%s", map.size(), real, map.size() - real, coarse, (System.nanoTime() - t0) / 1_000_000,
                f == null ? ", nothing to go by yet" : f.reachable((int) Math.floor(pos.x), (int) Math.floor(pos.y + 0.05), (int) Math.floor(pos.z)) ? f.toGoal ? ", as far as the goal" : "" : ", no way on from here");
            failures = 0;
        }
        catch (Throwable t) {
            lastError = "planning: " + t;
            if (failures++ == 0) LOG.warn("[VG] the long route could not be worked out", t);
        }
        answer = new Answer(number, goal, f, want);
    }

    /** One line for the status. */
    public String describe() {
        String s = state.isEmpty() ? "working it out" : state;
        s += farState;
        return lastError == null ? s : s + " (last error: " + lastError + ")";
    }
}

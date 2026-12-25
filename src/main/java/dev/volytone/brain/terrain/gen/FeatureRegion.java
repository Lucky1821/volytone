package dev.volytone.brain.terrain.gen;

import it.unimi.dsi.fastutil.ints.IntArraySet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.entry.RegistryEntryList;
import net.minecraft.fluid.Fluid;
import net.minecraft.fluid.Fluids;
import net.minecraft.util.math.BlockBox;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.random.ChunkRandom;
import net.minecraft.util.math.random.RandomSeed;
import net.minecraft.util.math.random.Xoroshiro128PlusPlusRandom;
import net.minecraft.world.Heightmap;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.source.MultiNoiseBiomeSource;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.ProtoChunk;
import net.minecraft.world.dimension.DimensionType;
import net.minecraft.world.gen.GenerationStep;
import net.minecraft.world.gen.chunk.ChunkGenerator;
import net.minecraft.world.gen.feature.PlacedFeature;
import net.minecraft.world.gen.feature.util.PlacedFeatureIndexer;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * Vanilla's decoration step (ChunkGenerator.generateFeatures) for the Nether: the structures' blocks and every feature of
 * every biome - basalt columns, delta pools and pillars, huge fungi, glowstone, springs, ores, magma...
 * <ul>
 * <li>Decorating a chunk writes into its 8 neighbours too (vanilla's ChunkRegion of radius 1), so a chunk is final once it and
 * its 8 neighbours are decorated, and decorating a chunk needs the terrain of its 8 neighbours: 5x5 chunks of terrain for one
 * final chunk. Chunks are kept (LRU, {@link #MAX_CHUNKS}) so a corridor generates each chunk's terrain and features about
 * once, as the game does.</li>
 * <li>The loop is vanilla's: population seed from the chunk's corner, then per step the structures reaching into the chunk and
 * the features of every biome found in the 3x3 chunks, in the generator's own feature order
 * ({@code indexedFeaturesListSupplier}), each with its decorator seed.</li>
 * <li>All of it sees a stand-in world ({@link StandInWorld}): blocks from the chunks here, biomes from the biome source, the
 * Nether's height (256, so random heights come out as in the game), every heightmap at 128 (the bedrock roof). Lava that the
 * game would set flowing is noted, and followed at the end ({@link LavaFlow}). Anything else they ask for fails: a feature
 * that fails is left out and counted, a structure that fails leaves the chunks it could reach unknown.</li>
 * <li>Which chunk's features run first differs from the game (it depends on the order chunks were loaded there): where two
 * neighbours' features overlap, a few blocks can come out differently.</li>
 * </ul>
 * One worker thread (called from the synchronized VanillaNetherGenerator.generate), and a second one that only makes terrain
 * ahead of it ({@link #prepare}).
 */
final class FeatureRegion {
    static final int MAX_CHUNKS = 400;
    /** Run the biomes' features (else only the structures). Set from tuning predict.features. */
    static volatile boolean FEATURES = true;
    private static final int ROOF_TOP = 128;
    /** Chunks of terrain the second thread makes ahead at most. */
    private static final int STORE = 64;

    interface Terrain {
        /** Called on both threads. */
        ProtoChunk terrain(int cx, int cz);

        /** The structures with a piece in the chunk, in placing order; null when one near it couldn't be built. */
        List<NetherStructures.Start> structures(int cx, int cz);
    }

    private static final class Slot {
        final ProtoChunk chunk;
        boolean decorated, broken; // broken: a structure in it couldn't be built or placed
        final LongArrayList springs = new LongArrayList(); // lava the game sets flowing in this chunk
        long[] flow; // where it runs (worked out when a chunk next to it is asked for)
        Set<RegistryEntry<Biome>> biomes;

        Slot(ProtoChunk chunk) {
            this.chunk = chunk;
        }
    }

    private final long seed;
    private final Terrain terrain;
    private final ChunkGenerator generator;
    private final MultiNoiseBiomeSource biomeSource;
    private final NetherBiomes columns;
    private final List<PlacedFeatureIndexer.IndexedFeatures> indexed;
    private final World world;
    private final LinkedHashMap<Long, Slot> chunks = new LinkedHashMap<>(512, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Slot> e) {
            if (size() <= MAX_CHUNKS) return false;
            here.remove(e.getKey());
            return true;
        }
    };
    /** Which chunks are in there, for the second thread. */
    private final Set<Long> here = ConcurrentHashMap.newKeySet();
    /** Terrain that is being made or has been made ahead, until the chunk is asked for. */
    private final ConcurrentHashMap<Long, FutureTask<ProtoChunk>> ahead = new ConcurrentHashMap<>();
    private int centerX, centerZ; // the chunk being decorated: writes only within one chunk of it
    private final Slot[] grid = new Slot[9]; // it and its neighbours

    FeatureRegion(long seed, Terrain terrain, ChunkGenerator generator, MultiNoiseBiomeSource biomeSource, NetherBiomes columns,
                  DynamicRegistryManager registries, DimensionType nether, List<PlacedFeatureIndexer.IndexedFeatures> indexed) {
        this.seed = seed;
        this.terrain = terrain;
        this.generator = generator;
        this.biomeSource = biomeSource;
        this.columns = columns;
        this.indexed = indexed;
        this.world = new World(seed, registries, nether);
    }

    private double headingX = 1, headingZ;
    private int[][] order = order(headingX, headingZ);

    /**
     * Where neighbours' features overlap, the one decorated last wins, and a huge fungus counts another one's cap as a floor.
     * On a flight into new land the server generates (and so decorates) the chunks nearest to the player first: do the same.
     */
    void heading(double x, double z) {
        if (x == headingX && z == headingZ) return;
        order = order(headingX = x, headingZ = z);
    }

    private static int[][] order(double x, double z) {
        int[][] o = new int[9][];
        for (int i = 0; i < 9; i++) o[i] = new int[]{i / 3 - 1, i % 3 - 1};
        Arrays.sort(o, Comparator.comparingDouble(d -> d[0] * x + d[1] * z));
        return o;
    }

    /** Features that failed, and the last reason (for .vgoto predict). */
    final AtomicLong failures = new AtomicLong();
    volatile String lastError;

    /**
     * The chunk with its own and its neighbours' structures and features: what the game has once the chunk is fully generated.
     * Null when a structure there couldn't be built or placed.
     */
    ProtoChunk finalChunk(int cx, int cz) {
        boolean ok = true;
        if (!FEATURES && bare(cx, cz)) return entry(cx, cz).chunk;
        for (int[] d : order) ok &= decorate(cx + d[0], cz + d[1]);
        return ok ? entry(cx, cz).chunk : null;
    }

    /** No structure in the chunk or around it: without features, its terrain is all there is. */
    private boolean bare(int cx, int cz) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                List<NetherStructures.Start> l = terrain.structures(cx + dx, cz + dz);
                if (l == null || !l.isEmpty()) return false;
            }
        }
        return true;
    }

    /** After {@link #finalChunk}: the cells of the chunk the lava of the springs in and around it runs through. */
    void lavaFlow(int cx, int cz, LongConsumer out) {
        if (!FEATURES) return;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Slot e = entry(cx + dx, cz + dz);
                if (e.flow == null) e.flow = e.springs.isEmpty() ? new long[0] : flow(cx + dx, cz + dz, e);
                for (long l : e.flow) {
                    if (BlockPos.unpackLongX(l) >> 4 == cx && BlockPos.unpackLongZ(l) >> 4 == cz) out.accept(l);
                }
            }
        }
    }

    private final BlockPos.Mutable cell = new BlockPos.Mutable();
    private final Slot[] round = new Slot[9]; // the chunk whose springs are flowing and its neighbours (null: not made)
    private int roundX, roundZ;

    private long[] flow(int cx, int cz, Slot e) {
        roundX = cx - 1;
        roundZ = cz - 1;
        for (int i = 0; i < 9; i++) round[i] = chunks.get(ChunkPos.toLong(roundX + i / 3, roundZ + i % 3));
        long[] flow = new LavaFlow(this::forLava).run(e.springs.toLongArray());
        java.util.Arrays.fill(round, null);
        return flow;
    }

    /** A cell as lava sees it ({@link LavaFlow.Cells}). */
    private int forLava(int x, int y, int z) {
        int rx = (x >> 4) - roundX, rz = (z >> 4) - roundZ;
        Slot e = y < 0 || y >= ROOF_TOP ? null : rx >= 0 && rx <= 2 && rz >= 0 && rz <= 2 ? round[rx * 3 + rz] : chunks.get(ChunkPos.toLong(x >> 4, z >> 4));
        if (e == null) return LavaFlow.BLOCKED;
        if (y < VanillaNetherGenerator.LOW) return LavaFlow.SOURCE; // not made: the lava sea, where a fall ends
        BlockState st = e.chunk.getBlockState(cell.set(x, y, z));
        if (st.isAir()) return LavaFlow.OPEN;
        if (st.isOf(Blocks.LAVA)) return LavaFlow.SOURCE;
        return st.blocksMovement() || !st.getFluidState().isEmpty() ? LavaFlow.BLOCKED : LavaFlow.OPEN;
    }

    private Slot entry(int cx, int cz) {
        long k = ChunkPos.toLong(cx, cz);
        Slot e = chunks.get(k);
        if (e == null) {
            e = new Slot(made(k));
            chunks.put(k, e);
            here.add(k);
            ahead.remove(k);
        }
        return e;
    }

    private FutureTask<ProtoChunk> task(long k) {
        return new FutureTask<>(() -> terrain.terrain(ChunkPos.getPackedX(k), ChunkPos.getPackedZ(k)));
    }

    /** Nobody needs the chunks any more ({@link VanillaNetherGenerator#close}). */
    volatile boolean closed;

    /** The terrain of a chunk: made ahead, or now. */
    private ProtoChunk made(long k) {
        if (closed) throw new IllegalStateException("closed");
        FutureTask<ProtoChunk> mine = task(k), t = ahead.putIfAbsent(k, mine);
        if (t == null) (t = mine).run();
        try {
            return t.get();
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
        catch (ExecutionException ex) {
            ahead.remove(k);
            if (ex.getCause() instanceof Error er) throw er;
            throw ex.getCause() instanceof RuntimeException r ? r : new IllegalStateException(ex.getCause());
        }
    }

    /**
     * On a second thread: make the terrain that the next chunks will need, while the first thread decorates. Terrain is more
     * than half of the work, and no chunk's terrain depends on another one's. Until stop says so: never interrupted, as making
     * terrain can read the game's jar (see TerrainProvider.stop).
     */
    void prepare(long[] next, BooleanSupplier stop) {
        int r = FEATURES ? 2 : 0;
        // what was made for a way the flight doesn't take any more
        ahead.entrySet().removeIf(e -> e.getValue().isDone() && !near(e.getKey(), next, r));
        for (long key : next) {
            for (int i = 0; i < (2 * r + 1) * (2 * r + 1); i++) {
                long k = ChunkPos.toLong(ChunkPos.getPackedX(key) + i / (2 * r + 1) - r, ChunkPos.getPackedZ(key) + i % (2 * r + 1) - r);
                if (here.contains(k) || ahead.containsKey(k)) continue;
                if (ahead.size() >= STORE || stop.getAsBoolean()) return;
                FutureTask<ProtoChunk> t = task(k);
                if (ahead.putIfAbsent(k, t) == null) t.run();
            }
        }
    }

    private static boolean near(long k, long[] keys, int r) {
        int x = ChunkPos.getPackedX(k), z = ChunkPos.getPackedZ(k);
        for (long o : keys) if (Math.abs(ChunkPos.getPackedX(o) - x) <= r && Math.abs(ChunkPos.getPackedZ(o) - z) <= r) return true;
        return false;
    }

    private Set<RegistryEntry<Biome>> biomes(Slot e) {
        if (e.biomes == null) {
            Set<RegistryEntry<Biome>> s = new ObjectArraySet<>();
            int qx = e.chunk.getPos().getStartX() >> 2, qz = e.chunk.getPos().getStartZ() >> 2;
            for (int x = 0; x < 4; x++) {
                for (int z = 0; z < 4; z++) s.add(columns.get(qx + x, qz + z));
            }
            e.biomes = s;
        }
        return e.biomes;
    }

    /** False when a structure there couldn't be built or placed. */
    private boolean decorate(int cx, int cz) {
        Slot e = entry(cx, cz);
        if (e.decorated) return !e.broken;
        Set<RegistryEntry<Biome>> found = new ObjectArraySet<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) found.addAll(biomes(grid[(dx + 1) * 3 + dz + 1] = entry(cx + dx, cz + dz)));
        }
        entry(cx, cz); // keep it the most recently used
        found.retainAll(biomeSource.getBiomes());
        e.decorated = true;
        List<NetherStructures.Start> structures = terrain.structures(cx, cz);
        if (structures == null) {
            e.broken = true;
            return false;
        }
        centerX = cx;
        centerZ = cz;
        ChunkRandom random = new ChunkRandom(new Xoroshiro128PlusPlusRandom(RandomSeed.getSeed()));
        long population = random.setPopulationSeed(seed, cx << 4, cz << 4);
        BlockPos origin = new BlockPos(cx << 4, 0, cz << 4);
        int steps = Math.max(GenerationStep.Feature.values().length, indexed.size());
        for (int step = 0; step < steps; step++) {
            for (NetherStructures.Start st : structures) { // they come first in a step
                if (st.step() != step) continue;
                random.setDecoratorSeed(population, st.index(), step);
                try {
                    st.start().place(world, null, generator, random, new BlockBox(origin.getX(), 1, origin.getZ(), origin.getX() + 15, StandInWorld.HEIGHT - 1, origin.getZ() + 15), e.chunk.getPos());
                }
                catch (RuntimeException ex) {
                    e.broken = true;
                    failed("structure", ex);
                    return false;
                }
            }
            if (!FEATURES || step >= indexed.size()) continue;
            PlacedFeatureIndexer.IndexedFeatures stepFeatures = indexed.get(step);
            IntSet ids = new IntArraySet();
            for (RegistryEntry<Biome> b : found) {
                List<RegistryEntryList<PlacedFeature>> lists = b.value().getGenerationSettings().getFeatures();
                if (step < lists.size()) lists.get(step).stream().map(RegistryEntry::value).forEach(f -> ids.add(stepFeatures.indexMapping().applyAsInt(f)));
            }
            int[] order = ids.toIntArray();
            Arrays.sort(order);
            for (int id : order) {
                random.setDecoratorSeed(population, id, step);
                try {
                    stepFeatures.features().get(id).generate(world, generator, random, origin);
                }
                catch (RuntimeException ex) {
                    failed("feature " + id + " of step " + step, ex);
                }
            }
        }
        return true;
    }

    private void failed(String what, RuntimeException ex) {
        if (failures.incrementAndGet() == 1 && Boolean.getBoolean("vg.gen.trace")) ex.printStackTrace();
        lastError = what + ": " + ex;
    }

    // ---------------------------------------------------------------- the stand-in world

    /** The slot a block is in: the 3x3 chunks being decorated are at hand, the others are looked up. Null: not here. */
    private Slot slot(int x, int z) {
        int gx = (x >> 4) - centerX + 1, gz = (z >> 4) - centerZ + 1;
        if (gx >= 0 && gx <= 2 && gz >= 0 && gz <= 2) return grid[gx * 3 + gz];
        return chunks.get(ChunkPos.toLong(x >> 4, z >> 4));
    }

    /**
     * What is under the chunks (VanillaNetherGenerator.LOW): rock and the lava sea, taken for lava. Measured against the
     * whole height on 559 chunks: 0.7% of the blocks one can fly through come out different (mostly what grows on the
     * shore of the lava sea, y 32-39). Rock instead made 1.3% different, and asking the noise block by block 0.65%, for a
     * third of the time saved.
     */
    private static BlockState below() {
        return Blocks.LAVA.getDefaultState();
    }

    private final class World extends StandInWorld {
        World(long seed, DynamicRegistryManager registries, DimensionType nether) {
            super(seed, registries, nether, columns.access(seed));
        }

        @Override
        public BlockState getBlockState(BlockPos p) {
            if (p.getY() < 0 || p.getY() >= ROOF_TOP) return Blocks.AIR.getDefaultState();
            Slot e = slot(p.getX(), p.getZ());
            if (p.getY() < VanillaNetherGenerator.LOW && e != null) return below();
            return e == null ? Blocks.AIR.getDefaultState() : e.chunk.getBlockState(p);
        }

        @Override
        public boolean setBlockState(BlockPos p, BlockState s, int flags, int depth) {
            if (!isValidForSetBlock(p)) return false;
            if (p.getY() < ROOF_TOP) slot(p.getX(), p.getZ()).chunk.setBlockState(p, s, 0); // above the roof: nothing is kept
            return true;
        }

        @Override
        public boolean isValidForSetBlock(BlockPos p) {
            return Math.abs((p.getX() >> 4) - centerX) <= 1 && Math.abs((p.getZ() >> 4) - centerZ) <= 1 && p.getY() >= VanillaNetherGenerator.LOW && p.getY() < HEIGHT;
        }

        // The chunks hold y LOW..127 only; the ores (ChunkSectionCache) find a block's section by the world's numbering.
        // The world's own bottom stays 0: the features' random heights count from it.
        @Override
        public int getSectionIndex(int y) {
            return (y >> 4) - (VanillaNetherGenerator.LOW >> 4);
        }

        @Override
        public int countVerticalSections() {
            return (ROOF_TOP - VanillaNetherGenerator.LOW) >> 4;
        }

        @Override
        void flows(BlockPos p, Fluid fluid) {
            Slot e = fluid == Fluids.LAVA ? slot(p.getX(), p.getZ()) : null;
            if (e != null) e.springs.add(p.asLong());
        }

        @Override
        public int getTopY(Heightmap.Type type, int x, int z) {
            return ROOF_TOP; // the bedrock roof is the top everywhere
        }

        @Override
        public RegistryEntry<Biome> getBiomeForNoiseGen(int x, int y, int z) {
            return columns.get(x, z);
        }

        @Override
        public Chunk getChunk(int x, int z, ChunkStatus status, boolean create) {
            Slot e = slot(x << 4, z << 4);
            return e == null ? null : e.chunk;
        }

        @Override
        public boolean isChunkLoaded(int x, int z) {
            return slot(x << 4, z << 4) != null;
        }
    }
}

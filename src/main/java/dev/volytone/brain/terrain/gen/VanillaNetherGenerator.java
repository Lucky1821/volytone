package dev.volytone.brain.terrain.gen;

import net.minecraft.block.Block;
import net.minecraft.registry.entry.RegistryEntryList;
import net.minecraft.world.gen.carver.Carver;
import net.minecraft.world.gen.carver.CarverConfig;
import net.minecraft.world.gen.carver.CaveCarverConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import dev.volytone.brain.terrain.PredictedChunk;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.RegistryEntryLookup;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.world.biome.Biome;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.random.CheckedRandom;
import net.minecraft.util.math.random.ChunkRandom;
import net.minecraft.util.math.random.RandomSeed;
import net.minecraft.world.HeightLimitView;
import net.minecraft.world.biome.source.MultiNoiseBiomeSource;
import net.minecraft.world.biome.source.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.ProtoChunk;
import net.minecraft.world.chunk.UpgradeData;
import net.minecraft.world.gen.carver.CarverContext;
import net.minecraft.world.gen.carver.CarvingMask;
import net.minecraft.world.gen.carver.ConfiguredCarver;
import net.minecraft.world.gen.carver.ConfiguredCarvers;
import net.minecraft.world.gen.chunk.AquiferSampler;
import net.minecraft.world.gen.chunk.ChunkGeneratorSettings;
import net.minecraft.world.gen.chunk.ChunkNoiseSampler;
import net.minecraft.world.gen.chunk.NoiseChunkGenerator;
import net.minecraft.world.gen.noise.NoiseConfig;

/**
 * The Nether of Minecraft 1.21.11 for a world seed, built from the game's own classes and its built-in worldgen data
 * (not a port, not the 1.12.2 generator).
 *
 * <pre>
 * stage              what                                                    where
 * noise              vanilla density router, nether noise settings, and      {@link HellTerrain},
 *                    what the fossils around add to it                       {@link NetherStructures#beard}
 * surface            vanilla's surface step, between the noise and the       surface()
 *                    carvers (fungi only grow on nylium); if it fails, only
 *                    the bedrock is laid. Not asked deep in the rock, where
 *                    it can only say netherrack: {@link FastNetherSurface}
 * carvers            vanilla nether_cave carver, the 17x17 chunks around     carve() (its block list rebuilt: see withVanillaReplaceables)
 * structures         fortresses, bastion remnants, ruined portals, nether    {@link NetherStructures}, placed by {@link FeatureRegion}
 *                    fossils: the game's own code and templates. Off with
 *                    tuning predict.structures = false (their chunks are
 *                    then UNKNOWN)
 * features           every feature of every biome. Off with tuning           {@link FeatureRegion}
 *                    predict.features = false (faster, less exact)
 * lava falls         the springs' lava, run to where it stops                {@link LavaFlow}
 * </pre>
 *
 * "UNKNOWN" means {@link PredictedChunk#markUncertain()}: the provider doesn't cache the chunk, the pathfinder treats it
 * as unloaded and waits for the real one. A guess is never turned into air. Only a structure that couldn't be built does that.
 *
 * Assumption written down: all five Nether biomes carry the single {@code nether_cave} carver in vanilla, so the carver
 * list is not looked up per biome. A datapack that changes that makes the prediction differ; the validator catches it.
 *
 * Built on the first {@link #generate} call, on the worker thread (building the built-in registries takes a moment).
 * One worker thread, and a second one that makes terrain ahead of it ({@link #prepare}): the noise, the surface and the
 * carvers of a chunk don't depend on any other chunk, and the game too runs them for many chunks at once.
 */
public final class VanillaNetherGenerator {
    /** Build the structures (else the chunks they take stay unknown). Set from tuning predict.structures. */
    public static volatile boolean STRUCTURES = true;
    /** The surface rules without asking them deep in the rock ({@link FastNetherSurface}). Tuning predict.surface.fast. */
    public static volatile boolean FAST_SURFACE = true;
    /** Make every terrain chunk's surface both ways and count the blocks that differ (logged). Tuning predict.surface.check. */
    public static volatile boolean CHECK_SURFACE = false;
    public static final java.util.concurrent.atomic.LongAdder CHECK_CHUNKS = new java.util.concurrent.atomic.LongAdder(), CHECK_DIFF = new java.util.concurrent.atomic.LongAdder();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("Volytone");
    /** Vanilla's surface rules (cleared if they ever fail; then bedrock by hand). */
    private static volatile boolean SURFACE = true;
    static volatile String LOG_SURFACE_ERROR;

    /** Run the biomes' features. Set from tuning predict.features. */
    public static void features(boolean on) {
        FeatureRegion.FEATURES = on;
    }

    /** What the predictor counts as solid: anything with a collision box (netherrack always). Lava is handled apart. */
    static boolean solid(BlockState st) {
        return !st.isAir() && !st.isOf(Blocks.LAVA)
            && (st.isOf(Blocks.NETHERRACK) || !st.getCollisionShape(net.minecraft.world.EmptyBlockView.INSTANCE, BlockPos.ORIGIN).isEmpty());
    }

    /** What went wrong so far, for .vgoto predict: "" when nothing did. */
    public String problems() {
        Stages s = stages;
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        if (s.structures.lastError != null) b.append("structure not built: ").append(s.structures.lastError).append("; ");
        if (s.region.failures.get() > 0) b.append(s.region.failures.get()).append(" structures / features failed, last: ").append(s.region.lastError).append("; ");
        if (LOG_SURFACE_ERROR != null) b.append("surface rules failed (bedrock only): ").append(LOG_SURFACE_ERROR).append("; ");
        return b.length() == 0 ? "" : b.substring(0, b.length() - 2);
    }

    private final long seed;
    private final DynamicRegistryManager clientRegistries;
    private volatile Stages stages;

    /** @param clientRegistries the connected world's registries (the biome registry is what a ProtoChunk needs); read on the game thread, held for the worker. */
    public VanillaNetherGenerator(long seed, DynamicRegistryManager clientRegistries) {
        this.seed = seed;
        this.clientRegistries = clientRegistries;
    }

    public String describe() {
        return "vanilla Nether 1.21.11 (noise, surface, caves, " + (STRUCTURES ? "structures" : "structures left unknown")
            + (FeatureRegion.FEATURES ? ", features" : ", no features") + ")";
    }

    /** Build the stages now (worker thread); throws with the reason when the game's data isn't what was expected. */
    public void warmUp() {
        stages();
    }

    /**
     * The lowest y generated (predict.low): below it there is only rock and the lava sea, never open air (measured on 6000
     * chunks around 6b6t's highways: 0 open blocks under y 32), so it isn't worked out and is predicted lava. A multiple of
     * 16. 0: everything, as the game does. What is lost: the decoration that grows up from below y 32 (fungi on the shore of
     * the lava sea), and what the features read down there.
     */
    public static volatile int LOW = 32;

    /** Time spent in each stage since the start (nanoseconds, all threads): noise, surface, carvers, whole generate(), read-out, lava falls; and chunks. */
    public static final java.util.concurrent.atomic.LongAdder T_NOISE = new java.util.concurrent.atomic.LongAdder(), T_SURFACE = new java.util.concurrent.atomic.LongAdder(),
        T_CARVE = new java.util.concurrent.atomic.LongAdder(), T_GENERATE = new java.util.concurrent.atomic.LongAdder(), T_COPY = new java.util.concurrent.atomic.LongAdder(),
        T_LAVA = new java.util.concurrent.atomic.LongAdder(), N_TERRAIN = new java.util.concurrent.atomic.LongAdder(), N_GENERATE = new java.util.concurrent.atomic.LongAdder();

    /** One line: ms per chunk in each stage (features and structures = what generate() took besides the others, on its own thread). */
    public static String timing() {
        double nt = Math.max(1, N_TERRAIN.sum()), ng = Math.max(1, N_GENERATE.sum());
        double noise = T_NOISE.sum() / 1e6, surf = T_SURFACE.sum() / 1e6, carve = T_CARVE.sum() / 1e6, gen = T_GENERATE.sum() / 1e6, copy = T_COPY.sum() / 1e6, lava = T_LAVA.sum() / 1e6;
        return String.format(java.util.Locale.ROOT, "%d chunks: generate %.2f ms each | per terrain chunk (%d made): noise %.2f, surface %.2f, carvers %.2f | per chunk: read-out %.2f, lava falls %.2f, features+structures+waiting %.2f",
            (long) ng, gen / ng, (long) nt, noise / nt, surf / nt, carve / nt, copy / ng, lava / ng, (gen - copy - lava) / ng - (noise + surf + carve) / ng);
    }

    public synchronized void generate(int chunkX, int chunkZ, PredictedChunk out) {
        long t0 = System.nanoTime();
        Stages s = stages();
        if (closed) throw new IllegalStateException("closed"); // (while the stages were being built)
        ProtoChunk chunk = s.region.finalChunk(chunkX, chunkZ);
        if (chunk == null) {
            out.markUncertain();
            return;
        }
        long t1 = System.nanoTime();
        s.copy(chunk, out);
        long t2 = System.nanoTime();
        s.region.lavaFlow(chunkX, chunkZ, l -> out.setLava(BlockPos.unpackLongX(l) & 15, BlockPos.unpackLongY(l), BlockPos.unpackLongZ(l) & 15));
        long t3 = System.nanoTime();
        T_COPY.add(t2 - t1);
        T_LAVA.add(t3 - t2);
        T_GENERATE.add(t3 - t0);
        N_GENERATE.increment();
    }

    /**
     * The quick prediction for the far part of a route: the noise (with what fossils add), the bedrock and the carvers, read
     * out - no surface rules, no structures' pieces, no features, no lava falls. About 7 times quicker than {@link #generate},
     * and it needs no neighbouring chunk. What it gets wrong: the decoration (basalt columns, glowstone, fungi, fortress walls),
     * and where the surface would have stopped a carver (gravel). Any thread; nothing kept between chunks.
     *
     * @return false, with nothing done, where a structure has a piece: there it would be far off, the full one is needed
     */
    public boolean coarseUnlessBuilt(int chunkX, int chunkZ, PredictedChunk out) {
        if (stages().structures.builtOn(chunkX, chunkZ)) return false;
        coarse(chunkX, chunkZ, out);
        return true;
    }

    public void coarse(int chunkX, int chunkZ, PredictedChunk out) {
        Stages s = stages();
        ProtoChunk c = s.newChunk(chunkX, chunkZ);
        ChunkNoiseSampler sampler = s.terrain.fill(c, s.structures.beard(chunkX, chunkZ));
        s.bedrock(c);
        s.carve(c, sampler);
        s.copy(c, out);
    }

    /**
     * The game's density at one block, before the cells are filled in, the carvers and everything after: above 0 rock,
     * below it open (lava under y 32). For a rough map of far terrain: a few microseconds a point. Any thread. NaN until the
     * stages are built: the game thread asks, and waiting for them (generate() has the lock) froze it for seconds.
     */
    public double density(int x, int y, int z) {
        Stages s = stages;
        if (s == null) return Double.NaN;
        return s.terrain.noiseConfig().getNoiseRouter().finalDensity().sample(new net.minecraft.world.gen.densityfunction.DensityFunction.UnblendedNoisePos(x, y, z));
    }

    /** On a second thread: make the terrain for these chunks (ChunkPos.toLong, the soonest first) ahead of {@link #generate}. */
    public void prepare(long[] next, BooleanSupplier stop) {
        stages().region.prepare(next, stop);
    }

    private volatile boolean closed;

    /** Nobody needs it any more: {@link #generate} gives up at the next chunk of terrain it has to make. Any thread. */
    public void close() {
        closed = true;
        Stages s = stages;
        if (s != null) s.region.closed = true;
    }

    /** Which way the flight goes (chunks are decorated in that order, see {@link FeatureRegion#heading}). */
    public synchronized void heading(double x, double z) {
        stages().region.heading(x, z);
    }

    private Stages stages() {
        Stages s = stages;
        if (s == null) {
            synchronized (this) {
                s = stages;
                if (s == null) stages = s = new Stages(seed, clientRegistries);
            }
        }
        return s;
    }

    // ------------------------------------------------------------------------------------------------------------

    private static final class Stages {
        final long seed;
        final DynamicRegistryManager clientRegistries;
        final HellTerrain terrain;
        final NoiseChunkGenerator carverHost;
        final ConfiguredCarver<?> netherCave;
        final MultiNoiseBiomeSource biomeSource;
        final WorldgenData data;
        final NetherStructures structures;
        final FeatureRegion region;
        private final net.minecraft.world.chunk.PalettesFactory palettes;
        private final ChunkSection blank; // empty, but knows rock, lava and air already: growing for them is a copy each time

        private final net.minecraft.util.math.random.RandomSplitter bedrockFloor, bedrockRoof;

        /**
         * The bedrock of the Nether's surface rules (the only part of them that matters here): y 0 and y 127 always, y 1-4 and
         * y 123-126 with vanilla's vertical gradient and its own random (bedrock_floor / bedrock_roof). Before the carvers, as in
         * the game (they don't carve bedrock). The features need it: basalt columns count the floors from the top and skip
         * the ones on bedrock; without it every column landed one floor off.
         */
        void bedrock(ProtoChunk chunk) {
            BlockState b = Blocks.BEDROCK.getDefaultState();
            BlockPos.Mutable p = new BlockPos.Mutable();
            int x0 = chunk.getPos().getStartX(), z0 = chunk.getPos().getStartZ();
            for (int x = x0; x < x0 + 16; x++) {
                for (int z = z0; z < z0 + 16; z++) {
                    for (int y = 0; y <= 4; y++) { // vertical_gradient(bedrock_floor, true at and below 0, false at and above 5)
                        if (y == 0 || bedrockFloor.split(x, y, z).nextFloat() < net.minecraft.util.math.MathHelper.map(y, 0, 5, 1.0, 0.0)) chunk.setBlockState(p.set(x, y, z), b, 0);
                    }
                    for (int y = 123; y <= 127; y++) { // not(vertical_gradient(bedrock_roof, true at and below 122, false at and above 127))
                        if (y == 127 || !(bedrockRoof.split(x, y, z).nextFloat() < net.minecraft.util.math.MathHelper.map(y, 122, 127, 1.0, 0.0))) chunk.setBlockState(p.set(x, y, z), b, 0);
                    }
                }
            }
        }

        /** The generator's feature order, as the game builds it (ChunkGenerator's own list). */
        static java.util.List<net.minecraft.world.gen.feature.util.PlacedFeatureIndexer.IndexedFeatures> indexedFeatures(NoiseChunkGenerator g) {
            return ((dev.volytone.mixin.ChunkGeneratorAccessor) (Object) g).vg$indexedFeatures().get();
        }
        /** What is generated (the Nether itself is 256 high): from {@link #LOW} up to the roof. */
        /** What the game generates (y 0-127): the heights that random heights count from. */
        static final HeightLimitView WHOLE = HeightLimitView.create(0, PredictedChunk.HEIGHT);

        static HeightLimitView heightLimit() {
            return HeightLimitView.create(LOW, PredictedChunk.HEIGHT - LOW);
        }

        Stages(long seed, DynamicRegistryManager clientRegistries) {
            this.seed = seed;
            this.clientRegistries = clientRegistries;
            // The built-in worldgen data: the connected client does not receive noise settings or
            // density functions from the server, so they come from the game's own built-in registries.
            this.data = new WorldgenData(clientRegistries);
            this.palettes = net.minecraft.world.chunk.PalettesFactory.fromRegistryManager(clientRegistries);
            this.blank = new ChunkSection(palettes);
            for (Block b : new Block[] {Blocks.NETHERRACK, Blocks.LAVA, Blocks.AIR}) blank.setBlockState(0, 0, 0, b.getDefaultState(), false);
            RegistryWrapper.WrapperLookup lookup = data.lookup;
            RegistryEntry<ChunkGeneratorSettings> settingsEntry =
                lookup.getOrThrow(RegistryKeys.CHUNK_GENERATOR_SETTINGS).getOrThrow(ChunkGeneratorSettings.NETHER);
            RegistryEntryLookup<?> noiseParams = lookup.getOrThrow(RegistryKeys.NOISE_PARAMETERS);
            @SuppressWarnings({"unchecked", "rawtypes"})
            NoiseConfig noiseConfig = NoiseConfig.create(settingsEntry.value(), (RegistryEntryLookup) noiseParams, seed);
            this.terrain = new HellTerrain(noiseConfig, settingsEntry.value());
            this.bedrockFloor = noiseConfig.getOrCreateRandomDeriver(net.minecraft.util.Identifier.of("minecraft", "bedrock_floor"));
            this.bedrockRoof = noiseConfig.getOrCreateRandomDeriver(net.minecraft.util.Identifier.of("minecraft", "bedrock_roof"));

            this.biomeSource = MultiNoiseBiomeSource.create(lookup.getOrThrow(RegistryKeys.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.NETHER));
            this.surfaceBiomes = ThreadLocal.withInitial(() -> newBiomes().access(seed));
            this.carverHost = new NoiseChunkGenerator(biomeSource, settingsEntry);
            this.netherCave = withVanillaReplaceables(lookup.getOrThrow(RegistryKeys.CONFIGURED_CARVER).getOrThrow(ConfiguredCarvers.NETHER_CAVE).value());

            this.structures = new NetherStructures(seed, data, carverHost, biomeSource, newBiomes(), noiseConfig, HeightLimitView.create(0, 256));
            net.minecraft.world.dimension.DimensionType netherType = lookup.getOrThrow(RegistryKeys.DIMENSION_TYPE)
                .getOrThrow(net.minecraft.world.dimension.DimensionTypes.THE_NETHER).value();
            this.region = new FeatureRegion(seed, new FeatureRegion.Terrain() {
                @Override
                public ProtoChunk terrain(int cx, int cz) {
                    return terrainChunk(cx, cz);
                }

                @Override
                public List<NetherStructures.Start> structures(int cx, int cz) {
                    List<NetherStructures.Start> l = structures.at(cx, cz);
                    return STRUCTURES || l == null || l.isEmpty() ? l : null;
                }
            }, carverHost, biomeSource, newBiomes(), data.registries, netherType, indexedFeatures(carverHost));
        }

        private NetherBiomes newBiomes() {
            return new NetherBiomes(biomeSource, terrain.multiNoiseSampler());
        }

        /**
         * nether_cave only carves the blocks in its {@code replaceable} list, the tag #nether_carver_replaceables. Tags are
         * not in the game's built-in registries (they come from data packs), so in the config read from them that list is
         * empty and the carver carves nothing at all: every cave was predicted solid (checked against a saved world: all its
         * cave_air predicted solid, up to 7000 cells a chunk). The config is rebuilt with the vanilla tag's blocks.
         */
        @SuppressWarnings({"unchecked", "deprecation"})
        static ConfiguredCarver<?> withVanillaReplaceables(ConfiguredCarver<?> c) {
            if (!(c.config() instanceof CaveCarverConfig cfg)) throw new IllegalStateException("nether_cave config is not a cave carver config: " + c.config());
            List<RegistryEntry<Block>> blocks = new ArrayList<>();
            for (Block b : new Block[]{
                // #base_stone_overworld, #base_stone_nether, #dirt, #nylium, #wart_blocks, soul sand and soil (1.21.11)
                Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.TUFF, Blocks.DEEPSLATE,
                Blocks.NETHERRACK, Blocks.BASALT, Blocks.BLACKSTONE,
                Blocks.DIRT, Blocks.GRASS_BLOCK, Blocks.PODZOL, Blocks.COARSE_DIRT, Blocks.MYCELIUM, Blocks.ROOTED_DIRT, Blocks.MOSS_BLOCK,
                Blocks.PALE_MOSS_BLOCK, Blocks.MUD, Blocks.MUDDY_MANGROVE_ROOTS,
                Blocks.CRIMSON_NYLIUM, Blocks.WARPED_NYLIUM, Blocks.NETHER_WART_BLOCK, Blocks.WARPED_WART_BLOCK,
                Blocks.SOUL_SAND, Blocks.SOUL_SOIL}) blocks.add(b.getRegistryEntry());
            CarverConfig base = new CarverConfig(cfg.probability, cfg.y, cfg.yScale, cfg.lavaLevel, cfg.debugConfig, RegistryEntryList.of(blocks));
            CaveCarverConfig fixed = new CaveCarverConfig(base, cfg.horizontalRadiusMultiplier, cfg.verticalRadiusMultiplier,
                ((dev.volytone.mixin.CaveCarverConfigAccessor) cfg).vg$floorLevel());
            return new ConfiguredCarver<>((Carver<CaveCarverConfig>) c.carver(), fixed);
        }

        ProtoChunk newChunk(int cx, int cz) {
            // 1.21.11: ProtoChunk takes a PalettesFactory built from the world's registries.
            HeightLimitView height = heightLimit();
            ChunkSection[] sections = new ChunkSection[height.countVerticalSections()];
            // (the biomes of a section are never written here: one container for all)
            for (int i = 0; i < sections.length; i++) sections[i] = new ChunkSection(blank.getBlockStateContainer().copy(), blank.getBiomeContainer());
            return new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.NO_UPGRADE_DATA, sections, new net.minecraft.world.tick.SimpleTickScheduler<>(),
                new net.minecraft.world.tick.SimpleTickScheduler<>(), height, palettes, null);
        }

        /** Vanilla's ChunkGenerator.carve for one chunk, with the carver list of every Nether biome (nether_cave). */
        void carve(ProtoChunk chunk, ChunkNoiseSampler sampler) {
            NoiseConfig noiseConfig = terrain.noiseConfig();
            AquiferSampler aquifer = sampler.getAquiferSampler();
            // the whole height, not the chunk's (LOW and up): a carver's random heights count from the bottom of it
            CarverContext ctx = new CarverContext(carverHost, clientRegistries, WHOLE, sampler, noiseConfig,
                terrain.settings().surfaceRule());
            // over the whole height too (the carvers go through y 0-127; what is below the chunk isn't kept)
            CarvingMask mask = chunk.getBottomY() == 0 ? chunk.getOrCreateCarvingMask() : new CarvingMask(PredictedChunk.HEIGHT, 0);
            ChunkRandom random = new ChunkRandom(new CheckedRandom(RandomSeed.getSeed()));
            ChunkPos here = chunk.getPos();
            for (int dx = -8; dx <= 8; dx++) {
                for (int dz = -8; dz <= 8; dz++) {
                    ChunkPos source = new ChunkPos(here.x + dx, here.z + dz);
                    random.setCarverSeed(seed, source.x, source.z);
                    if (netherCave.shouldCarve(random)) {
                        // The biome lookup is only used by carvers that replace grass or mycelium; the Nether has neither, and if it
                        // ever is called the chunk fails loudly (counted as a generator error) instead of coming out subtly wrong.
                        netherCave.carve(ctx, chunk, pos -> {
                            throw new UnsupportedOperationException("nether_cave asked for a biome");
                        }, random, aquifer, source, mask);
                    }
                }
            }
        }

        /** Netherrack / blocks -> solid, lava -> lava, air -> nothing. */
        void copy(ProtoChunk chunk, PredictedChunk out) {
            ChunkSection[] sections = chunk.getSectionArray();
            for (int si = 0; si < sections.length; si++) {
                ChunkSection sec = sections[si];
                if (sec == null || sec.isEmpty()) continue;
                int baseY = chunk.getBottomY() + si * 16;
                for (int ly = 0; ly < 16; ly++) {
                    int y = baseY + ly;
                    if (y >= PredictedChunk.HEIGHT) break;
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState st = sec.getBlockState(x, ly, z);
                            if (st.isAir()) continue;
                            if (st.isOf(Blocks.LAVA)) out.setLava(x, y, z);
                            // what you can fly through (a fortress's nether wart) is air, as the validator counts it
                            else if (solid(st)) out.setSolid(x, y, z);
                        }
                    }
                }
            }
            // not generated: rock and the lava sea, never a block of air (6000 chunks of 6b6t: 0 open blocks below y 32).
            // Lava rather than rock, so that nothing flies low over it.
            out.lavaBelow(chunk.getBottomY());
        }

        // ---- surface rules (nylium, soul sand, basalt, gravel, bedrock...): the forests' fungi only grow on nylium
        private net.minecraft.registry.Registry<Biome> biomeRegistry;
        private final ThreadLocal<net.minecraft.world.biome.source.BiomeAccess> surfaceBiomes;

        private synchronized net.minecraft.registry.Registry<Biome> biomeRegistry() {
            if (biomeRegistry == null) biomeRegistry = data.copy(RegistryKeys.BIOME);
            return biomeRegistry;
        }

        /** Noise, surface rules, carvers: the chunk as the game has it before features and structures. Either thread. */
        ProtoChunk terrainChunk(int cx, int cz) {
            long t0 = System.nanoTime();
            ProtoChunk c = newChunk(cx, cz);
            ChunkNoiseSampler sampler = terrain.fill(c, structures.beard(cx, cz));
            long t1 = System.nanoTime();
            if (!surface(c, sampler, FAST_SURFACE)) bedrock(c);
            long t2 = System.nanoTime();
            if (CHECK_SURFACE) checkSurface(c, cx, cz);
            long t2b = System.nanoTime();
            carve(c, sampler);
            long t3 = System.nanoTime();
            T_NOISE.add(t1 - t0);
            T_SURFACE.add(t2 - t1);
            T_CARVE.add(t3 - t2b);
            N_TERRAIN.increment();
            if (N_TERRAIN.sum() % 1000 == 0) {
                LOG.info("[VG] prediction: {}{}", timing(), CHECK_SURFACE ? String.format(" | surface check: %d chunks, %d blocks differ", CHECK_CHUNKS.sum(), CHECK_DIFF.sum()) : "");
            }
            return c;
        }

        /**
         * Vanilla's surface step (NoiseChunkGenerator.buildSurface): the Nether's surface rules, biomes from the biome source.
         * False when it couldn't run (then only the bedrock is laid, by hand).
         */
        /** {@link #CHECK_SURFACE}: the same chunk again with the game's own surface step, block by block. */
        private void checkSurface(ProtoChunk made, int cx, int cz) {
            ProtoChunk c = newChunk(cx, cz);
            ChunkNoiseSampler sampler = terrain.fill(c, structures.beard(cx, cz));
            if (!surface(c, sampler, false)) bedrock(c);
            long diff = 0;
            BlockPos.Mutable p = new BlockPos.Mutable();
            for (int y = made.getBottomY(); y < made.getBottomY() + made.getHeight(); y++) {
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        p.set(cx * 16 + x, y, cz * 16 + z);
                        if (made.getBlockState(p) != c.getBlockState(p)) diff++;
                    }
                }
            }
            CHECK_CHUNKS.increment();
            CHECK_DIFF.add(diff);
            if (diff > 0) LOG.warn("[VG] surface check: chunk {} {}: {} blocks differ", cx, cz, diff);
        }

        boolean surface(ProtoChunk chunk, ChunkNoiseSampler sampler, boolean fast) {
            if (!SURFACE) return false;
            try {
                net.minecraft.world.Heightmap.populateHeightmaps(chunk, java.util.EnumSet.of(net.minecraft.world.Heightmap.Type.WORLD_SURFACE_WG,
                    net.minecraft.world.Heightmap.Type.OCEAN_FLOOR_WG));
                ChunkGeneratorSettings st = terrain.settings();
                net.minecraft.world.gen.HeightContext height = new net.minecraft.world.gen.HeightContext(carverHost, WHOLE);
                if (fast && FastNetherSurface.isVanillaNether(st.surfaceRule())) {
                    FastNetherSurface.build(terrain.noiseConfig(), surfaceBiomes.get(), biomeRegistry(), height, chunk, sampler, st.surfaceRule(), st.defaultBlock());
                }
                else terrain.noiseConfig().getSurfaceBuilder().buildSurface(terrain.noiseConfig(), surfaceBiomes.get(), biomeRegistry(), st.usesLegacyRandom(),
                    height, chunk, sampler, st.surfaceRule());
                return true;
            }
            catch (RuntimeException e) {
                SURFACE = false; // once failed, don't try again: bedrock by hand
                LOG_SURFACE_ERROR = e.toString();
                return false;
            }
        }
    }
}

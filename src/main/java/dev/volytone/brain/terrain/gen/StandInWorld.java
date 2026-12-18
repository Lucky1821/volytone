package dev.volytone.brain.terrain.gen;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.fluid.Fluid;
import net.minecraft.fluid.FluidState;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.resource.featuretoggle.FeatureFlags;
import net.minecraft.resource.featuretoggle.FeatureSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvent;
import net.minecraft.util.TypeFilter;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.Heightmap;
import net.minecraft.world.LocalDifficulty;
import net.minecraft.world.StructureWorldAccess;
import net.minecraft.world.WorldProperties;
import net.minecraft.world.attribute.EnvironmentAttributeAccess;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.ColorResolver;
import net.minecraft.world.biome.source.BiomeAccess;
import net.minecraft.world.border.WorldBorder;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkManager;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.light.LightingProvider;
import net.minecraft.world.dimension.DimensionType;
import net.minecraft.world.event.GameEvent;
import net.minecraft.world.tick.OrderedTick;
import net.minecraft.world.tick.QueryableTickScheduler;
import net.minecraft.world.tick.TickPriority;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The world the game's structures and features are handed while they decorate predicted chunks: blocks, biomes, heights and
 * ticks come from the subclass ({@link FeatureRegion}); there are no entities, block entities, sounds or light. What has no
 * sensible answer here fails, so that a structure or feature that needs it is noticed instead of coming out subtly wrong.
 */
abstract class StandInWorld implements StructureWorldAccess {
    /** The Nether's height (its terrain only fills the lower half). */
    static final int HEIGHT = 256;

    private final long seed;
    private final DynamicRegistryManager registries;
    private final DimensionType dimension;
    private final Random random;
    private final BiomeAccess biomeAccess;

    StandInWorld(long seed, DynamicRegistryManager registries, DimensionType dimension, BiomeAccess biomes) {
        this.seed = seed;
        this.registries = registries;
        this.dimension = dimension;
        this.random = Random.create(seed);
        this.biomeAccess = biomes;
    }

    /** Lava or water that the game would set flowing here. */
    abstract void flows(BlockPos pos, Fluid fluid);

    private static UnsupportedOperationException no(String what) {
        return new UnsupportedOperationException("the predicted world has no " + what);
    }

    // ---- what it is
    @Override public long getSeed() { return seed; }
    @Override public int getHeight() { return HEIGHT; }
    @Override public int getBottomY() { return 0; }
    @Override public int getSeaLevel() { return 32; }
    @Override public DimensionType getDimension() { return dimension; }
    @Override public DynamicRegistryManager getRegistryManager() { return registries; }
    @Override public FeatureSet getEnabledFeatures() { return FeatureFlags.VANILLA_FEATURES; }
    @Override public EnvironmentAttributeAccess getEnvironmentAttributes() { return EnvironmentAttributeAccess.DEFAULT; }
    @Override public BiomeAccess getBiomeAccess() { return biomeAccess; }
    @Override public Random getRandom() { return random; }
    @Override public boolean isClient() { return false; }
    @Override public int getAmbientDarkness() { return 0; }

    // ---- blocks
    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public boolean testBlockState(BlockPos pos, Predicate<BlockState> test) { return test.test(getBlockState(pos)); }
    @Override public boolean testFluidState(BlockPos pos, Predicate<FluidState> test) { return test.test(getFluidState(pos)); }
    @Override public boolean removeBlock(BlockPos pos, boolean move) { return setBlockState(pos, getFluidState(pos).getBlockState(), 3, 512); }
    @Override public boolean breakBlock(BlockPos pos, boolean drop, Entity breaker, int depth) { return removeBlock(pos, false); }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
    @Override public <T extends BlockEntity> Optional<T> getBlockEntity(BlockPos pos, BlockEntityType<T> type) { return Optional.empty(); }
    @Override public BlockPos getTopPosition(Heightmap.Type type, BlockPos pos) { return new BlockPos(pos.getX(), getTopY(type, pos.getX(), pos.getZ()), pos.getZ()); }
    @Override public BlockView getChunkAsView(int x, int z) { return getChunk(x, z, ChunkStatus.EMPTY, false); }
    @Override public int getLightLevel(net.minecraft.world.LightType type, BlockPos pos) { return 0; } // not computed yet while the game decorates
    @Override public int getBaseLightLevel(BlockPos pos, int darkness) { return 0; }
    @Override public float getBrightness(Direction direction, boolean shaded) { return 1; }
    @Override public int getColor(BlockPos pos, ColorResolver resolver) { return 0; }

    // ---- ticks: only the fluids matter
    @Override public void scheduleFluidTick(BlockPos pos, Fluid fluid, int delay) { flows(pos, fluid); }
    @Override public void scheduleFluidTick(BlockPos pos, Fluid fluid, int delay, TickPriority priority) { flows(pos, fluid); }
    @Override public void scheduleBlockTick(BlockPos pos, Block block, int delay) { }
    @Override public void scheduleBlockTick(BlockPos pos, Block block, int delay, TickPriority priority) { }
    @Override public void updateNeighbors(BlockPos pos, Block block) { }
    @Override public <T> OrderedTick<T> createOrderedTick(BlockPos pos, T type, int delay, TickPriority priority) { throw no("ticks"); }
    @Override public <T> OrderedTick<T> createOrderedTick(BlockPos pos, T type, int delay) { throw no("ticks"); }
    @Override public QueryableTickScheduler<Block> getBlockTickScheduler() { throw no("ticks"); }
    @Override public QueryableTickScheduler<Fluid> getFluidTickScheduler() { throw no("ticks"); }
    @Override public long getTickOrder() { return 0; }

    // ---- nobody is there to see or hear it
    @Override public void playSound(Entity source, BlockPos pos, SoundEvent sound, SoundCategory category, float volume, float pitch) { }
    @Override public void addParticleClient(ParticleEffect particle, double x, double y, double z, double vx, double vy, double vz) { }
    @Override public void syncWorldEvent(Entity source, int event, BlockPos pos, int data) { }
    @Override public void emitGameEvent(RegistryEntry<GameEvent> event, Vec3d pos, GameEvent.Emitter emitter) { }
    @Override public List<Entity> getOtherEntities(Entity except, Box box, Predicate<? super Entity> predicate) { return List.of(); }
    @Override public <T extends Entity> List<T> getEntitiesByType(TypeFilter<Entity, T> filter, Box box, Predicate<? super T> predicate) { return List.of(); }
    @Override public List<? extends PlayerEntity> getPlayers() { return List.of(); }
    @Override public List<VoxelShape> getEntityCollisions(Entity entity, Box box) { return List.of(); }

    // ---- what only a real server world has (a structure's mobs ask for it; the game then leaves them out)
    @Override public ServerWorld toServerWorld() { throw no("server world"); }
    @Override public LocalDifficulty getLocalDifficulty(BlockPos pos) { throw no("difficulty"); }
    @Override public WorldProperties getLevelProperties() { throw no("level properties"); }
    @Override public MinecraftServer getServer() { return null; }
    @Override public ChunkManager getChunkManager() { throw no("chunk manager"); }
    @Override public WorldBorder getWorldBorder() { throw no("world border"); }
    @Override public LightingProvider getLightingProvider() { throw no("light"); }

    /** Where a chunk's biomes come from: {@link #getBiomeForNoiseGen}. */
    @Override public RegistryEntry<Biome> getGeneratorStoredBiome(int x, int y, int z) { return getBiomeForNoiseGen(x, y, z); }
    @Override public abstract RegistryEntry<Biome> getBiomeForNoiseGen(int x, int y, int z);
    @Override public abstract Chunk getChunk(int x, int z, ChunkStatus status, boolean create);
}

package dev.volytone.brain.terrain.gen;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.ChunkPos;
import dev.volytone.mixin.ChunkNoiseSamplerAccessor;
import net.minecraft.world.biome.source.util.MultiNoiseUtil;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.gen.chunk.AquiferSampler;
import net.minecraft.world.gen.chunk.Blender;
import net.minecraft.world.gen.chunk.ChunkGeneratorSettings;
import net.minecraft.world.gen.chunk.ChunkNoiseSampler;
import net.minecraft.world.gen.chunk.GenerationShapeConfig;
import net.minecraft.world.gen.densityfunction.DensityFunctionTypes;
import net.minecraft.world.gen.noise.NoiseConfig;

/**
 * Noise stage of the Nether for Minecraft 1.21.11: the vanilla density functions of the built-in {@code minecraft:nether}
 * noise settings, run through vanilla's own {@link ChunkNoiseSampler} with the same cell loop as
 * {@code NoiseChunkGenerator.populateNoise}. Nothing is re-implemented: seed handling (legacy random source), the
 * density router, the 4x8 cell interpolation and the lava sea (y below sea level 32) all come from the game.
 *
 * Writes netherrack / lava / air into the given chunk. Carvers are a separate stage ({@link VanillaNetherGenerator}).
 * Keeps nothing between chunks, so two threads can make one each at the same time.
 */
final class HellTerrain {
    private final NoiseConfig noiseConfig;
    private final ChunkGeneratorSettings settings;
    private final GenerationShapeConfig shape;
    private final BlockState defaultBlock;
    private final AquiferSampler.FluidLevelSampler fluidLevels;

    HellTerrain(NoiseConfig noiseConfig, ChunkGeneratorSettings settings) {
        this.noiseConfig = noiseConfig;
        this.settings = settings;
        this.shape = settings.generationShapeConfig();
        this.defaultBlock = settings.defaultBlock();
        // Plausibility of what the registry gave us: this must be the Nether's settings, not some other entry.
        if (!defaultBlock.isOf(Blocks.NETHERRACK) || !settings.defaultFluid().isOf(Blocks.LAVA)
            || settings.seaLevel() != 32 || shape.minimumY() != 0 || shape.height() != 128) {
            throw new IllegalStateException("minecraft:nether noise settings don't look like the Nether (block " + defaultBlock
                + ", fluid " + settings.defaultFluid() + ", sea level " + settings.seaLevel() + ", y " + shape.minimumY() + "+" + shape.height() + ")");
        }
        // Vanilla's sampler is "y below min(-54, seaLevel) -> lava at -54, else the sea"; the Nether starts at y 0, so it is always the sea.
        AquiferSampler.FluidLevel sea = new AquiferSampler.FluidLevel(settings.seaLevel(), settings.defaultFluid());
        this.fluidLevels = (x, y, z) -> sea;
    }

    NoiseConfig noiseConfig() {
        return noiseConfig;
    }

    ChunkGeneratorSettings settings() {
        return settings;
    }

    /** The multi-noise sampler of this seed, for the biome source. */
    MultiNoiseUtil.MultiNoiseSampler multiNoiseSampler() {
        return noiseConfig.getMultiNoiseSampler();
    }

    /**
     * Fill {@code chunk} with the noise terrain and return the sampler that made it: the carvers need its aquifer sampler
     * (below sea level a carved cell fills with lava, as in the game). {@code beard}: what the structures around add to the
     * density ({@link NetherStructures#beard}; nether fossils shape the rock they lie on).
     */
    ChunkNoiseSampler fill(Chunk chunk, DensityFunctionTypes.Beardifying beard) {
        ChunkPos pos = chunk.getPos();
        int cellW = shape.horizontalCellBlockCount();
        int cellH = shape.verticalCellBlockCount();
        int cellsXZ = 16 / cellW;
        // only the chunk's own height (VanillaNetherGenerator.LOW and up), as the sampler itself trims it
        GenerationShapeConfig trimmed = shape.trimHeight(chunk);
        int minCellY = Math.floorDiv(trimmed.minimumY(), cellH);
        int cellsY = Math.floorDiv(trimmed.height(), cellH);
        int startX = pos.getStartX(), startZ = pos.getStartZ();

        // 1.21.11: vanilla's own public factory (it computes the cell grid from the shape config)
        ChunkNoiseSampler sampler = ChunkNoiseSampler.create(chunk, noiseConfig, beard,
            settings, fluidLevels, Blender.getNoBlending());

        sampler.sampleStartDensity();
        for (int cx = 0; cx < cellsXZ; cx++) {
            sampler.sampleEndDensity(cx);
            for (int cz = 0; cz < cellsXZ; cz++) {
                for (int cy = cellsY - 1; cy >= 0; cy--) {
                    sampler.onSampledCellCorners(cy, cz);
                    for (int yc = cellH - 1; yc >= 0; yc--) {
                        int y = (minCellY + cy) * cellH + yc;
                        sampler.interpolateY(y, (double) yc / cellH);
                        ChunkSection section = chunk.getSection(chunk.getSectionIndex(y));
                        for (int xc = 0; xc < cellW; xc++) {
                            int x = startX + cx * cellW + xc;
                            sampler.interpolateX(x, (double) xc / cellW);
                            for (int zc = 0; zc < cellW; zc++) {
                                int z = startZ + cz * cellW + zc;
                                sampler.interpolateZ(z, (double) zc / cellW);
                                BlockState state = ((ChunkNoiseSamplerAccessor) sampler).vg$sampleBlockState();
                                if (state == null) state = defaultBlock;
                                if (state.isAir()) continue;
                                section.setBlockState(x & 15, y & 15, z & 15, state, false);
                            }
                        }
                    }
                }
            }
            sampler.swapBuffers();
        }
        sampler.stopInterpolation();
        return sampler;
    }
}

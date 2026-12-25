package dev.volytone.brain.terrain.gen;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import dev.volytone.mixin.ChunkNoiseSamplerAccessor;
import net.minecraft.world.biome.source.util.MultiNoiseUtil;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.gen.chunk.AquiferSampler;
import net.minecraft.world.gen.chunk.Blender;
import net.minecraft.world.gen.chunk.ChunkGeneratorSettings;
import net.minecraft.world.gen.chunk.ChunkNoiseSampler;
import net.minecraft.world.gen.chunk.GenerationShapeConfig;
import net.minecraft.world.gen.densityfunction.DensityFunction;
import net.minecraft.world.gen.densityfunction.DensityFunctionTypes;
import net.minecraft.world.gen.noise.NoiseConfig;

/**
 * Noise stage of the Nether for Minecraft 1.21.11: the vanilla density functions of the built-in {@code minecraft:nether}
 * noise settings, run through vanilla's own {@link ChunkNoiseSampler} with the same cell loop as
 * {@code NoiseChunkGenerator.populateNoise}. Nothing is re-implemented: seed handling (legacy random source), the
 * density router, the 4x8 cell interpolation and the lava sea (y below sea level 32) all come from the game.
 * <p>
 * Where no structure shapes the rock (nearly everywhere) and only y 32 and up is made, the cell loop is a shorter one with
 * the same result ({@link #fillCells}).
 *
 * Writes netherrack / lava / air into the given chunk. Carvers are a separate stage ({@link VanillaNetherGenerator}).
 * Two threads can make a chunk each at the same time.
 */
final class HellTerrain {
    private final NoiseConfig noiseConfig;
    private final ChunkGeneratorSettings settings;
    private final GenerationShapeConfig shape;
    private final BlockState defaultBlock;
    private final AquiferSampler.FluidLevelSampler fluidLevels;
    private final DensityFunction noise; // see noise(); null: only the game's own loop

    /** The noise at the corners of the cells in one column of them, from the lowest made up to y 128. x and z in cells. */
    private record Column(int x, int z, double[] at) {
    }

    // (a chunk shares its outer columns with its neighbours. Both threads: a column is never changed, at worst made twice)
    private final Column[] columns = new Column[1 << 13];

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
        this.noise = shape.horizontalCellBlockCount() == 4 && shape.verticalCellBlockCount() == 8 ? noise(noiseConfig.getNoiseRouter().finalDensity()) : null;
    }

    /**
     * The Nether's final density is squeeze(0.64 * interpolated(noise)): rock where the noise, interpolated between the corners
     * of its cell, is above 0. That noise; null when the density isn't made like that.
     */
    private static DensityFunction noise(DensityFunction density) {
        return density instanceof DensityFunctionTypes.UnaryOperation squeeze && squeeze.type() == DensityFunctionTypes.UnaryOperation.Type.SQUEEZE
            && squeeze.input() instanceof DensityFunctionTypes.LinearOperation times && times.specificType() == DensityFunctionTypes.LinearOperation.SpecificType.MUL && times.argument() > 0
            && times.input() instanceof DensityFunctionTypes.Wrapping cells && cells.type() == DensityFunctionTypes.Wrapping.Type.INTERPOLATED ? cells.wrapped() : null;
    }

    private double[] column(int x, int z, int bottom, int cells) {
        int i = (x * 0x9E3779B1 ^ Integer.rotateLeft(z * 0x85EBCA77, 13)) >>> 19;
        Column c = columns[i];
        if (c != null && c.x == x && c.z == z && c.at.length == cells + 1) return c.at;
        double[] at = new double[cells + 1];
        for (int k = 0; k <= cells; k++) at[k] = noise.sample(new DensityFunction.UnblendedNoisePos(x * 4, bottom + k * 8, z * 4));
        columns[i] = new Column(x, z, at);
        return at;
    }

    /** The cell loop without structures and above the lava sea: a cell whose corners agree is all rock or all air. */
    private void fillCells(Chunk chunk) {
        int bottom = chunk.getBottomY(), cells = chunk.getHeight() / 8, x0 = chunk.getPos().x * 4, z0 = chunk.getPos().z * 4;
        ChunkSection[] sections = chunk.getSectionArray();
        for (int cx = 0; cx < 4; cx++) {
            for (int cz = 0; cz < 4; cz++) {
                double[] c00 = column(x0 + cx, z0 + cz, bottom, cells), c10 = column(x0 + cx + 1, z0 + cz, bottom, cells);
                double[] c01 = column(x0 + cx, z0 + cz + 1, bottom, cells), c11 = column(x0 + cx + 1, z0 + cz + 1, bottom, cells);
                for (int k = 0; k < cells; k++) {
                    double a = c00[k], b = c10[k], c = c00[k + 1], d = c10[k + 1], e = c01[k], f = c11[k], g = c01[k + 1], h = c11[k + 1];
                    boolean rock = a > 0 && b > 0 && c > 0 && d > 0 && e > 0 && f > 0 && g > 0 && h > 0;
                    if (!rock && a <= 0 && b <= 0 && c <= 0 && d <= 0 && e <= 0 && f <= 0 && g <= 0 && h <= 0) continue;
                    ChunkSection section = sections[k >> 1];
                    for (int y = 0; y < 8; y++) {
                        for (int x = 0; x < 4; x++) {
                            for (int z = 0; z < 4; z++) {
                                // (the game's own formula, so that not even a rounding is different)
                                if (rock || MathHelper.lerp3(x / 4.0, y / 8.0, z / 4.0, a, b, c, d, e, f, g, h) > 0) {
                                    section.setBlockState(cx * 4 + x, (k & 1) * 8 + y, cz * 4 + z, defaultBlock, false);
                                }
                            }
                        }
                    }
                }
            }
        }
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

        if (noise != null && beard == DensityFunctionTypes.Beardifier.INSTANCE && chunk.getBottomY() >= settings.seaLevel()
            && Math.floorMod(chunk.getBottomY(), 16) == 0 && chunk.getTopYInclusive() < shape.height()) {
            fillCells(chunk);
            return sampler;
        }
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

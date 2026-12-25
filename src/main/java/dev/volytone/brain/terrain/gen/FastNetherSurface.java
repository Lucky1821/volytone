package dev.volytone.brain.terrain.gen;

import net.minecraft.block.BlockState;
import net.minecraft.registry.Registry;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.source.BiomeAccess;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.gen.HeightContext;
import net.minecraft.world.gen.chunk.ChunkNoiseSampler;
import net.minecraft.world.gen.noise.NoiseConfig;
import net.minecraft.world.gen.surfacebuilder.MaterialRules;
import net.minecraft.world.gen.surfacebuilder.VanillaSurfaceRules;

/**
 * The Nether's surface rules, with the same result for less work. The game asks them for every block of netherrack of a
 * chunk (some 14 000), and that was two thirds of the prediction's time. But in the vanilla Nether rules
 * ({@link VanillaSurfaceRules#createNetherSurfaceRule}) everything but the bedrock (y 4 and below, 123 and up) and the
 * last rule (netherrack) only counts within the surface depth of a floor or a ceiling: "stone depth" at most
 * 1 + run depth (no secondary depth in them). Deeper blocks come out netherrack whatever, and they are netherrack already:
 * the rules aren't asked there, nor is what they would ask about worked out. Nor is netherrack written again on netherrack.
 * <p>
 * Only for the vanilla rules: ask {@link #isVanillaNether} first.
 */
final class FastNetherSurface {
    private FastNetherSurface() {
    }

    /**
     * {@code SurfaceBuilder.buildSurface} for the Nether (no badlands pillars, no icebergs): down each column, counting the
     * blocks to the next floor above and the next ceiling below. defaultState is the Nether's netherrack.
     */
    static void build(NoiseConfig noise, BiomeAccess biomes, Registry<Biome> registry, HeightContext height, Chunk chunk, ChunkNoiseSampler sampler,
                      MaterialRules.MaterialRule rules, BlockState defaultState) {
        MaterialRules.MaterialRuleContext ctx = new MaterialRules.MaterialRuleContext(noise.getSurfaceBuilder(), noise, chunk, sampler, biomes::getBiome, registry, height);
        MaterialRules.BlockStateRule rule = rules.apply(ctx);
        ChunkSection[] sections = chunk.getSectionArray();
        int bottom = chunk.getBottomY(), x0 = chunk.getPos().getStartX(), z0 = chunk.getPos().getStartZ();
        BlockState[] column = new BlockState[sections.length * 16];
        int[] below = new int[column.length]; // blocks down to the ceiling below, this one included
        BlockPos.Mutable p = new BlockPos.Mutable();
        for (int cx = 0; cx < 16; cx++) {
            for (int cz = 0; cz < 16; cz++) {
                int x = x0 + cx, z = z0 + cz, top = Math.min(chunk.sampleHeightmap(Heightmap.Type.WORLD_SURFACE_WG, cx, cz) - bottom, column.length - 1);
                for (int i = 0, run = 0; i <= top; i++) {
                    BlockState s = column[i] = sections[i >> 4].getBlockState(cx, i & 15, cz);
                    below[i] = run = s == defaultState || !s.isAir() && s.getFluidState().isEmpty() ? run + 1 : 0;
                }
                ctx.initHorizontalContext(x, z);
                int near = Math.max(1, 1 + ctx.runDepth), above = 0, fluid = Integer.MIN_VALUE;
                for (int i = top; i >= 0; i--) {
                    BlockState s = column[i];
                    int y = bottom + i;
                    if (s.isAir()) {
                        above = 0;
                        fluid = Integer.MIN_VALUE;
                        continue;
                    }
                    if (s != defaultState && !s.getFluidState().isEmpty()) {
                        if (fluid == Integer.MIN_VALUE) fluid = y + 1;
                        continue;
                    }
                    above++;
                    if (s != defaultState || y >= 5 && y <= 121 && above > near && below[i] > near) continue;
                    ctx.initVerticalContext(above, below[i], fluid, x, y, z);
                    BlockState made = rule.tryApply(x, y, z);
                    if (made != null && made != defaultState) chunk.setBlockState(p.set(x, y, z), made, 0);
                }
            }
        }
    }

    private static volatile Boolean vanilla;
    private static volatile MaterialRules.MaterialRule checked;

    static boolean isVanillaNether(MaterialRules.MaterialRule rules) {
        if (checked != rules) {
            vanilla = rules.equals(VanillaSurfaceRules.createNetherSurfaceRule());
            checked = rules;
        }
        return vanilla;
    }
}

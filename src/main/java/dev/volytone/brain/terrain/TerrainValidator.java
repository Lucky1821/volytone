package dev.volytone.brain.terrain;

import net.minecraft.block.BlockState;
import net.minecraft.fluid.FluidState;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EmptyBlockView;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

/** Compares a predicted chunk with the real one once it has loaded. */
final class TerrainValidator {
    private TerrainValidator() {
    }

    /**
     * How different the two are, 0 (same) to 1 (nothing in common), counting only the cells where either has a block or
     * lava: air is most of a chunk and would hide every mistake. Player builds, structures and features that the seed
     * alone doesn't give make a correct prediction differ a little; a wrong seed or version makes it differ a lot.
     */
    static double divergence(World world, PredictedChunk p) {
        WorldChunk chunk = world.getChunk(p.chunkX, p.chunkZ);
        ChunkSection[] sections = chunk.getSectionArray();
        int bottom = world.getBottomY();
        int union = 0, mismatch = 0, realBlocks = 0;
        // The bedrock floor (y 0-4, under the lava sea) and roof (y 123-127) are left out: they are full in every chunk and would
        // make a wrong prediction look better than it is.
        // (and below what the generator works out, predicted lava: only what can be flown through counts)
        for (int y = Math.max(5, dev.volytone.brain.terrain.gen.VanillaNetherGenerator.LOW); y < 123; y++) {
            int si = (y - bottom) >> 4;
            if (si < 0 || si >= sections.length) continue;
            ChunkSection sec = sections[si];
            boolean empty = sec == null || sec.isEmpty();
            int ly = (y - bottom) & 15;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int real = empty ? 0 : classify(sec.getBlockState(x, ly, z));
                    if (real != 0) realBlocks++;
                    int pred = p.isLava(x, y, z) ? 2 : p.isSolid(x, y, z) ? 1 : 0;
                    if (real != 0 || pred != 0) {
                        union++;
                        if (real != pred) mismatch++;
                    }
                }
            }
        }
        if (realBlocks == 0) return Double.NaN; // nothing real between y 5 and 122: a placeholder, not something to judge
        return union == 0 ? 0 : mismatch / (double) union;
    }

    /** 0 air (or anything you can fly through), 1 solid (or any liquid but lava), 2 lava. */
    private static int classify(BlockState st) {
        if (st.isAir()) return 0;
        FluidState fs = st.getFluidState();
        if (!fs.isEmpty()) return fs.isIn(FluidTags.LAVA) ? 2 : 1;
        return st.getCollisionShape(EmptyBlockView.INSTANCE, BlockPos.ORIGIN).isEmpty() ? 0 : 1;
    }
}

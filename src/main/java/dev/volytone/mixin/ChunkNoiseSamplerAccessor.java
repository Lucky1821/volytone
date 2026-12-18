package dev.volytone.mixin;

import net.minecraft.block.BlockState;
import net.minecraft.world.gen.chunk.ChunkNoiseSampler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * {@code ChunkNoiseSampler.sampleBlockState()} is protected (vanilla only calls it from its own package), and the
 * terrain predictor needs it to read the block the density router produced. An accessor keeps the predictor out of
 * Minecraft's packages and out of reflection.
 */
@Mixin(ChunkNoiseSampler.class)
public interface ChunkNoiseSamplerAccessor {
    @Invoker("sampleBlockState")
    BlockState vg$sampleBlockState();
}

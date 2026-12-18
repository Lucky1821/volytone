package dev.volytone.mixin;

import net.minecraft.util.math.floatprovider.FloatProvider;
import net.minecraft.world.gen.carver.CaveCarverConfig;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** {@code CaveCarverConfig.floorLevel} is package-private; the predictor rebuilds nether_cave's config (see VanillaNetherGenerator). */
@Mixin(CaveCarverConfig.class)
public interface CaveCarverConfigAccessor {
    @Accessor("floorLevel")
    FloatProvider vg$floorLevel();
}

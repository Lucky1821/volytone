package dev.volytone.mixin;

import dev.volytone.modules.Volytone;
import net.minecraft.client.option.KeyBinding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The same as {@link VolytraFlyMixin}, for VolytraFly 0.1.3 and later: isKeyPhysicallyPressed moved from VolytraFly to
 * FlightAvoidance there. Pseudo: that class doesn't exist before 0.1.3.
 */
@Pseudo
@Mixin(targets = "com.volytrafly.modules.movement.volytrafly.FlightAvoidance", remap = false)
public abstract class FlightAvoidanceMixin {
    @Inject(method = "isKeyPhysicallyPressed", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void volytone$heldByGoto(KeyBinding key, CallbackInfoReturnable<Boolean> cir) {
        if (Volytone.isHoldingKey(key)) cir.setReturnValue(true);
    }
}

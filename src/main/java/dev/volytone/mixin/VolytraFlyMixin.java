package dev.volytone.mixin;

import com.volytrafly.modules.movement.volytrafly.VolytraFly;
import dev.volytone.modules.Volytone;
import net.minecraft.client.option.KeyBinding;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * VolytraFly releases every movement key each flying tick unless the key is physically held (its own autopilot
 * off = "the player is steering"). While Volytone is driving, report our forward key as held so VolytraFly
 * keeps it pressed and runs its normal speed ramp; Volytone then aims that speed along the path.
 * Up to VolytraFly 0.1.2 (require = 0: the method is elsewhere since 0.1.3, see {@link FlightAvoidanceMixin}).
 */
@Mixin(value = VolytraFly.class, remap = false)
public abstract class VolytraFlyMixin {
    @Inject(method = "isKeyPhysicallyPressed", at = @At("HEAD"), cancellable = true, require = 0)
    private void volytone$heldByGoto(KeyBinding key, CallbackInfoReturnable<Boolean> cir) {
        if (Volytone.isHoldingKey(key)) cir.setReturnValue(true);
    }
}

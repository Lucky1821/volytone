package dev.volytone.mixin;

import dev.volytone.xaero.MapActions;
import net.minecraft.registry.RegistryKey;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xaero.map.gui.IRightClickableElement;
import xaero.map.gui.dropdown.rightclick.RightClickOption;

import java.util.ArrayList;

/**
 * Xaero's World Map: adds "Volytone here" to the right-click menu of the map. Pseudo, so
 * nothing happens (and nothing breaks) when the World Map isn't installed; require = 0 so a World Map update that
 * renames the method only drops the entry instead of stopping the game.
 */
@Pseudo
@Mixin(targets = "xaero.map.gui.GuiMap", remap = false)
public abstract class GuiMapMixin {
    @Shadow
    private int rightClickX;
    @Shadow
    private int rightClickZ;
    @Shadow
    private double rightClickCoordinateScale;
    @Shadow
    private RegistryKey<World> rightClickDim;

    @Inject(method = "getRightClickOptions", at = @At("RETURN"), remap = false, require = 0)
    private void volytone$addOptions(CallbackInfoReturnable<ArrayList<RightClickOption>> cir) {
        MapActions.addOptions(cir.getReturnValue(), (IRightClickableElement) (Object) this,
            rightClickX, rightClickZ, rightClickCoordinateScale, rightClickDim);
    }
}

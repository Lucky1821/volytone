package dev.volytone.xaero;

import dev.volytone.modules.Volytone;
import net.minecraft.client.MinecraftClient;
import net.minecraft.registry.RegistryKey;
import net.minecraft.world.World;
import xaero.map.gui.IRightClickableElement;
import xaero.map.gui.dropdown.rightclick.RightClickOption;

import java.util.ArrayList;

/**
 * What the entry added to the Xaero World Map right-click menu does. The mixin ({@code GuiMapMixin}) only hands
 * over the clicked spot; this class is only loaded when the World Map is installed.
 */
public final class MapActions {
    private MapActions() {
    }

    /** Add "Volytone here" to the menu the World Map is about to show. */
    public static void addOptions(ArrayList<RightClickOption> options, IRightClickableElement owner,
                                  int x, int z, double scale, RegistryKey<World> dim) {
        options.add(new RightClickOption("Volytone here", options.size(), owner) {
            @Override
            public void onAction(net.minecraft.client.gui.screen.Screen screen) {
                gotoHere(x, z, scale, dim);
            }
        });
    }

    private static void gotoHere(int x, int z, double scale, RegistryKey<World> dim) {
        MinecraftClient mc = MinecraftClient.getInstance();
        Volytone g = Volytone.get();
        if (mc.world == null || g == null) return;
        // The map can show another dimension than the one you are in: Overworld <-> Nether is scaled, the End can't be.
        if ((dim == World.END) != (mc.world.getRegistryKey() == World.END)) {
            g.error("The map shows another dimension than the one you are in (the End can't be converted).");
            return;
        }
        double f = scale / mc.world.getDimension().coordinateScale();
        int px = (int) Math.floor(x * f), pz = (int) Math.floor(z * f);
        g.info("Going to %d %d.", px, pz);
        g.go(px, null, pz);
    }
}

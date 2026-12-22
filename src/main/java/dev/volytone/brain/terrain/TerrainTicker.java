package dev.volytone.brain.terrain;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.orbit.EventHandler;

/** Gives the terrain predictor its tick, whether or not Volytone is flying. */
public final class TerrainTicker {
    @EventHandler
    private void onTick(TickEvent.Post event) {
        dev.volytone.modules.Volytone m = dev.volytone.modules.Volytone.INSTANCE;
        dev.volytone.brain.FpsLog.tick(m != null && m.debugLog.get(), m != null && m.isActive());
        TerrainProvider.globalTick();
        dev.volytone.brain.pathing.NativePathfinderBackend.globalTick(); // after the provider: it mirrors the provider's chunks
    }
}

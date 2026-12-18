package dev.volytone.brain.terrain;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.orbit.EventHandler;

/** Gives the terrain predictor its tick, whether or not Volytone is flying. */
public final class TerrainTicker {
    @EventHandler
    private void onTick(TickEvent.Post event) {
        TerrainProvider.globalTick();
        dev.volytone.brain.pathing.NativePathfinderBackend.globalTick(); // after the provider: it mirrors the provider's chunks
    }
}

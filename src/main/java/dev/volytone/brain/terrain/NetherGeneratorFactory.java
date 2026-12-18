package dev.volytone.brain.terrain;

import net.minecraft.client.MinecraftClient;

/** Where the generator is chosen: Minecraft 1.21.11's own Nether generation (see gen/VanillaNetherGenerator). */
final class NetherGeneratorFactory {
    private NetherGeneratorFactory() {
    }

    /**
     * The generator for this seed, or null when none can be made. Game thread only: it takes the connected world's registries
     * (the biome registry a ProtoChunk needs). The heavy part, the built-in worldgen data, is built later on the worker thread
     * when the first chunk is generated, so turning prediction on doesn't freeze the game.
     */
    static NetherTerrainGenerator create(long seed) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.world == null) return null;
        return new dev.volytone.brain.terrain.gen.JavaNetherGenerator(seed, mc.world.getRegistryManager());
    }

    static String unavailableReason() {
        return "no world is loaded, so the Nether generator could not be created";
    }
}

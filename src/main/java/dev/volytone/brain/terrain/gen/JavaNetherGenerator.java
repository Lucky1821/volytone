package dev.volytone.brain.terrain.gen;

import dev.volytone.brain.terrain.NetherTerrainGenerator;
import dev.volytone.brain.terrain.PredictedChunk;
import net.minecraft.registry.DynamicRegistryManager;

import java.util.function.BooleanSupplier;

/**
 * The generator the terrain provider is plugged into: Minecraft 1.21.11's own Nether generation (see
 * {@link VanillaNetherGenerator}) behind the {@link NetherTerrainGenerator} interface. Replaces the 1.12.2 port.
 * Chunks it can't predict faithfully come back marked uncertain and are never cached.
 */
public final class JavaNetherGenerator implements NetherTerrainGenerator {
    private final VanillaNetherGenerator vanilla;

    public JavaNetherGenerator(long seed, DynamicRegistryManager registries) {
        this.vanilla = new VanillaNetherGenerator(seed, registries);
    }

    @Override
    public void generate(int chunkX, int chunkZ, PredictedChunk out) {
        vanilla.generate(chunkX, chunkZ, out);
    }

    @Override
    public boolean coarse(int chunkX, int chunkZ, PredictedChunk out) {
        return vanilla.coarseUnlessBuilt(chunkX, chunkZ, out);
    }

    @Override
    public double density(int x, int y, int z) {
        return vanilla.density(x, y, z);
    }

    @Override
    public void heading(double x, double z) {
        vanilla.heading(x, z);
    }

    @Override
    public void prepare(long[] next, BooleanSupplier stop) {
        vanilla.prepare(next, stop);
    }

    @Override
    public void close() {
        vanilla.close();
    }

    @Override
    public String problems() {
        return vanilla.problems();
    }

    @Override
    public String name() {
        return vanilla.describe();
    }
}

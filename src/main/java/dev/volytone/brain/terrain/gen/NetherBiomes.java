package dev.volytone.brain.terrain.gen;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.source.BiomeAccess;
import net.minecraft.world.biome.source.MultiNoiseBiomeSource;
import net.minecraft.world.biome.source.util.MultiNoiseUtil;

/**
 * The biomes of the seed, remembered per column of 4x4 blocks: the Nether's biome noises have no vertical part, so a column
 * is the same from bottom to top. The game reads them from the chunk; asking the biome source for every block of the surface
 * step instead took half of the generator's time. Not for two threads: each one has its own.
 */
final class NetherBiomes {
    private static final int MAX = 1 << 17; // 8000 chunks

    private final MultiNoiseBiomeSource source;
    private final MultiNoiseUtil.MultiNoiseSampler sampler;
    private final Long2ObjectOpenHashMap<RegistryEntry<Biome>> columns = new Long2ObjectOpenHashMap<>();

    NetherBiomes(MultiNoiseBiomeSource source, MultiNoiseUtil.MultiNoiseSampler sampler) {
        this.source = source;
        this.sampler = sampler;
    }

    /** The biome of a column, in biome coordinates (blocks / 4). */
    RegistryEntry<Biome> get(int x, int z) {
        long k = ChunkPos.toLong(x, z);
        RegistryEntry<Biome> b = columns.get(k);
        if (b == null) {
            if (columns.size() >= MAX) columns.clear();
            columns.put(k, b = source.getBiome(x, 0, z, sampler));
        }
        return b;
    }

    /**
     * The game's view of the biomes per block, its borders blurred with the seed. Away from a border the four columns around a
     * block agree and the blur can't change anything: answered without working it out.
     */
    BiomeAccess access(long seed) {
        return new BiomeAccess((x, y, z) -> get(x, z), BiomeAccess.hashSeed(seed)) {
            @Override
            public RegistryEntry<Biome> getBiome(BlockPos pos) {
                int x = pos.getX() - 2 >> 2, z = pos.getZ() - 2 >> 2;
                RegistryEntry<Biome> b = get(x, z);
                return b == get(x + 1, z) && b == get(x, z + 1) && b == get(x + 1, z + 1) ? b : super.getBiome(pos);
            }
        };
    }
}

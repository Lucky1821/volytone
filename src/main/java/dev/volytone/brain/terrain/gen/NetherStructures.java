package dev.volytone.brain.terrain.gen;

import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.structure.StructurePiece;
import net.minecraft.structure.StructureSet;
import net.minecraft.structure.StructureSetKeys;
import net.minecraft.structure.StructureStart;
import net.minecraft.util.math.BlockBox;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.random.CheckedRandom;
import net.minecraft.util.math.random.ChunkRandom;
import net.minecraft.world.HeightLimitView;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeKeys;
import net.minecraft.world.biome.source.MultiNoiseBiomeSource;
import net.minecraft.world.gen.StructureAccessor;
import net.minecraft.world.gen.StructureWeightSampler;
import net.minecraft.world.gen.chunk.ChunkGenerator;
import net.minecraft.world.gen.chunk.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.gen.densityfunction.DensityFunctionTypes;
import net.minecraft.world.gen.noise.NoiseConfig;
import net.minecraft.world.gen.structure.Structure;
import net.minecraft.world.gen.structure.StructureKeys;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Every structure of the Nether for one seed, built with the game's own code: fortresses and bastion remnants
 * ({@code nether_complexes}), ruined portals and nether fossils.
 * <ul>
 * <li>Where one starts and which one it is follows {@code ChunkGenerator.setStructureStarts}: one start chunk per placement
 * region, a weighted pick seeded with {@code setCarverSeed}, and when the pick doesn't fit its biome the next one is tried
 * (a bastion in basalt deltas turns into a fortress; of the seven ruined portals only the Nether's ever fits).</li>
 * <li>Nether fossils have {@code terrain_adaptation: beard_thin}: they shape the rock around them, at the noise stage, up to
 * 12 blocks away. {@link #beard} gives the noise stage what the game gives it.</li>
 * <li>The templates come from the game's jar ({@link WorldgenData}).</li>
 * </ul>
 * One thread at a time: {@link #at} and {@link #beard} see to that.
 */
final class NetherStructures {
    /**
     * A structure: {@code step} and {@code index} (its place among the structures of that step, in the game's order) seed the
     * random it is placed with. {@code start} is null when it couldn't be built: the chunks within its reach are unknown.
     */
    record Start(ChunkPos pos, StructureStart start, BlockBox[] boxes, int step, int index) {
        static final Start NONE = new Start(null, null, null, 0, 0);

        boolean touches(int cx, int cz) {
            int x0 = cx * 16, z0 = cz * 16;
            for (BlockBox b : boxes) if (b.intersectsXZ(x0, z0, x0 + 15, z0 + 15)) return true;
            return false;
        }
    }

    /** One structure set. {@code reach}: how many chunks from its start a structure can matter. */
    private final class Placement {
        final StructureSet set;
        final RandomSpreadStructurePlacement where;
        final int reach;
        final Map<Long, Start> starts = new HashMap<>();

        Placement(StructureSet set, int reach) {
            this.set = set;
            if (!(set.placement() instanceof RandomSpreadStructurePlacement rs)) throw new IllegalStateException("not a random_spread structure set: " + set);
            this.where = rs;
            this.reach = reach;
        }

        void near(int cx, int cz, List<Start> out) {
            int sp = where.getSpacing();
            for (int rx = Math.floorDiv(cx - reach, sp); rx <= Math.floorDiv(cx + reach, sp); rx++) {
                for (int rz = Math.floorDiv(cz - reach, sp); rz <= Math.floorDiv(cz + reach, sp); rz++) {
                    ChunkPos p = where.getStartChunk(seed, rx * sp, rz * sp);
                    if (Math.abs(p.x - cx) > reach || Math.abs(p.z - cz) > reach) continue;
                    Start s = starts.get(p.toLong());
                    if (s == null) {
                        if (starts.size() > 8192) starts.clear();
                        starts.put(p.toLong(), s = pick(set, p));
                    }
                    if (s != Start.NONE) out.add(s);
                }
            }
        }
    }

    private static final Set<RegistryKey<Biome>> ALL = Set.of(BiomeKeys.NETHER_WASTES, BiomeKeys.SOUL_SAND_VALLEY, BiomeKeys.CRIMSON_FOREST,
        BiomeKeys.WARPED_FOREST, BiomeKeys.BASALT_DELTAS);
    /** The tags {@code #has_structure/...} (tags aren't in the built-in registries). */
    private static final Map<RegistryKey<Structure>, Set<RegistryKey<Biome>>> BIOMES = Map.of(
        StructureKeys.FORTRESS, ALL,
        StructureKeys.RUINED_PORTAL_NETHER, ALL,
        StructureKeys.BASTION_REMNANT, Set.of(BiomeKeys.NETHER_WASTES, BiomeKeys.SOUL_SAND_VALLEY, BiomeKeys.CRIMSON_FOREST, BiomeKeys.WARPED_FOREST),
        StructureKeys.NETHER_FOSSIL, Set.of(BiomeKeys.SOUL_SAND_VALLEY));

    private final long seed;
    private final WorldgenData data;
    private final ChunkGenerator generator;
    private final MultiNoiseBiomeSource biomeSource;
    private final NetherBiomes biomes;
    private final NoiseConfig noiseConfig;
    private final HeightLimitView height;
    private final Placement complexes, portals, fossils;
    private final Map<Structure, int[]> order = new HashMap<>(); // structure -> {step, index in it}
    volatile String lastError;

    NetherStructures(long seed, WorldgenData data, ChunkGenerator generator, MultiNoiseBiomeSource biomeSource, NetherBiomes biomes, NoiseConfig noiseConfig, HeightLimitView height) {
        this.seed = seed;
        this.data = data;
        this.generator = generator;
        this.biomeSource = biomeSource;
        this.biomes = biomes;
        this.noiseConfig = noiseConfig;
        this.height = height;
        var sets = data.lookup.getOrThrow(RegistryKeys.STRUCTURE_SET);
        this.complexes = new Placement(sets.getOrThrow(StructureSetKeys.NETHER_COMPLEXES).value(), 8);
        this.portals = new Placement(sets.getOrThrow(StructureSetKeys.RUINED_PORTALS).value(), 3);
        this.fossils = new Placement(sets.getOrThrow(StructureSetKeys.NETHER_FOSSILS).value(), 3);
        // the server loads its structures sorted by id; a structure's place among those of its step goes into its seed
        Map<Integer, Integer> next = new HashMap<>();
        data.lookup.getOrThrow(RegistryKeys.STRUCTURE).streamEntries().sorted(Comparator.comparing(e -> e.registryKey().getValue())).forEach(e -> {
            int step = e.value().getFeatureGenerationStep().ordinal();
            order.put(e.value(), new int[]{step, next.merge(step, 1, Integer::sum) - 1});
        });
    }

    /** The structures with a piece in this chunk, in the order the game places them; null when one near it couldn't be built. */
    synchronized List<Start> at(int cx, int cz) {
        List<Start> l = new ArrayList<>();
        complexes.near(cx, cz, l);
        portals.near(cx, cz, l);
        fossils.near(cx, cz, l);
        for (Start s : l) if (s.start == null) return null;
        l.removeIf(s -> !s.touches(cx, cz));
        l.sort(Comparator.comparingInt(Start::step).thenComparingInt(Start::index));
        return l;
    }

    /**
     * Does a fortress, a bastion or a ruined portal have a piece in this chunk (or one near it couldn't be built)? Those are
     * what the quick prediction leaves out; the fossils it has, through the noise.
     */
    synchronized boolean builtOn(int cx, int cz) {
        List<Start> l = new ArrayList<>();
        complexes.near(cx, cz, l);
        portals.near(cx, cz, l);
        for (Start s : l) if (s.start == null || s.touches(cx, cz)) return true;
        return false;
    }

    /** What the structures around add to the noise of this chunk (the game's "beardifier"). */
    synchronized DensityFunctionTypes.Beardifying beard(int cx, int cz) {
        List<Start> near = new ArrayList<>();
        fossils.near(cx, cz, near);
        List<StructureStart> l = new ArrayList<>();
        int x0 = cx * 16, z0 = cz * 16;
        for (Start s : near) { // getBoundingBox() already includes the 12 blocks around
            if (s.start != null && s.start.getBoundingBox().intersectsXZ(x0, z0, x0 + 15, z0 + 15)) l.add(s.start);
        }
        if (l.isEmpty()) return DensityFunctionTypes.Beardifier.INSTANCE; // (nothing)
        return StructureWeightSampler.createStructureWeightSampler(new StructureAccessor(null, null, null) {
            @Override
            public List<StructureStart> getStructureStarts(ChunkPos pos, Predicate<Structure> predicate) {
                return l;
            }
        }, new ChunkPos(cx, cz));
    }

    private Start pick(StructureSet set, ChunkPos pos) {
        List<StructureSet.WeightedEntry> left = new ArrayList<>(set.structures());
        if (left.size() == 1) return build(left.get(0).structure(), pos);
        ChunkRandom random = new ChunkRandom(new CheckedRandom(0L));
        random.setCarverSeed(seed, pos.x, pos.z);
        int total = 0;
        for (StructureSet.WeightedEntry e : left) total += e.weight();
        while (!left.isEmpty()) {
            int j = random.nextInt(total), k = 0;
            for (StructureSet.WeightedEntry e : left) {
                j -= e.weight();
                if (j < 0) break;
                k++;
            }
            StructureSet.WeightedEntry e = left.get(k);
            Start s = build(e.structure(), pos);
            if (s != Start.NONE) return s;
            left.remove(k);
            total -= e.weight();
        }
        return Start.NONE;
    }

    private Start build(RegistryEntry<Structure> structure, ChunkPos pos) {
        Set<RegistryKey<Biome>> fits = BIOMES.get(structure.getKey().orElseThrow());
        if (fits == null) return Start.NONE; // not a Nether structure (the overworld's ruined portals)
        if (fits.size() == 1 && !anywhere(fits, pos)) return Start.NONE; // fossils: quick answer outside soul sand valleys
        int[] o = order.get(structure.value());
        try {
            StructureStart s = structure.value().createStructureStart(structure, World.NETHER, data.registries, generator, biomeSource, noiseConfig,
                data.templates, seed, pos, 0, height, b -> b.getKey().map(fits::contains).orElse(false));
            if (s == null || !s.hasChildren()) return Start.NONE;
            List<StructurePiece> pieces = s.getChildren();
            BlockBox[] boxes = new BlockBox[pieces.size()];
            for (int i = 0; i < boxes.length; i++) boxes[i] = pieces.get(i).getBoundingBox();
            return new Start(pos, s, boxes, o[0], o[1]);
        }
        catch (RuntimeException e) {
            lastError = structure.getKey().get().getValue() + " at chunk " + pos.x + " " + pos.z + ": " + e;
            return new Start(pos, null, null, o[0], o[1]);
        }
    }

    /** Is one of these biomes in the start chunk? (The Nether's biomes don't change with height.) */
    private boolean anywhere(Set<RegistryKey<Biome>> fits, ChunkPos pos) {
        for (int x = 0; x < 4; x++) {
            for (int z = 0; z < 4; z++) {
                if (biomes.get(pos.x * 4 + x, pos.z * 4 + z).getKey().map(fits::contains).orElse(false)) return true;
            }
        }
        return false;
    }
}

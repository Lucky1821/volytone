package dev.volytone.brain.terrain.gen;

import com.mojang.serialization.Lifecycle;
import net.minecraft.datafixer.Schemas;
import net.minecraft.registry.BuiltinRegistries;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.registry.SimpleRegistry;
import net.minecraft.resource.LifecycledResourceManagerImpl;
import net.minecraft.resource.ResourceType;
import net.minecraft.resource.VanillaDataPackProvider;
import net.minecraft.structure.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The worldgen data the structures need and a connected client doesn't have: the template pools (bastions) and the structure
 * templates (bastions, ruined portals, fossils). Both are inside the game's own jar - single player uses them - so they are
 * read from there, not from the server.
 */
final class WorldgenData {
    final RegistryWrapper.WrapperLookup lookup = BuiltinRegistries.createWrapperLookup();
    /** The client's registries plus the template pools. */
    final DynamicRegistryManager registries;
    final StructureTemplateManager templates;

    WorldgenData(DynamicRegistryManager client) {
        Map<RegistryKey<? extends Registry<?>>, Registry<?>> all = new HashMap<>();
        client.streamAllRegistries().forEach(e -> all.put(e.key(), e.value()));
        all.computeIfAbsent(RegistryKeys.TEMPLATE_POOL, k -> copy(RegistryKeys.TEMPLATE_POOL));
        this.registries = new DynamicRegistryManager.ImmutableImpl(all);
        this.templates = templates();
    }

    /** A built-in registry as a real {@link Registry} (the built-in lookup only offers lookups). */
    <T> Registry<T> copy(RegistryKey<Registry<T>> key) {
        SimpleRegistry<T> r = new SimpleRegistry<>(key, Lifecycle.stable());
        lookup.getOrThrow(key).streamEntries().forEach(e -> Registry.register(r, e.registryKey(), e.value()));
        r.freeze();
        return r;
    }

    /**
     * The game's template loader on the game's own data pack. It also wants a world folder, where a map maker's own templates
     * could be: it gets a temporary one, empty and deleted right away (the loader then skips it).
     */
    private static StructureTemplateManager templates() {
        LifecycledResourceManagerImpl resources = new LifecycledResourceManagerImpl(ResourceType.SERVER_DATA, List.of(VanillaDataPackProvider.createDefaultPack()));
        try {
            Path dir = Files.createTempDirectory("vg-templates");
            try (LevelStorage.Session session = LevelStorage.create(dir).createSessionWithoutSymlinkCheck("none")) {
                return new StructureTemplateManager(resources, session, Schemas.getFixer(), Registries.BLOCK);
            }
            finally {
                delete(dir);
            }
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path dir) {
        try (var files = Files.walk(dir)) {
            for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
        catch (IOException ignored) {
            // an empty folder left in the system's temp directory
        }
    }
}

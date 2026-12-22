package dev.volytone;

import dev.volytone.brain.terrain.TerrainTicker;
import dev.volytone.commands.VGotoCommand;
import dev.volytone.gui.VolytoneTab;
import dev.volytone.modules.Volytone;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.commands.Commands;
import meteordevelopment.meteorclient.systems.Systems;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * Meteor addon entrypoint: Volytone (.vgoto) and its own tab in Meteor's top bar.
 */
public class VolytoneAddon extends MeteorAddon {
    private static final Logger LOG = LoggerFactory.getLogger("Volytone");

    @Override
    public void onInitialize() {
        copyOldConfig();
        MeteorClient.EVENT_BUS.subscribe(new TerrainTicker());
        MeteorClient.EVENT_BUS.subscribe(dev.volytone.brain.pathing.CubeCache.INSTANCE); // (for good: block changes while no flight runs count too)
        // Volytone is not a Meteor module (like Baritone): started with .vgoto or from the World Map, set up in its tab, its
        // settings saved by a Meteor system of its own (meteor-client/volytone.nbt).
        new Volytone();
        Systems.add(new VolytoneSettings());
        Pause.init();
        Commands.add(new VGotoCommand());
        VolytoneTab.register();
    }

    /**
     * Before Volytone the mod was volytragoto: config/volytragoto.properties (tuning). Copied, not moved, so that
     * the old jar still finds it.
     */
    private static void copyOldConfig() {
        Path config = FabricLoader.getInstance().getConfigDir();
        try {
            if (SavedRename.copyOld(config.resolve("volytragoto.properties"), config.resolve("volytone.properties")))
                LOG.info("[VG] config/volytragoto.properties copied to config/volytone.properties");
        }
        catch (Throwable t) {
            LOG.warn("[VG] couldn't copy the old volytragoto config: {}", t.toString());
        }
    }

    @Override
    public String getPackage() {
        return "dev.volytone";
    }
}

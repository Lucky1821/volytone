package dev.volytone;

import dev.volytone.modules.Volytone;
import meteordevelopment.meteorclient.systems.System;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.Settings;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;

/**
 * Saves Volytone's settings in meteor-client/volytone.nbt, as one of Meteor's systems (saved and loaded with the others).
 * Volytone used to be a module: the first time, its settings are taken from its entry in modules.nbt.
 */
public class VolytoneSettings extends System<VolytoneSettings> {
    private static final Logger LOG = LoggerFactory.getLogger("Volytone");

    public VolytoneSettings() {
        super("volytone");
    }

    @Override
    public void load(File folder) {
        File f = folder == null ? getFile() : new File(folder, getFile().getName());
        if (!f.exists()) {
            File modules = new File(f.getParentFile(), "modules.nbt");
            try {
                NbtCompound old = SavedRename.oldSettings(modules.toPath());
                if (old != null) {
                    Volytone.get().settings.fromTag(old);
                    takeOverMoved(old);
                    takeOverMaxSpeed(old);
                    LOG.info("[VG] settings taken over from the old Volytone module in {}", modules);
                }
            }
            catch (Throwable t) {
                LOG.warn("[VG] couldn't read the old module settings in {}: {}", modules, t.toString());
            }
            return;
        }
        super.load(folder);
    }

    @Override
    public NbtCompound toTag() {
        NbtCompound tag = new NbtCompound();
        tag.put("settings", Volytone.get().settings.toTag());
        return tag;
    }

    @Override
    public VolytoneSettings fromTag(NbtCompound tag) {
        Volytone.get().settings.fromTag(tag.getCompoundOrEmpty("settings"));
        takeOverMoved(tag.getCompoundOrEmpty("settings"));
        takeOverMaxSpeed(tag.getCompoundOrEmpty("settings"));
        return this;
    }

    /**
     * Meteor reads a setting only from the group it was saved in: those moved to another group (arrive, goal-waypoint and
     * logout-on-arrival went to Arrival) keep their saved value this way.
     */
    private static void takeOverMoved(NbtCompound saved) {
        Settings settings = Volytone.get().settings;
        for (NbtElement g : saved.getListOrEmpty("groups")) {
            if (!(g instanceof NbtCompound group)) continue;
            String was = group.getString("name", "");
            for (NbtElement e : group.getListOrEmpty("settings")) {
                if (!(e instanceof NbtCompound tag)) continue;
                String name = tag.getString("name", "");
                SettingGroup now = groupOf(settings, name);
                if (now == null || now.name.equals(was)) continue;
                try {
                    now.get(name).fromTag(tag);
                }
                catch (Throwable t) {
                    LOG.warn("[VG] couldn't take over the saved {}: {}", name, t.toString());
                }
            }
        }
    }

    private static SettingGroup groupOf(Settings settings, String name) {
        for (SettingGroup g : settings.groups) if (g.get(name) != null) return g;
        return null;
    }

    /** max-speed (blocks/tick, it could only lower VolytraFly's speed) became speed (blocks/second): keep a set limit. */
    private static void takeOverMaxSpeed(NbtCompound settings) {
        double old = SavedRename.oldMaxSpeed(settings);
        if (old > 0) {
            Volytone.get().speed.set(old * 20);
            LOG.info("[VG] max-speed {} blocks/tick is now speed {} blocks/second", old, old * 20);
        }
    }
}

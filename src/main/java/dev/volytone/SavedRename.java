package dev.volytone;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;

import java.nio.file.Files;
import java.nio.file.Path;

/** What earlier versions saved under other names: the Volytone module's settings (volytone, before that volytra-goto). */
final class SavedRename {
    private SavedRename() {}

    /** The settings of the old Volytone module in a modules.nbt (the newer name first), or null. */
    static NbtCompound oldSettings(Path f) throws java.io.IOException {
        if (!Files.isRegularFile(f)) return null;
        NbtCompound root = NbtIo.read(f);
        if (root == null) return null;
        for (String name : new String[] {"volytone", "volytra-goto"}) {
            for (NbtElement e : root.getListOrEmpty("modules")) {
                if (e instanceof NbtCompound c && c.getString("name", "").equals(name) && c.contains("settings")) return c.getCompoundOrEmpty("settings");
            }
        }
        return null;
    }

    /**
     * The old max-speed setting (blocks/tick, 0 = none) in saved settings, or -1 when it isn't there or the newer speed
     * setting (blocks/second) is: max-speed only ever lowered VolytraFly's speed, speed replaces it.
     */
    static double oldMaxSpeed(NbtCompound settings) {
        double[] found = {-1};
        boolean[] newer = {false};
        walk(settings, found, newer);
        return newer[0] ? -1 : found[0];
    }

    private static void walk(NbtElement e, double[] found, boolean[] newer) {
        if (e instanceof NbtCompound c) {
            String name = c.getString("name", "");
            if (name.equals("max-speed") && c.contains("value")) found[0] = c.getDouble("value", 0);
            if (name.equals("speed") && c.contains("value")) newer[0] = true;
            for (String k : c.getKeys()) walk(c.get(k), found, newer);
        }
        else if (e instanceof net.minecraft.nbt.NbtList l) for (NbtElement x : l) walk(x, found, newer);
    }

    /** Copies a file to its new name, if only the old one is there. */
    static boolean copyOld(Path from, Path to) throws java.io.IOException {
        if (!Files.isRegularFile(from) || Files.exists(to)) return false;
        Files.copy(from, to);
        return true;
    }
}

package dev.volytone.follow;

import net.minecraft.client.MinecraftClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The green "Volytone Goal" waypoint Volytone keeps in Xaero's Minimap while it is flying somewhere. */
public final class GoalWaypoint {
    public static final String NAME = "Volytone Goal";
    private static final Logger LOG = LoggerFactory.getLogger("Volytone");

    private static Object shownIn;
    private static boolean warned;

    private GoalWaypoint() {
    }

    /** Show (or move) the goal. y == null: at the height you are at now. Does nothing without Xaero's Minimap. */
    public static void show(int x, Integer y, int z) {
        if (!XaeroBridge.minimapLoaded()) return;
        try {
            MinecraftClient mc = MinecraftClient.getInstance();
            int yy = y != null ? y : mc.player != null ? mc.player.getBlockY() : 64;
            Object set = XaeroBridge.showGoal(NAME, x, yy, z);
            if (set == null) return;
            if (shownIn != null && shownIn != set) XaeroBridge.removeGoal(shownIn, NAME); // (another waypoint set was chosen since)
            shownIn = set;
        }
        catch (Throwable t) {
            warn(t);
        }
    }

    /** Take it away again (the goto ended or was stopped). */
    public static void clear() {
        Object set = shownIn;
        shownIn = null;
        if (set == null) return;
        try {
            XaeroBridge.removeGoal(set, NAME);
        }
        catch (Throwable t) {
            warn(t);
        }
    }

    private static void warn(Throwable t) {
        if (warned) return;
        warned = true;
        LOG.warn("[VG] couldn't update the Volytone Goal waypoint: {}", t.toString());
    }
}

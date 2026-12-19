package dev.volytone;

import com.volytrafly.modules.movement.volytrafly.VolytraFly;
import meteordevelopment.meteorclient.settings.Setting;

import java.lang.reflect.Method;

/** What differs between VolytraFly versions: the modes that can't run together with a goto, and where its key check is. */
public final class VolytraFlyModes {
    /**
     * Setting name, then the name to show. Autopilot, Highway Mode, Autohighway and Autonav fly somewhere themselves;
     * Overdrive runs the player's tick many times over; Endless Elytra takes the elytra off in flight. Looked up by name:
     * no version has all of them.
     */
    private static final String[][] CONFLICTS = {
        {"auto-pilot", "Autopilot"},
        {"highway-mode", "Highway Mode"},
        {"autohighway", "Autohighway"},
        {"autonav", "Autonav"},
        {"overdrive", "Overdrive"},
        {"endless-elytra", "Endless Elytra"},
    };

    private VolytraFlyModes() {
    }

    /** The VolytraFly mode that is on and can't run together with a goto, or null. */
    public static String conflict(VolytraFly vf) {
        for (String[] c : CONFLICTS) {
            Setting<?> s = vf.settings.get(c[0]);
            if (s != null && Boolean.TRUE.equals(s.get())) return c[1];
        }
        return null;
    }

    /** Does this VolytraFly have the method VolytraFlyMixin / FlightAvoidanceMixin hook into? */
    public static boolean keyCheckFound() {
        if (hasKeyCheck(VolytraFly.class)) return true;
        try {
            return hasKeyCheck(Class.forName("com.volytrafly.modules.movement.volytrafly.FlightAvoidance", false, VolytraFly.class.getClassLoader()));
        }
        catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static boolean hasKeyCheck(Class<?> c) {
        for (Method m : c.getDeclaredMethods()) if (m.getName().equals("isKeyPhysicallyPressed")) return true;
        return false;
    }
}

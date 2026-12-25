package dev.volytone.follow;

import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Xaero's Minimap (waypoints), reached by reflection so that Volytone builds without its jar and still loads without it.
 * Everything here can throw; callers catch.
 */
public final class XaeroBridge {
    public record Wp(String name, int x, int y, int z) {}

    private static final java.util.Map<String, Method> METHODS = new ConcurrentHashMap<>();

    private XaeroBridge() {
    }

    public static boolean minimapLoaded() {
        FabricLoader f = FabricLoader.getInstance();
        return f.isModLoaded("xaerominimap") || f.isModLoaded("xaerominimapfair");
    }

    // ------------------------------------------------------------------ minimap waypoints

    /** The waypoints of the minimap's current world (dimension) and waypoint set. Disabled ones are left out. */
    public static List<Wp> waypoints() throws Exception {
        List<Wp> out = new ArrayList<>();
        Object module = Class.forName("xaero.hud.minimap.BuiltInHudModules").getField("MINIMAP").get(null);
        Object session = call(module, "getCurrentSession");
        if (session == null) return out;
        Object world = call(call(session, "getWorldManager"), "getCurrentWorld");
        if (world == null) return out;
        Object set = call(world, "getCurrentWaypointSet");
        if (set == null) return out;
        for (Object w : (Iterable<?>) call(set, "getWaypoints")) {
            if (Boolean.TRUE.equals(call(w, "isDisabled"))) continue;
            out.add(new Wp((String) call(w, "getName"), ((Number) call(w, "getX")).intValue(),
                ((Number) call(w, "getY")).intValue(), ((Number) call(w, "getZ")).intValue()));
        }
        return out;
    }


    // ------------------------------------------------------------------ the goal waypoint

    /** The waypoint set of the minimap's current dimension, with its session and world. */
    private static Object[] currentSet() throws Exception {
        Object module = Class.forName("xaero.hud.minimap.BuiltInHudModules").getField("MINIMAP").get(null);
        Object session = call(module, "getCurrentSession");
        if (session == null) return null;
        Object world = call(call(session, "getWorldManager"), "getCurrentWorld");
        if (world == null) return null;
        Object set = call(world, "getCurrentWaypointSet");
        return set == null ? null : new Object[] {session, world, set};
    }

    private static void refresh() throws Exception {
        Class<?> mods;
        try {
            mods = Class.forName("xaero.map.mods.SupportMods");
        }
        catch (ClassNotFoundException e) {
            return; // no World Map, nothing to refresh
        }
        Object support = mods.getField("xaeroMinimap").get(null);
        if (support != null) call(support, "requestWaypointsRefresh");
    }

    private static List<Object> find(Object set, String name, Integer x, Integer y, Integer z) throws Exception {
        List<Object> hits = new ArrayList<>();
        for (Object w : (Iterable<?>) call(set, "getWaypoints")) {
            if (!name.equals(call(w, "getName"))) continue;
            if (x != null && (((Number) call(w, "getX")).intValue() != x || ((Number) call(w, "getY")).intValue() != y
                || ((Number) call(w, "getZ")).intValue() != z)) continue;
            hits.add(w);
        }
        return hits;
    }

    /**
     * Puts a green temporary waypoint called name at x y z into the minimap (temporary ones are never written to disk and
     * vanish with the world), replacing an older one of that name. Returns the set it went into, for {@link #removeGoal}.
     */
    public static Object showGoal(String name, int x, int y, int z) throws Exception {
        Object[] c = currentSet();
        if (c == null) return null;
        for (Object old : find(c[2], name, null, null, null)) call(c[2], "remove", old);
        Class<?> colorC = Class.forName("xaero.hud.minimap.waypoint.WaypointColor");
        Class<?> purposeC = Class.forName("xaero.hud.minimap.waypoint.WaypointPurpose");
        Object wp = Class.forName("xaero.common.minimap.waypoints.Waypoint")
            .getConstructor(int.class, int.class, int.class, String.class, String.class, colorC, purposeC, boolean.class)
            .newInstance(x, y, z, name, "G", colorC.getField("GREEN").get(null), purposeC.getField("NORMAL").get(null), true);
        call(c[2], "add", wp);
        refresh();
        return c[2];
    }

    /** Take the goal waypoint out of the set it was shown in. */
    public static void removeGoal(Object set, String name) throws Exception {
        if (set == null) return;
        for (Object w : find(set, name, null, null, null)) call(set, "remove", w);
        refresh();
    }

    // ------------------------------------------------------------------ reflection helper

    /** Do the arguments fit the parameter types (a primitive parameter takes its wrapper)? Tells overloads apart. */
    private static boolean fits(Class<?>[] params, Object[] args) {
        for (int i = 0; i < params.length; i++) {
            Class<?> p = params[i];
            Object a = args[i];
            if (p.isPrimitive()) {
                if (a == null) return false;
                Class<?> w = p == int.class ? Integer.class : p == boolean.class ? Boolean.class : p == double.class ? Double.class
                    : p == long.class ? Long.class : p == float.class ? Float.class : p == short.class ? Short.class
                    : p == byte.class ? Byte.class : Character.class;
                if (!w.isInstance(a)) return false;
            }
            else if (a != null && !p.isInstance(a)) return false;
        }
        return true;
    }

    private static Object call(Object target, String name, Object... args) throws Exception {
        if (target == null) return null;
        // The lookup (getMethods + overload matching) is the costly part, so it is remembered per class, method name and argument types.
        StringBuilder key = new StringBuilder(target.getClass().getName()).append('#').append(name);
        for (Object a : args) key.append('|').append(a == null ? "null" : a.getClass().getName());
        Method found = METHODS.get(key.toString());
        if (found == null) {
            for (Method m : target.getClass().getMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != args.length || !fits(m.getParameterTypes(), args)) continue;
                m.setAccessible(true);
                found = m;
                METHODS.put(key.toString(), m);
                break;
            }
        }
        if (found == null) throw new NoSuchMethodException(target.getClass().getName() + "." + name + "/" + args.length);
        return found.invoke(target, args);
    }
}

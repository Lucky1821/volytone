package dev.volytone;

import dev.volytone.follow.GoalWaypoint;
import dev.volytone.modules.Volytone;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.Reader;
import java.io.Writer;
import java.util.Locale;
import java.util.Properties;

/**
 * A paused goto: its goal and the spot where it was paused. Nothing is searched or drawn while paused, only the goal
 * waypoint stays. Resumed with .vgoto resume, or on its own after a log in (resume-on-login) when the pause came from a
 * log out or a server restart. Kept in meteor-client/volytone-pause.properties, so a closed game remembers it too.
 */
public final class Pause {
    private static final Logger LOG = LoggerFactory.getLogger("Volytone");
    private static final MinecraftClient mc = MinecraftClient.getInstance();
    private static final File FILE = new File(MeteorClient.FOLDER, "volytone-pause.properties");

    /** Closer than this to the pause spot: no need to fly back there first. */
    private static final double THERE = 8;
    /** Flying back: this close to the pause spot counts as being back. */
    private static final double BACK = 5;
    /** Ticks in the world before resuming after a log in (the chunks around come in first). */
    private static final int JOIN_WAIT = 20;

    /**
     * Goal (y == null: land), where it was paused, on which server and in which dimension. auto: paused by a log out or
     * a restart, so resume-on-login may take it up again (not after a manual pause, nor a log out to stay alive). vf: we
     * turned VolytraFly on for it, so it goes off again after landing.
     */
    public record State(String server, String dim, int x, Integer y, int z, Vec3d at, boolean auto, boolean vf) {
        String goal() {
            return y == null ? x + " " + z : x + " " + y + " " + z;
        }
    }

    private static State paused;
    /** On the way back to the pause spot: where it goes on to from there. */
    private static State returning;
    /** An emergency landing is under way: the goto it broke off. */
    private static State broken;
    private static boolean joined;
    private static int joinTicks;
    /** Said on the next tick: a message sent while a chat message is being handled takes that one's place. */
    private static String say;

    private Pause() {
    }

    public static State paused() {
        return paused;
    }

    /** Listens for log ins (all the time, not only while flying). */
    public static void init() {
        load();
        MeteorClient.EVENT_BUS.subscribe(new Pause());
    }

    /** The goto under way as it would be paused now: where it goes in the end, not the pause spot or landing spot on the way. */
    private static State current(Volytone g, boolean auto) {
        State r = returning;
        if (r != null) return new State(r.server, r.dim, r.x, r.y, r.z, r.at, auto, r.vf || g.weEnabledVf);
        // (an emergency landing: no elytra to go on with by itself)
        if (broken != null) return new State(broken.server, broken.dim, broken.x, broken.y, broken.z, mc.player.getEntityPos(), false, broken.vf);
        Integer y = g.arrive.get() == Volytone.Arrive.Hover ? g.targetY.get() : null;
        return new State(server(), dim(), g.targetX.get(), y, g.targetZ.get(), mc.player.getEntityPos(), auto, g.weEnabledVf);
    }

    /** Pause the goto under way. auto: see {@link State}. False when nothing is flying. */
    public static boolean pause(Volytone g, boolean auto) {
        if (!g.isActive() || mc.player == null || mc.world == null) return false;
        State s = current(g, auto);
        returning = broken = null;
        paused = s; // (before it stops: that leaves the goal waypoint of a paused goto alone)
        g.toggle();
        joined = false;
        if (g.goalWaypoint.get()) GoalWaypoint.show(s.x, s.y, s.z);
        save();
        LOG.info("[VG] paused ({}): goal {}, at {}", auto ? "log out / restart" : "by hand", s.goal(), s.at);
        return true;
    }

    /** Take the paused goto up again. Writes what went wrong in the chat when it can't. */
    public static boolean resume(Volytone g) {
        State s = paused;
        if (s == null) {
            g.error("Nothing is paused.");
            return false;
        }
        if (mc.player == null || mc.world == null) return false;
        if (!s.server.equals(server())) {
            g.error("It was paused on another server (%s).", s.server);
            return false;
        }
        if (!s.dim.equals(dim())) {
            g.error("It was paused in %s - go back there to resume.", pretty(s.dim));
            return false;
        }
        double d = mc.player.getEntityPos().distanceTo(s.at);
        boolean back = d > THERE && d <= g.returnDistance.get(), taken;
        if (back) {
            g.info("Resuming: back to where it was paused (%.0f blocks), then on to %s.", d, s.goal());
            taken = g.goTo(MathHelper.floor(s.at.x), MathHelper.floor(s.at.y), MathHelper.floor(s.at.z), s.x, s.y, s.z);
        }
        else {
            g.info("Resuming the flight to %s.", s.goal());
            taken = g.goTo(s.x, s.y, s.z, s.x, s.y, s.z);
        }
        if (!taken) return false; // (refused: no elytra, VolytraFly off... - stays paused)
        paused = null;
        if (back) returning = s;
        if (s.vf) g.weEnabledVf = true; // (still on since then, so it didn't turn it on this time)
        save();
        return true;
    }

    /** A new goto was taken: the paused one, or what the one under way was to go on to, no longer counts. */
    public static void forget() {
        if (paused == null && returning == null && broken == null) return;
        paused = returning = broken = null;
        save();
    }

    /** Forget the paused goto and its waypoint (.vgoto stop). */
    public static void clear() {
        if (paused != null) GoalWaypoint.clear();
        forget();
    }

    /** The goto stopped (not paused): it no longer goes on from the pause spot. */
    public static void stopped() {
        if (returning == null && broken == null) return;
        returning = broken = null;
        save();
    }

    /** The goto under way is broken off for an emergency landing: remembered in case it is paused there. Gives its goal. */
    public static String breakOff(Volytone g) {
        broken = current(g, false);
        returning = null;
        save();
        return broken.goal();
    }

    /** Every tick while flying, before the brain: back at the pause spot = on to the goal. */
    public static void tickFlying(Volytone g) {
        State r = returning;
        if (r != null && mc.player != null && mc.player.getEntityPos().distanceTo(r.at) <= BACK) arrived(g);
    }

    /** As near to the pause spot as it gets: on to the goal. False when it isn't flying back to one. */
    public static boolean arrived(Volytone g) {
        State r = returning;
        if (r == null) return false;
        returning = null;
        save();
        g.info("Back where it was paused - on to %s.", r.goal());
        g.goTo(r.x, r.y, r.z, r.x, r.y, r.z);
        return true;
    }

    /** Say this on the next tick (see {@link #say}). */
    public static void sayNextTick(String text) {
        say = text;
    }

    @EventHandler
    private void onJoin(GameJoinedEvent event) {
        joined = paused != null;
        joinTicks = 0;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        State s = paused;
        Volytone g = Volytone.get();
        if (say != null && g != null && mc.player != null) {
            g.info("%s", say);
            say = null;
        }
        if (!joined || s == null || g == null || mc.player == null || mc.world == null) return;
        if (g.isActive()) {
            joined = false;
            return;
        }
        // (6b6t's restart: first the waiting server, in the End - only the world it was paused in counts)
        if (!s.dim.equals(dim()) || !s.server.equals(server())) {
            joinTicks = 0;
            return;
        }
        // (until then the game doesn't move the player, and doesn't know whether it is on the ground)
        if (++joinTicks < JOIN_WAIT || !mc.player.networkHandler.isLoaded() || !mc.world.getChunkManager().isChunkLoaded(mc.player.getBlockX() >> 4, mc.player.getBlockZ() >> 4)) return;
        joined = false;
        // (temporary waypoints go with the world)
        if (g.goalWaypoint.get()) GoalWaypoint.show(s.x, s.y, s.z);
        if (s.auto && g.resumeOnLogin.get()) resume(g);
        else g.info("Paused flight to %s: .vgoto resume to carry on.", s.goal());
    }

    /** The server (address), or singleplayer. */
    private static String server() {
        if (mc.isInSingleplayer()) return "singleplayer";
        ServerInfo e = mc.getCurrentServerEntry();
        return e == null || e.address == null ? "?" : e.address.toLowerCase(Locale.ROOT);
    }

    private static String dim() {
        return mc.world == null ? "?" : mc.world.getRegistryKey().getValue().toString();
    }

    private static String pretty(String dim) {
        if (dim.equals(World.NETHER.getValue().toString())) return "the Nether";
        if (dim.equals(World.OVERWORLD.getValue().toString())) return "the Overworld";
        if (dim.equals(World.END.getValue().toString())) return "the End";
        return dim;
    }

    private static void save() {
        try {
            State s = paused != null ? paused : returning != null ? returning : broken;
            if (s == null) {
                if (FILE.exists() && !FILE.delete()) LOG.warn("[VG] couldn't delete {}", FILE);
                return;
            }
            Properties p = new Properties();
            p.setProperty("server", s.server);
            p.setProperty("dim", s.dim);
            p.setProperty("x", String.valueOf(s.x));
            if (s.y != null) p.setProperty("y", String.valueOf(s.y));
            p.setProperty("z", String.valueOf(s.z));
            p.setProperty("at", s.at.x + " " + s.at.y + " " + s.at.z);
            p.setProperty("auto", String.valueOf(s.auto));
            p.setProperty("vf", String.valueOf(s.vf));
            FILE.getParentFile().mkdirs();
            try (Writer w = new FileWriter(FILE)) {
                p.store(w, "Volytone: the paused goto (deleted when it is resumed or stopped)");
            }
        }
        catch (Throwable t) {
            LOG.warn("[VG] couldn't save the pause: {}", t.toString());
        }
    }

    private static void load() {
        if (!FILE.exists()) return;
        try (Reader r = new FileReader(FILE)) {
            Properties p = new Properties();
            p.load(r);
            String[] at = p.getProperty("at").trim().split(" ");
            String y = p.getProperty("y"), server = p.getProperty("server"), dim = p.getProperty("dim");
            if (server == null || dim == null) throw new IllegalArgumentException("not all of it is there");
            paused = new State(server, dim, Integer.parseInt(p.getProperty("x")), y == null ? null : Integer.parseInt(y),
                Integer.parseInt(p.getProperty("z")), new Vec3d(Double.parseDouble(at[0]), Double.parseDouble(at[1]), Double.parseDouble(at[2])),
                Boolean.parseBoolean(p.getProperty("auto")), Boolean.parseBoolean(p.getProperty("vf")));
            LOG.info("[VG] a paused goto to {} from last time", paused.goal());
        }
        catch (Throwable t) {
            LOG.warn("[VG] couldn't read {}: {}", FILE, t.toString());
        }
    }
}

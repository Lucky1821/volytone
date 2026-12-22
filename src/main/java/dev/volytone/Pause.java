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
     * a restart, so resume-on-login may take it up again (not after a manual pause, nor a log out to stay alive).
     */
    public record State(String server, String dim, int x, Integer y, int z, Vec3d at, boolean auto) {
        String goal() {
            return y == null ? x + " " + z : x + " " + y + " " + z;
        }
    }

    private static State paused;
    /** On the way back to the pause spot: where it goes on to from there. */
    private static State returning;
    private static boolean joined;
    private static int joinTicks;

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

    /** Pause the goto under way. auto: see {@link State}. False when nothing is flying. */
    public static boolean pause(Volytone g, boolean auto) {
        if (!g.isActive() || mc.player == null || mc.world == null) return false;
        State s;
        if (returning != null) s = new State(returning.server, returning.dim, returning.x, returning.y, returning.z, returning.at, auto);
        else {
            Integer y = g.arrive.get() == Volytone.Arrive.Hover ? g.targetY.get() : null;
            s = new State(server(), dim(), g.targetX.get(), y, g.targetZ.get(), mc.player.getEntityPos(), auto);
        }
        returning = null;
        g.stopKeepingWaypoint();
        paused = s;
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
        boolean back = d > THERE && d <= g.returnDistance.get();
        paused = null;
        if (back) {
            g.info("Resuming: back to where it was paused (%.0f blocks), then on to %s.", d, s.goal());
            g.goTo(MathHelper.floor(s.at.x), MathHelper.floor(s.at.y), MathHelper.floor(s.at.z), s.x, s.y, s.z);
        }
        else {
            g.info("Resuming the flight to %s.", s.goal());
            g.goTo(s.x, s.y, s.z, s.x, s.y, s.z);
        }
        if (!g.isActive()) { // (refused: no elytra, VolytraFly off... - stays paused)
            paused = s;
            return false;
        }
        if (back) returning = s;
        save();
        return true;
    }

    /** Forget the paused goto (.vgoto stop, or a new goto). */
    public static void clear() {
        boolean had = paused != null || returning != null;
        returning = null;
        if (paused != null) {
            paused = null;
            GoalWaypoint.clear();
        }
        if (had) save();
    }

    /** The goto stopped (not paused): it no longer goes on from the pause spot. */
    public static void stopped() {
        if (returning == null) return;
        returning = null;
        save();
    }

    /** Every tick while flying, before the brain: back at the pause spot = on to the goal. */
    public static void tickFlying(Volytone g) {
        State r = returning;
        if (r == null || mc.player == null) return;
        if (mc.player.getEntityPos().distanceTo(r.at) > BACK) return;
        returning = null;
        save();
        g.info("Back where it was paused - on to %s.", r.goal());
        g.goTo(r.x, r.y, r.z, r.x, r.y, r.z);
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
        if (++joinTicks < JOIN_WAIT || !mc.world.getChunkManager().isChunkLoaded(mc.player.getBlockX() >> 4, mc.player.getBlockZ() >> 4)) return;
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
            State s = paused != null ? paused : returning;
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
            String y = p.getProperty("y");
            paused = new State(p.getProperty("server"), p.getProperty("dim"), Integer.parseInt(p.getProperty("x")), y == null ? null : Integer.parseInt(y),
                Integer.parseInt(p.getProperty("z")), new Vec3d(Double.parseDouble(at[0]), Double.parseDouble(at[1]), Double.parseDouble(at[2])),
                Boolean.parseBoolean(p.getProperty("auto")));
            LOG.info("[VG] a paused goto to {} from last time", paused.goal());
        }
        catch (Throwable t) {
            LOG.warn("[VG] couldn't read {}: {}", FILE, t.toString());
        }
    }
}

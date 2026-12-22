package dev.volytone.brain;

import net.minecraft.client.MinecraftClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Once a second, while debug-log is on: the frame rate, and what Volytone takes of the processor. Written without a goto too,
 * so that a log shows both sides. It only measures: nothing is slowed down by it.
 */
public final class FpsLog {
    private static final Logger LOG = LoggerFactory.getLogger("Volytone");

    private static final class Watched {
        final Thread thread;
        long cpu = -1;

        Watched(Thread thread) {
            this.thread = thread;
        }
    }

    private static final List<Watched> watched = new CopyOnWriteArrayList<>();
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static Watched game;
    private static long last;
    private static boolean was;
    /** Time the game thread spent in Volytone's tick, move and render since the last line. Game thread only. */
    private static long tickNanos, moveNanos, renderNanos;

    private FpsLog() {
    }

    /** Count what this thread uses. */
    public static Thread watch(Thread t) {
        watched.removeIf(w -> w.thread.getState() == Thread.State.TERMINATED);
        watched.add(new Watched(t));
        return t;
    }

    /** The game thread was in this part of Volytone for so long. */
    public static void spent(String what, long nanos) {
        switch (what) {
            case "tick" -> tickNanos += nanos;
            case "move" -> moveNanos += nanos;
            case "render" -> renderNanos += nanos;
            default -> {
            }
        }
    }

    /** Every tick, on the game thread. */
    public static void tick(boolean on, boolean going) {
        long now = System.nanoTime();
        if (!on) {
            was = false;
            return;
        }
        if (was && now - last < 1_000_000_000L) return;
        if (game == null || game.thread != Thread.currentThread()) game = new Watched(Thread.currentThread());
        double passed = now - last;
        boolean first = !was;
        was = true;
        last = now;
        double all = 0;
        StringBuilder each = new StringBuilder();
        double ofGame = used(game, passed);
        for (Watched w : watched) {
            double u = used(w, passed);
            all += u;
            if (u >= 0.02) each.append(each.isEmpty() ? "" : ", ").append(w.thread.getName().replace("VG ", "")).append(String.format(Locale.ROOT, " %.0f%%", u * 100));
        }
        // (the first line would count from who knows when)
        if (!first) LOG.info("[VG] fps {} | goto {} | game thread {}, of it ms in tick {} move {} render {} | background {} cores{}", MinecraftClient.getInstance().getCurrentFps(), going ? "on" : "off",
            String.format(Locale.ROOT, "%.0f%%", ofGame * 100), ms(tickNanos), ms(moveNanos), ms(renderNanos), String.format(Locale.ROOT, "%.2f", all), each.isEmpty() ? "" : " (" + each + ")");
        tickNanos = moveNanos = renderNanos = 0;
    }

    private static String ms(long nanos) {
        return String.format(Locale.ROOT, "%.1f", nanos / 1e6);
    }

    /** Processor time since the last look, as a share of one core. */
    private static double used(Watched w, double passed) {
        long cpu;
        try {
            cpu = THREADS.getThreadCpuTime(w.thread.threadId());
        }
        catch (UnsupportedOperationException e) {
            return 0;
        }
        if (cpu < 0) return 0; // (not started yet, or over)
        long before = w.cpu;
        w.cpu = cpu;
        return before < 0 ? cpu < passed ? cpu / passed : 0 : (cpu - before) / passed;
    }
}

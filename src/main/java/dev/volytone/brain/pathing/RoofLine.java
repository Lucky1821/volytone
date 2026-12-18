package dev.volytone.brain.pathing;

import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/**
 * The straight flight on top of the Nether roof (allow-nether-roof): how far the way ahead is clear, and what ends it there.
 * A block (or lava) means something is in the way: a path is planned round it. A chunk that hasn't loaded yet (with
 * wait-for-chunks) only means "not further than this for now": it flies up to its edge and waits there, the way a path
 * waits at the end of what is known. (Taking such a chunk for a block switched the straight flight off and on again every
 * few ticks at speed, braking each time.)
 * <p>
 * The box that is swept along (the gliding hitbox and its padding) is the one {@code clearLine} uses, but each column of
 * blocks it goes through is looked at once, not again for every 0.3 blocks of the way: 200 blocks ahead were some 300 000
 * block reads a tick.
 * <p>
 * No world in here, only questions about it, so it can be tested.
 */
public final class RoofLine {
    /** The questions about the world. */
    public interface World {
        /** The chunk is there to look at: loaded, and not an empty placeholder. */
        boolean known(int chunkX, int chunkZ);

        /** Anything from y0 to y1 (both included) in this column that the gliding hitbox can't go through. */
        boolean solid(int x, int z, int y0, int y1);

        /** Lava from y0 to y1 in this column, or a lava fall coming down onto it from up to {@code fall} blocks above y1. */
        boolean lava(int x, int z, int y0, int y1, int fall);
    }

    /** A box around the feet: half its width, and how far it reaches below and above them. */
    public record Box(double half, double below, double above) {
    }

    public enum Stop { NONE, BLOCK, UNKNOWN }

    /** The way is clear for so many blocks; then {@code stop} ends it (NONE: clear all the way that was asked about). */
    public record Ahead(double clear, Stop stop) {
    }

    private RoofLine() {
    }

    /**
     * Sweep the boxes from (x, y, z) along the horizontal direction (ux, uz) for {@code length} blocks, on the way from height y
     * to height toY (the whole way counts as being at any height between the two: a bit stricter than the real climb).
     *
     * @param hit           the hitbox and its padding: blocks, and chunks that aren't known
     * @param lava          the lava margin, null for none (fire resistance)
     * @param fall          how far above a column a lava fall is looked for
     * @param waitForChunks a chunk that isn't known ends the way (else it is taken for air)
     */
    public static Ahead sweep(double x, double y, double z, double ux, double uz, double length, double toY,
                              Box hit, Box lava, int fall, boolean waitForChunks, World w) {
        double n = Math.hypot(ux, uz);
        if (n < 1e-9 || !(length > 0)) {
            ux = uz = 0;
            length = 0;
        }
        else {
            ux /= n;
            uz /= n;
        }
        double lo = Math.min(y, toY), hi = Math.max(y, toY);
        int hy0 = floor(lo - hit.below()), hy1 = ceil(hi + hit.above()) - 1;
        int ly0 = lava == null ? 0 : floor(lo - lava.below()), ly1 = lava == null ? -1 : ceil(hi + lava.above()) - 1;
        // a step shorter than the narrowest box: no column can be stepped over
        double narrow = lava == null ? hit.half() : Math.min(hit.half(), lava.half());
        double step = Math.max(0.05, Math.min(1.0, 2 * narrow - 0.05));
        LongOpenHashSet seenHit = new LongOpenHashSet(), seenLava = new LongOpenHashSet();
        Long2BooleanOpenHashMap chunks = new Long2BooleanOpenHashMap();
        double clear = 0;
        for (double s = 0; ; s = Math.min(length, s + step)) {
            double px = x + ux * s, pz = z + uz * s;
            boolean unknown = false;
            // the hitbox: blocks, and the chunks it is in
            for (int cx = floor(px - hit.half()), cx1 = ceil(px + hit.half()) - 1; cx <= cx1; cx++) {
                for (int cz = floor(pz - hit.half()), cz1 = ceil(pz + hit.half()) - 1; cz <= cz1; cz++) {
                    long k = key(cx, cz);
                    if (!seenHit.add(k)) continue;
                    if (waitForChunks) {
                        long ck = key(cx >> 4, cz >> 4);
                        boolean known;
                        if (chunks.containsKey(ck)) known = chunks.get(ck);
                        else chunks.put(ck, known = w.known(cx >> 4, cz >> 4));
                        if (!known) {
                            unknown = true;
                            continue;
                        }
                    }
                    if (w.solid(cx, cz, hy0, hy1)) return new Ahead(clear, Stop.BLOCK);
                }
            }
            // the lava margin
            if (lava != null) {
                for (int cx = floor(px - lava.half()), cx1 = ceil(px + lava.half()) - 1; cx <= cx1; cx++) {
                    for (int cz = floor(pz - lava.half()), cz1 = ceil(pz + lava.half()) - 1; cz <= cz1; cz++) {
                        if (seenLava.add(key(cx, cz)) && w.lava(cx, cz, ly0, ly1, fall)) return new Ahead(clear, Stop.BLOCK);
                    }
                }
            }
            if (unknown) return new Ahead(clear, Stop.UNKNOWN);
            clear = s;
            if (s >= length) return new Ahead(length, Stop.NONE);
        }
    }

    private static long key(int a, int b) {
        return (long) a << 32 | b & 0xFFFFFFFFL;
    }

    private static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    private static int ceil(double v) {
        int i = (int) v;
        return v > i ? i + 1 : i;
    }
}

package dev.volytone.brain.terrain;

import java.util.Arrays;

/**
 * The band of chunks to predict: from the player towards the goal, so many chunks to either side, nearest first. Every chunk
 * of it - a route can't go through one nobody knows. (It used to be made of points 16 blocks apart, which left out chunks in
 * between on a diagonal course.)
 */
final class Corridor {
    /** How far (chunks) the player may get to the side of the band's middle before the band follows. */
    static final double SLACK = 3;

    private double hx = Double.NaN, hz;
    /** The point of the band's middle line next to the player, in chunks. */
    private double lineX = Double.NaN, lineZ;
    private int half = -1, length = -1;
    /** The chunks, as offsets from the player's: how far ahead (in 1/1024 of a chunk) << 32 | dx + 32768 << 16 | dz + 32768, sorted. */
    private long[] cells = new long[0];

    /**
     * @param hx     where to, as a vector of length 1
     * @param half   chunks to either side of the middle
     * @param length chunks ahead
     * @return is it another band now?
     */
    boolean set(double hx, double hz, int half, int length) {
        // (up to a chunk off at its far end nothing is made again)
        if (half == this.half && length == this.length && (this.hx * hx + this.hz * hz) > Math.cos(1.0 / length)) return false;
        this.hx = hx;
        this.hz = hz;
        this.half = half;
        this.length = length;
        // along the main axis of the course, and at each step across the width of the band
        boolean alongZ = Math.abs(hz) > Math.abs(hx);
        double slope = alongZ ? hx / hz : hz / hx, across = (half + 0.5) / Math.max(Math.abs(hx), Math.abs(hz));
        int r = length + half + 1, n = 0;
        long[] c = new long[(2 * half + 2) * (length + 2) * 2];
        for (int i = -r; i <= r; i++) {
            for (int j = (int) Math.ceil(i * slope - across); j <= i * slope + across; j++) {
                int dx = alongZ ? j : i, dz = alongZ ? i : j;
                double ahead = dx * hx + dz * hz;
                if (ahead < -1 || ahead > length) continue;
                if (n == c.length) c = Arrays.copyOf(c, n * 2);
                c[n++] = (long) ((ahead + 1) * 1024) << 32 | (long) (dx + 32768) << 16 | dz + 32768;
            }
        }
        cells = Arrays.copyOf(c, n);
        Arrays.sort(cells);
        return true;
    }

    /**
     * The player is here now (in chunks), after {@link #set}. The band goes forward with them, but not along with every move
     * to the side: each chunk of that would take a whole new row of chunks, as long as the band is.
     */
    void follow(double px, double pz) {
        if (Double.isNaN(lineX)) {
            lineX = px;
            lineZ = pz;
        }
        double side = -(lineX - px) * hz + (lineZ - pz) * hx;
        side = Math.max(-SLACK, Math.min(SLACK, side));
        lineX = px - hz * side;
        lineZ = pz + hx * side;
    }

    /** How far the band's middle is to the side of the player (chunks, positive: to the right of the course). */
    double side(double px, double pz) {
        return Double.isNaN(lineX) ? 0 : -(lineX - px) * hz + (lineZ - pz) * hx;
    }

    /** The chunk the band starts from. */
    int baseX() {
        return (int) Math.floor(lineX);
    }

    int baseZ() {
        return (int) Math.floor(lineZ);
    }

    int size() {
        return cells.length;
    }

    /** How many chunks of the band, from the first one on, are at most so far ahead (chunks). */
    int until(double ahead) {
        int lo = 0, hi = cells.length;
        while (lo < hi) {
            int mid = lo + hi >>> 1;
            if ((cells[mid] >>> 32) / 1024.0 - 1 <= ahead) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    /** Chunk i of the band, as an offset from the one it starts from. */
    int dx(int i) {
        return (int) (cells[i] >>> 16 & 0xFFFF) - 32768;
    }

    int dz(int i) {
        return (int) (cells[i] & 0xFFFF) - 32768;
    }

    /** How far ahead of the player chunk i is (chunks). */
    int ahead(int i) {
        return Math.max(0, (int) ((cells[i] >>> 32) / 1024) - 1);
    }

    int length() {
        return length;
    }
}

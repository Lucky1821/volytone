package dev.volytone.brain.route;

import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.CancellationException;

/**
 * A rough map of the Nether far around the way to the goal, and how far the goal is from every place of it.
 * <p>
 * The full prediction of a chunk takes some 20 ms, so it is only made along a narrow band: beyond that the long route knew
 * nothing, counted it as open and went sideways into dead ends on a bet. This map asks the game's density function only (no
 * carvers, no surface, no features) at the middle of every 4x8x4 cell: about 1.7 microseconds a point, 0.4 ms a chunk, and
 * right at 94% of the points (where it says open, 95% are). Cells of 8x8x8 blocks are open in so many of their four
 * columns; a Dijkstra from the goal over them gives a cost to the goal from everywhere in the map, which the long route uses
 * where its own known terrain ends.
 * <p>
 * Not all four points are asked everywhere ({@link #ADAPT}): one per cell first, then the other three only where a cell
 * or one of its neighbours says otherwise. 2.56 points a cell instead of 4, and 0.05% of the cells come out otherwise.
 * <p>
 * A new map takes over from the last one what they share ({@link #build(Density, FarMap)}): the terrain there is the same.
 * <p>
 * Built once for a goal, on any thread; read by any thread once {@link #ready}.
 */
public final class FarMap {
    /** The game's density at a block: above 0 rock, else open (lava under y 32). */
    public interface Density {
        double at(int x, int y, int z);
    }

    // cells y 32..119: below 32 only rock and the lava sea (0 open blocks in 6000 chunks), above 120 the roof
    static final int C = 8, NY = 16, Y_MIN = 32 / 8, Y_MAX = 14;
    /** How far behind the player the map reaches: the long route looks back as far (RoutePlanner BACK). */
    static final double BEHIND = 420;
    /**
     * Where known terrain ends outside the map, the straight distance to the goal times this: the map's costs, with their
     * detours, are about 1.1 times the straight distance, and a way out of the map must never look cheaper than one in it.
     */
    public static final double OUTSIDE = 1.6;
    /** Points asked per cell: 4 (one per column of 4x4), 2 or 1 (the middle). */
    public static int SAMPLES = 4;
    /**
     * With four points a cell: first one point in every cell, then the other three only in cells where the rock's edge may
     * pass: a cell whose neighbours (6: the faces, 10: the 8 around and up and down, 26: all) all say the same as its own
     * point, and whose point is further than {@link #ADAPT_MARGIN} from 0, is taken as all rock or all open. 0: always all four.
     */
    public static int ADAPT = 0;
    public static double ADAPT_MARGIN = 0;
    /** Ask all four anyway and count, for each of {@link #CHECK_HOOD} x {@link #CHECK_MARGIN}, what one point would get wrong. */
    public static boolean ADAPT_CHECK = false;
    static final int[] CHECK_HOOD = {6, 10, 26};
    static final double[] CHECK_MARGIN = {0, 0.01, 0.02, 0.04, 0.08};
    static final int CHECKS = CHECK_HOOD.length * CHECK_MARGIN.length;
    /** What a block costs in a cell with so many of its four columns open (0: rock, as far as this map knows). */
    static double[] MUL = {14, 2.4, 1.5, 1.15, 1};
    /** ... below y 32: the lava sea. */
    static double LAVA = 30;

    final int ox, oz, nx, nz;
    final double gx, gz;
    final byte[] open;
    private final float[] dist;
    private volatile boolean ready;
    public long sampleNanos, solveNanos;
    public int samples, cells;
    /** Cells taken over from the map before. */
    public int kept;
    /** {@link #ADAPT}: the cells whose first point is rock, for the next map; and how the cells were asked. */
    private final BitSet firstRock = new BitSet();
    private final String how;
    /** {@link #ADAPT_CHECK}: per way, the cells one point would decide, those where its count is not the four's, by how much, and those open taken for rock. */
    public final long[] checkSkip = new long[CHECKS], checkWrong = new long[CHECKS], checkOff = new long[CHECKS], checkLost = new long[CHECKS];
    public long openCells;

    /**
     * @param fromX the player now, toX the goal; the map covers the way between them (and past the goal, if it is nearer than
     *              length) up to half to each side
     */
    public FarMap(double fromX, double fromZ, double toX, double toZ, double length, double half) {
        double dx = toX - fromX, dz = toZ - fromZ, len = Math.hypot(dx, dz);
        double ux = len > 1e-6 ? dx / len : 1, uz = len > 1e-6 ? dz / len : 0, along = Math.min(len, length);
        double ex = fromX + ux * along, ez = fromZ + uz * along, bx = fromX - ux * BEHIND, bz = fromZ - uz * BEHIND;
        double minX = Math.min(bx, ex) - half - 64, maxX = Math.max(bx, ex) + half + 64;
        double minZ = Math.min(bz, ez) - half - 64, maxZ = Math.max(bz, ez) + half + 64;
        ox = (int) Math.floor(minX / C) * C;
        oz = (int) Math.floor(minZ / C) * C;
        nx = (int) Math.ceil((maxX - ox) / C);
        nz = (int) Math.ceil((maxZ - oz) / C);
        gx = toX;
        gz = toZ;
        open = new byte[nx * nz * NY];
        dist = new float[nx * nz * NY];
        this.fx = fromX;
        this.fz = fromZ;
        this.ux = ux;
        this.uz = uz;
        this.along = along;
        this.half = half;
        how = SAMPLES + " " + ADAPT + " " + ADAPT_MARGIN;
        Arrays.fill(open, (byte) -1); // -1: outside the corridor, never a way
    }

    private final double fx, fz, ux, uz, along, half;

    /** Only what the next map takes over from this one ({@link #build(Density, FarMap)}), without the costs: a fifth of the memory. */
    private FarMap(FarMap m) {
        ox = m.ox;
        oz = m.oz;
        nx = m.nx;
        nz = m.nz;
        gx = m.gx;
        gz = m.gz;
        open = m.open;
        dist = null;
        fx = m.fx;
        fz = m.fz;
        ux = m.ux;
        uz = m.uz;
        along = m.along;
        half = m.half;
        firstRock.or(m.firstRock);
        ready = m.ready;
        how = m.how;
        cells = m.cells;
    }

    /** How many columns of cells of this map, not made yet, the other one has. */
    int shares(FarMap old) {
        int n = 0;
        for (int i = 0; i < nx; i++) for (int j = 0; j < nz; j++) if (inCorridor(i, j) && old.has(i + (ox - old.ox) / C, j + (oz - old.oz) / C)) n++;
        return n;
    }

    FarMap terrainOnly() {
        return dist == null ? this : new FarMap(this);
    }

    private int idx(int i, int j, int y) {
        return (i * nz + j) * NY + y;
    }

    private boolean inCorridor(int i, int j) {
        double cx = ox + i * C + C / 2.0 - fx, cz = oz + j * C + C / 2.0 - fz, a = cx * ux + cz * uz, s = Math.abs(-cx * uz + cz * ux);
        return !(a < -BEHIND || a > along + 64 || s > half + 8);
    }

    public FarMap build(Density d) {
        return build(d, null);
    }

    /**
     * Ask the density for every cell of the corridor, then work out the costs. Takes seconds: not on the game's thread.
     *
     * @param old a map of the same density, or null: what both cover is copied from it, and comes out as if it had been asked again
     * @throws CancellationException when the thread is interrupted: nobody needs the map any more
     */
    public FarMap build(Density d, FarMap old) {
        long t0 = System.nanoTime();
        if (old != null && (!old.ready || ADAPT_CHECK || !old.how.equals(how))) old = null;
        if (SAMPLES >= 4 && (ADAPT > 0 || ADAPT_CHECK)) sampleAdaptive(d, old);
        else {
            for (int i = 0; i < nx; i++) {
                stopIfInterrupted();
                for (int j = 0; j < nz; j++) {
                    if (!inCorridor(i, j)) continue;
                    if (old != null && old.has(i + (ox - old.ox) / C, j + (oz - old.oz) / C)) {
                        keep(old, i, j);
                        continue;
                    }
                    for (int y = Y_MIN; y <= Y_MAX; y++) {
                        int n = 0;
                        cells++;
                        if (SAMPLES >= 4) {
                            for (int q = 0; q < 4; q++) if (d.at(ox + i * C + (q & 1) * 4 + 2, y * C + 4, oz + j * C + (q >> 1) * 4 + 2) <= 0) n++;
                            samples += 4;
                        }
                        else if (SAMPLES == 2) {
                            for (int q = 0; q < 4; q += 3) if (d.at(ox + i * C + (q & 1) * 4 + 2, y * C + 4, oz + j * C + (q >> 1) * 4 + 2) <= 0) n += 2;
                            samples += 2;
                        }
                        else {
                            if (d.at(ox + i * C + 4, y * C + 4, oz + j * C + 4) <= 0) n = 4;
                            samples++;
                        }
                        open[idx(i, j, y)] = (byte) n;
                    }
                }
            }
        }
        long t1 = System.nanoTime();
        solve();
        sampleNanos = t1 - t0;
        solveNanos = System.nanoTime() - t1;
        ready = true;
        return this;
    }

    /** {@link #ADAPT}: one point in every cell first (the first of its four), then the other three where they are needed. */
    private void sampleAdaptive(Density d, FarMap old) {
        for (int i = 0; i < nx; i++) {
            for (int j = 0; j < nz; j++) if (inCorridor(i, j)) Arrays.fill(open, idx(i, j, Y_MIN), idx(i, j, Y_MAX) + 1, (byte) 0);
        }
        float[] first = new float[open.length];
        boolean[] kept = new boolean[nx * nz];
        for (int i = 0; i < nx; i++) {
            stopIfInterrupted();
            for (int j = 0; j < nz; j++) {
                if (!has(i, j)) continue;
                if (old != null && sameAround(old, i, j)) {
                    kept[i * nz + j] = true;
                    keep(old, i, j);
                    for (int y = Y_MIN; y <= Y_MAX; y++) first[idx(i, j, y)] = firstRock.get(idx(i, j, y)) ? 1 : -1; // (the cells around only ask for the sign)
                    continue;
                }
                for (int y = Y_MIN; y <= Y_MAX; y++) {
                    int k = idx(i, j, y);
                    double v = d.at(ox + i * C + 2, y * C + 4, oz + j * C + 2);
                    float f = (float) v;
                    if (v > 0 && f <= 0) f = Float.MIN_VALUE; // (keep the sign)
                    first[k] = f;
                    if (f > 0) firstRock.set(k);
                    samples++;
                    cells++;
                }
            }
        }
        boolean[] agree = new boolean[CHECK_HOOD.length];
        for (int i = 0; i < nx; i++) {
            stopIfInterrupted();
            for (int j = 0; j < nz; j++) {
                if (!has(i, j) || kept[i * nz + j]) continue;
                for (int y = Y_MIN; y <= Y_MAX; y++) {
                    int k = idx(i, j, y);
                    float f = first[k];
                    boolean rock = f > 0;
                    int n;
                    if (!ADAPT_CHECK && Math.abs(f) > ADAPT_MARGIN && agrees(first, i, j, y, rock, ADAPT)) n = rock ? 0 : 4;
                    else {
                        n = rock ? 0 : 1;
                        int bx = ox + i * C + 2, by = y * C + 4, bz = oz + j * C + 2;
                        for (int q = 1; q < 4; q++) if (d.at(bx + (q & 1) * 4, by, bz + (q >> 1) * 4) <= 0) n++;
                        samples += 3;
                        if (ADAPT_CHECK) {
                            for (int h = 0; h < CHECK_HOOD.length; h++) agree[h] = agrees(first, i, j, y, rock, CHECK_HOOD[h]);
                            check(f, n, agree);
                        }
                    }
                    open[k] = (byte) n;
                }
            }
        }
    }

    /** Is this column of cells in the map? */
    private boolean has(int i, int j) {
        return i >= 0 && j >= 0 && i < nx && j < nz && open[idx(i, j, Y_MIN)] >= 0;
    }

    /**
     * Does the old map have this column, and the same ones around it? What a cell comes out as depends on the cells around it:
     * at the edge of either map it is asked again.
     */
    private boolean sameAround(FarMap old, int i, int j) {
        int oi = i + (ox - old.ox) / C, oj = j + (oz - old.oz) / C;
        if (!old.has(oi, oj)) return false;
        for (int di = -1; di <= 1; di++) {
            for (int dj = -1; dj <= 1; dj++) if (has(i + di, j + dj) != old.has(oi + di, oj + dj)) return false;
        }
        return true;
    }

    /** Take a column of cells over from the old map. */
    private void keep(FarMap old, int i, int j) {
        int oi = i + (ox - old.ox) / C, oj = j + (oz - old.oz) / C;
        for (int y = Y_MIN; y <= Y_MAX; y++) {
            int k = idx(i, j, y), ok = old.idx(oi, oj, y);
            open[k] = old.open[ok];
            if (old.firstRock.get(ok)) firstRock.set(k);
            cells++;
            kept++;
        }
    }

    private static void stopIfInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("interrupted");
    }

    /** Do the cells around (6, 10 or 26 of them, those in the map) say the same as this one? */
    private boolean agrees(float[] first, int i, int j, int y, boolean rock, int hood) {
        for (int di = -1; di <= 1; di++) {
            for (int dj = -1; dj <= 1; dj++) {
                for (int dy = -1; dy <= 1; dy++) {
                    int nonZero = (di != 0 ? 1 : 0) + (dj != 0 ? 1 : 0) + (dy != 0 ? 1 : 0);
                    if (nonZero == 0) continue;
                    if (hood <= 6 ? nonZero != 1 : hood <= 10 && dy != 0 && nonZero != 1) continue;
                    int ni = i + di, nj = j + dj, ny = y + dy;
                    if (ni < 0 || nj < 0 || ni >= nx || nj >= nz || ny < Y_MIN || ny > Y_MAX) continue;
                    int nk = idx(ni, nj, ny);
                    if (open[nk] < 0) continue;
                    if ((first[nk] > 0) != rock) return false;
                }
            }
        }
        return true;
    }

    private void check(float first, int n, boolean[] agree) {
        int guess = first > 0 ? 0 : 4;
        if (n > 0) openCells++;
        for (int h = 0; h < CHECK_HOOD.length; h++) {
            if (!agree[h]) continue;
            for (int m = 0; m < CHECK_MARGIN.length; m++) {
                if (Math.abs(first) <= CHECK_MARGIN[m]) continue;
                int t = h * CHECK_MARGIN.length + m;
                checkSkip[t]++;
                if (n != guess) {
                    checkWrong[t]++;
                    checkOff[t] += Math.abs(n - guess);
                    if (guess == 0) checkLost[t]++; // open columns taken for rock
                }
            }
        }
    }

    /** {@link #ADAPT_CHECK}: "hood/margin: cells one point decides %, wrong %, columns off per wrong cell, open cells taken for rock %". */
    public String checkReport() {
        StringBuilder b = new StringBuilder();
        for (int t = 0; t < CHECKS; t++) {
            if (b.length() > 0) b.append(" | ");
            b.append(String.format(java.util.Locale.ROOT, "%d/%.2f: %.1f%% decided, %.2f%% wrong, %.2f off, %.2f%% lost", CHECK_HOOD[t / CHECK_MARGIN.length],
                CHECK_MARGIN[t % CHECK_MARGIN.length], 100.0 * checkSkip[t] / Math.max(1, cells), 100.0 * checkWrong[t] / Math.max(1, cells),
                checkOff[t] / (double) Math.max(1, checkWrong[t]), 100.0 * checkLost[t] / Math.max(1, openCells)));
        }
        return b.toString();
    }

    private double mul(int k, int y) {
        if (y * C + C <= 32) return LAVA;
        return MUL[k];
    }

    /** Dijkstra from the goal (or, when it is beyond the map, from the far end at the straight distance to it). */
    private void solve() {
        Arrays.fill(dist, Float.POSITIVE_INFINITY);
        // a bucket queue: costs in quarter blocks
        Bucket b = new Bucket();
        int gi = (int) Math.floor((gx - ox) / C), gj = (int) Math.floor((gz - oz) / C);
        // (next to a cell of the corridor, not just within nx x nz: that goes on for hundreds of blocks past the corridor's end,
        // and with a goal in there no cell got a cost at all)
        boolean goalIn = false;
        if (gi >= 0 && gj >= 0 && gi < nx && gj < nz) {
            for (int i = gi - 1; i <= gi + 1; i++) {
                for (int j = gj - 1; j <= gj + 1; j++) goalIn |= has(i, j);
            }
        }
        for (int i = 0; i < nx; i++) {
            for (int j = 0; j < nz; j++) {
                for (int y = Y_MIN; y <= Y_MAX; y++) {
                    int k = idx(i, j, y);
                    if (open[k] < 0) continue;
                    double cx = ox + i * C + C / 2.0, cz = oz + j * C + C / 2.0, a = (cx - fx) * ux + (cz - fz) * uz;
                    double seed;
                    if (goalIn) {
                        if (Math.abs(i - gi) > 1 || Math.abs(j - gj) > 1) continue;
                        seed = Math.hypot(cx - gx, cz - gz) * mul(open[k], y);
                    }
                    else {
                        if (a < along - 24) continue;
                        seed = Math.hypot(cx - gx, cz - gz);
                    }
                    float f = (float) seed;
                    if (f < dist[k]) {
                        dist[k] = f;
                        b.push(f, k);
                    }
                }
            }
        }
        int n = 0;
        for (int k; (k = b.pop()) >= 0; ) {
            if ((++n & 4095) == 0) stopIfInterrupted();
            float d = dist[k];
            if (b.lastCost > d) continue; // (stale)
            int y = k % NY, ij = k / NY, i = ij / nz, j = ij % nz;
            double m = mul(open[k], y);
            for (int di = -1; di <= 1; di++) {
                for (int dj = -1; dj <= 1; dj++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        if (di == 0 && dj == 0 && dy == 0) continue;
                        if (dy != 0 && (di != 0 || dj != 0)) continue; // up and down only straight
                        int ni = i + di, nj = j + dj, ny = y + dy;
                        if (ni < 0 || nj < 0 || ni >= nx || nj >= nz || ny < Y_MIN || ny > Y_MAX) continue;
                        int nk = idx(ni, nj, ny);
                        if (open[nk] < 0) continue;
                        double step = C * (di != 0 && dj != 0 ? Math.sqrt(2) : 1);
                        // (compared as stored: a double just under a float rounded up came back in again and again, and on
                        // even ground the queue grew without end)
                        float nd = (float) (d + step * (m + mul(open[nk], ny)) / 2);
                        if (nd < dist[nk]) {
                            dist[nk] = nd;
                            b.push(nd, nk);
                        }
                    }
                }
            }
        }
    }

    public boolean ready() {
        return ready;
    }

    /** Blocks of way (counted at the cost of open cave) from here to the goal; NaN outside the map. */
    public double toGoal(double x, double y, double z) {
        if (!ready) return Double.NaN;
        int i = (int) Math.floor((x - ox) / C), j = (int) Math.floor((z - oz) / C), yy = (int) Math.floor(y / C);
        if (i < 0 || j < 0 || i >= nx || j >= nz) return Double.NaN;
        yy = Math.max(Y_MIN, Math.min(Y_MAX, yy));
        // the cell itself, or the best of the ones just around it (the map is rough)
        double best = Double.POSITIVE_INFINITY;
        for (int dy = -1; dy <= 1; dy++) {
            int ny = yy + dy;
            if (ny < Y_MIN || ny > Y_MAX) continue;
            double d = dist[idx(i, j, ny)] + (dy == 0 ? 0 : C); // (a cell above or below: one cell of climbing more)
            if (d < best) best = d;
        }
        return best == Double.POSITIVE_INFINITY ? Double.NaN : best;
    }

    /** Open cells in so many of 4 columns: for tests and drawing. -1 outside. */
    int open(double x, double y, double z) {
        int i = (int) Math.floor((x - ox) / C), j = (int) Math.floor((z - oz) / C), yy = (int) Math.floor(y / C);
        if (i < 0 || j < 0 || i >= nx || j >= nz || yy < 0 || yy >= NY) return -1;
        return open[idx(i, j, yy)];
    }

    /** A priority queue of ints by cost: a binary heap over two arrays. */
    private static final class Bucket {
        private double[] cost = new double[1 << 16];
        private int[] node = new int[1 << 16];
        private int size;
        double lastCost;

        void push(double c, int n) {
            if (size == cost.length) {
                cost = Arrays.copyOf(cost, size * 2);
                node = Arrays.copyOf(node, size * 2);
            }
            int i = size++;
            while (i > 0) {
                int p = (i - 1) >> 1;
                if (cost[p] <= c) break;
                cost[i] = cost[p];
                node[i] = node[p];
                i = p;
            }
            cost[i] = c;
            node[i] = n;
        }

        int pop() {
            if (size == 0) return -1;
            int top = node[0];
            lastCost = cost[0];
            double c = cost[--size];
            int n = node[size], i = 0;
            while (true) {
                int l = 2 * i + 1;
                if (l >= size) break;
                int r = l + 1, m = r < size && cost[r] < cost[l] ? r : l;
                if (cost[m] >= c) break;
                cost[i] = cost[m];
                node[i] = node[m];
                i = m;
            }
            cost[i] = c;
            node[i] = n;
            return top;
        }
    }
}

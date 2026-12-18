package dev.volytone.brain.route;

import dev.volytone.brain.terrain.PredictedChunk;

/**
 * One Nether chunk as the long route sees it: cut into cells of 4 x 4 x 4 blocks, and each cell into the parts of open air
 * that hang together in it. A part is a node of the long route's graph.
 * <p>
 * Nothing is rounded off as far as getting through goes: a part knows exactly which blocks belong to it (one bit each), and
 * two parts in neighbouring cells are joined only where those blocks really meet. So a way the long route finds can be
 * flown, and a hole that is closed stays closed. Only the cost is an estimate: what a block of flight costs at the roomiest
 * place of the part, by the same rules as the block by block search (walls, floor, ceiling, lava).
 * <p>
 * Works on 22 x 22 columns: the chunk and 3 blocks of its neighbours, a row of x per int, so that looking 1, 2 and 3 blocks
 * around is a matter of shifting rows.
 */
final class RouteChunk {
    static final int CELLS = 4 * 4 * 32;
    private static final int H = PredictedChunk.HEIGHT, PAD = 3, W = 16 + 2 * PAD, ALL = (1 << W) - 1;

    // a cell's blocks in a long: bit = dy << 4 | dz << 2 | dx
    static final long X_LO = 0x1111111111111111L, X_HI = X_LO << 3;
    static final long Z_LO = 0x000F000F000F000FL, Z_HI = Z_LO << 12;

    /** What a block costs on top of its length, next to walls and over the floor. The same numbers as FlightPathfinder's. */
    record Costs(double wall, int floorClearance, double floorWeight, double ceilingWeight, double floorTouch, double lava, double tight) {
        /** What it costs to go from one part to another one through so many places side by side (feet positions). */
        double squeeze(int places) {
            return places <= 2 ? tight : places <= 4 ? tight / 2 : 0;
        }
    }

    final int cx, cz;
    /** Parts of cell c: first[c] up to first[c + 1]. c = y / 4 << 4 | z / 4 << 2 | x / 4. */
    final short[] first = new short[CELLS + 1];
    /** Which of the cell's blocks (feet position, head free too) belong to the part. */
    final long[] mask;
    /** The cell a part is in. */
    final short[] cellOf;
    /** Extra cost of every block flown through it, at its roomiest place. */
    final float[] extra;
    /** That place: x and z in the chunk, y (middle of the block). */
    final float[] px, py, pz;

    private RouteChunk(int cx, int cz, int parts) {
        this.cx = cx;
        this.cz = cz;
        mask = new long[parts];
        cellOf = new short[parts];
        extra = new float[parts];
        px = new float[parts];
        py = new float[parts];
        pz = new float[parts];
    }

    int parts() {
        return mask.length;
    }

    static int cell(int x, int y, int z) {
        return y >> 2 << 4 | z >> 2 << 2 | x >> 2;
    }

    static long bit(int x, int y, int z) {
        return 1L << ((y & 3) << 4 | (z & 3) << 2 | x & 3);
    }

    /** The part this feet block belongs to (chunk coordinates), -1 when it isn't open. */
    int partAt(int x, int y, int z) {
        if (y < 0 || y >= H) return -1;
        int c = cell(x, y, z);
        long b = bit(x, y, z);
        for (int p = first[c]; p < first[c + 1]; p++) if ((mask[p] & b) != 0) return p;
        return -1;
    }

    /** Room to work in: one per thread, big enough to keep. */
    static final class Scratch {
        final int[] blocked = new int[H * W], lava = new int[H * W];
        final int[] d1 = new int[H * W], d2 = new int[H * W], d3 = new int[H * W], dl = new int[H * W];
        final int[] open = new int[H * W], near1 = new int[H * W], near2 = new int[H * W], near3 = new int[H * W], hot = new int[H * W];
        long[] mask = new long[4096];
        float[] extra = new float[4096], px = new float[4096], py = new float[4096], pz = new float[4096];
    }

    /** @param around the chunk (index 4) and its neighbours, [(dx + 1) * 3 + dz + 1]; null where nothing is known (taken as open) */
    static RouteChunk of(PredictedChunk[] around, Costs k, Scratch s) {
        PredictedChunk me = around[4];
        load(around, s.blocked, s.lava);
        dilate(s.blocked, s.d1);
        dilate(s.d1, s.d2);
        dilate(s.d2, s.d3);
        dilate(s.lava, s.dl);
        for (int y = 0; y < H; y++) {
            for (int z = PAD; z < PAD + 16; z++) {
                int i = y * W + z;
                s.open[i] = ~(s.blocked[i] | (y + 1 < H ? s.blocked[i + W] : ALL)) & ALL;
                s.near1[i] = column(s.d1, y, z, 1);
                s.near2[i] = column(s.d2, y, z, 2);
                s.near3[i] = column(s.d3, y, z, 3);
                // next to the feet or the head, over the head, up to 3 under the feet
                int h = 0;
                for (int dy = -1; dy <= 2; dy++) if (y + dy >= 0 && y + dy < H) h |= s.dl[i + dy * W];
                for (int dy = -3; dy <= -2; dy++) if (y + dy >= 0) h |= s.lava[i + dy * W];
                s.hot[i] = h;
            }
        }

        short[] first = new short[CELLS + 1];
        int n = 0;
        for (int c = 0; c < CELLS; c++) {
            first[c] = (short) n;
            int x = (c & 3) << 2, z = (c >> 2 & 3) << 2, y = c >> 4 << 2;
            long open = block(s.open, x, y, z);
            if (open == 0) continue;
            long n1 = block(s.near1, x, y, z), n2 = n1 | block(s.near2, x, y, z), n3 = n2 | block(s.near3, x, y, z), hot = block(s.hot, x, y, z);
            while (open != 0) {
                long part = open == -1L ? -1L : grow(open & -open, open);
                open &= ~part;
                if (n >= s.mask.length) break; // thousands of separate holes in one chunk: not terrain
                // the roomiest blocks of the part: where a route through it would go
                long cool = part & ~hot, core;
                double wall;
                if ((core = cool & ~n3) != 0) wall = 0;
                else if ((core = cool & ~n2) != 0) wall = 0.5;
                else if ((core = cool & ~n1) != 0) wall = 1.5;
                else {
                    core = cool != 0 ? cool : part;
                    wall = -1; // touching something: count it at the place chosen below
                }
                s.mask[n] = part;
                place(s, n, core, x, y, z, wall, cool == 0, k);
                n++;
            }
        }
        first[CELLS] = (short) n;

        RouteChunk r = new RouteChunk(me.chunkX, me.chunkZ, n);
        System.arraycopy(first, 0, r.first, 0, first.length);
        System.arraycopy(s.mask, 0, r.mask, 0, n);
        for (int c = 0; c < CELLS; c++) for (int p = first[c]; p < first[c + 1]; p++) r.cellOf[p] = (short) c;
        System.arraycopy(s.extra, 0, r.extra, 0, n);
        System.arraycopy(s.px, 0, r.px, 0, n);
        System.arraycopy(s.py, 0, r.py, 0, n);
        System.arraycopy(s.pz, 0, r.pz, 0, n);
        return r;
    }

    /** Choose the middle of the core, and say what a block costs there. */
    private static void place(Scratch s, int n, long core, int x, int y, int z, double wall, boolean hot, Costs k) {
        int bx = 1, by = 1, bz = 1;
        if (core != -1L) {
            double mx = 0, my = 0, mz = 0;
            for (long m = core; m != 0; m &= m - 1) {
                int b = Long.numberOfTrailingZeros(m);
                mx += b & 3;
                mz += b >> 2 & 3;
                my += b >> 4;
            }
            int count = Long.bitCount(core);
            mx /= count;
            my /= count;
            mz /= count;
            double best = Double.MAX_VALUE;
            for (long m = core; m != 0; m &= m - 1) {
                int b = Long.numberOfTrailingZeros(m);
                double dx = (b & 3) - mx, dy = (b >> 4) - my, dz = (b >> 2 & 3) - mz, d = dx * dx + dy * dy + dz * dz;
                if (d < best) {
                    best = d;
                    bx = b & 3;
                    by = b >> 4;
                    bz = b >> 2 & 3;
                }
            }
        }
        int fx = x + bx, fy = y + by, fz = z + bz;
        double tight = 0;
        if (wall < 0) {
            wall = 1.5;
            if (k.tight > 0) tight = k.tight * tight(s, fx, fy, fz);
            for (int dy = 0; dy <= 1; dy++) {
                if (blocked(s, fx + 1, fy + dy, fz)) wall++;
                if (blocked(s, fx - 1, fy + dy, fz)) wall++;
                if (blocked(s, fx, fy + dy, fz + 1)) wall++;
                if (blocked(s, fx, fy + dy, fz - 1)) wall++;
            }
            if (blocked(s, fx, fy - 1, fz)) wall++;
            if (blocked(s, fx, fy + 2, fz)) wall++;
        }
        int below = 0, above = 0;
        while (below < k.floorClearance && !blocked(s, fx, fy - 1 - below, fz)) below++;
        while (above < 4 && !blocked(s, fx, fy + 2 + above, fz)) above++;
        double height = k.floorWeight * (k.floorClearance - below) + k.ceilingWeight * (4 - above) + (below == 0 ? k.floorTouch : below == 1 ? k.floorTouch / 3 : 0);
        s.extra[n] = (float) (k.wall * (wall + height) + (hot ? k.lava : 0) + tight);
        // the whole cell open: its very middle, otherwise the middle of the block
        s.px[n] = core == -1L ? x + 2 : fx + 0.5f;
        s.py[n] = core == -1L ? y + 2 : fy + 0.5f;
        s.pz[n] = core == -1L ? z + 2 : fz + 0.5f;
    }

    /** As FlightPathfinder's: 1 = one block wide or only just high enough, 0.5 = a block more, 0 = wider than that. */
    private static double tight(Scratch s, int x, int y, int z) {
        int least = 3;
        for (int dy = 0; dy <= 1; dy++) {
            for (int a = 0; a < 2; a++) {
                int w = 1, dx = 1 - a, dz = a;
                for (int side = -1; side <= 1; side += 2) for (int i = 1; i <= 2 && !blocked(s, x + side * i * dx, y + dy, z + side * i * dz); i++) w++;
                least = Math.min(least, w);
            }
        }
        int h = 1;
        if (!blocked(s, x, y - 1, z)) h += blocked(s, x, y - 2, z) ? 1 : 2;
        if (!blocked(s, x, y + 2, z)) h += blocked(s, x, y + 3, z) ? 1 : 2;
        return (3 - Math.min(least, h)) * 0.5;
    }

    private static boolean blocked(Scratch s, int x, int y, int z) {
        return y < 0 || y >= H || (s.blocked[y * W + z + PAD] >>> (x + PAD) & 1) != 0;
    }

    /** The 64 bits of a cell out of rows of x. */
    private static long block(int[] rows, int x, int y, int z) {
        long m = 0;
        int at = y * W + z + PAD, sh = x + PAD;
        for (int dy = 0; dy < 4; dy++, at += W) {
            m |= (long) (rows[at] >>> sh & 15 | (rows[at + 1] >>> sh & 15) << 4 | (rows[at + 2] >>> sh & 15) << 8 | (rows[at + 3] >>> sh & 15) << 12) << (dy << 4);
        }
        return m;
    }

    /** Everything of open that hangs together with seed (face to face, like the moves of the block by block search). */
    static long grow(long seed, long open) {
        long f = seed;
        while (true) {
            long g = (f | (f & ~X_HI) << 1 | (f & ~X_LO) >>> 1 | (f & ~Z_HI) << 4 | (f & ~Z_LO) >>> 4 | f << 16 | f >>> 16) & open;
            if (g == f) return f;
            f = g;
        }
    }

    /** Rows of x for the chunk and 3 blocks around it: solid or lava, and lava alone. */
    private static void load(PredictedChunk[] around, int[] blocked, int[] lava) {
        for (int z = -PAD; z < 16 + PAD; z++) {
            int dz = z < 0 ? 0 : z > 15 ? 2 : 1, lz = z & 15;
            PredictedChunk west = around[dz], mid = around[3 + dz], east = around[6 + dz];
            int fall = 0;
            for (int y = H - 1; y >= 0; y--) {
                int solid = 0, hot = 0;
                if (west != null) {
                    solid |= west.solidRow(y, lz) >>> 16 - PAD;
                    hot |= west.lavaRow(y, lz) >>> 16 - PAD;
                }
                if (mid != null) {
                    solid |= mid.solidRow(y, lz) << PAD;
                    hot |= mid.lavaRow(y, lz) << PAD;
                }
                if (east != null) {
                    solid |= (east.solidRow(y, lz) & (1 << PAD) - 1) << 16 + PAD;
                    hot |= (east.lavaRow(y, lz) & (1 << PAD) - 1) << 16 + PAD;
                }
                if (y == 0 || y == H - 1) solid = ALL; // bedrock, whatever the seed
                // lava with nothing under it is on its way down: everything below it, down to the first block, is as good as lava
                fall = (fall | hot) & ~solid;
                int i = y * W + z + PAD;
                blocked[i] = solid | fall;
                lava[i] = hot;
            }
        }
    }

    /** One block further out on all 8 sides, layer by layer. */
    private static void dilate(int[] in, int[] out) {
        for (int y = 0; y < H; y++) {
            int b = y * W, before = 0, here = sides(in[b]);
            for (int z = 0; z < W; z++) {
                int after = z + 1 < W ? sides(in[b + z + 1]) : 0;
                out[b + z] = before | here | after;
                before = here;
                here = after;
            }
        }
    }

    private static int sides(int row) {
        return row | row << 1 | row >>> 1;
    }

    /** Is there something within r blocks above the head or under the feet (rows already spread r blocks sideways)? */
    private static int column(int[] spread, int y, int z, int r) {
        if (y - r < 0 || y + 1 + r >= H) return ALL;
        int m = 0;
        for (int i = (y - r) * W + z, to = (y + 1 + r) * W + z; i <= to; i += W) m |= spread[i];
        return m;
    }
}

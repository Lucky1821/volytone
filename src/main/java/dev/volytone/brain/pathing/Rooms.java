package dev.volytone.brain.pathing;

import java.util.Arrays;

/**
 * How much room there is around the glider. Worked out once for bricks of 8x8x8 blocks and remembered for a few seconds,
 * because {@link Pilot} asks thousands of times per tick, mostly about the same places.
 */
final class Rooms {
    /** Distances are exact up to here; anything further away counts as this. */
    static final double FAR = 3.2;

    /** Room for 256x128x256 blocks: more than a plan reaches, so that its two ends don't push each other out. */
    private static final int PAD = 4, FULL = 8 + 2 * PAD, SLOTS = 1 << 14;
    /** Distances are kept in bytes, in parts of a block. */
    private static final float UNIT = 1 / 32f;
    /** Lava this far above, with nothing in between, is on its way down. */
    private static final int FALL = 24;
    /** Squared distance from the middle of a block to a block so many blocks away along one axis. */
    private static final float[] AWAY = {0, 0.25f, 2.25f, 6.25f, 12.25f};
    private static final float NONE = 1e6f;
    /** The same for the nearest of the nine blocks whose bits are set (bit 4: the block itself). */
    private static final float[] NEAREST = new float[512];

    static {
        for (int m = 0; m < 512; m++) {
            NEAREST[m] = NONE;
            for (int i = 0; i < 9; i++) if ((m >> i & 1) != 0) NEAREST[m] = Math.min(NEAREST[m], AWAY[Math.abs(i - 4)]);
        }
    }

    private static final class Brick {
        int x, y, z, until;
        /** Worked out from these blocks (a hash of them), if it is. */
        boolean known;
        long blocks;
        /** From the middle of each block to the nearest shut one; half a block inside a shut one. By y, z, x. */
        final byte[] dist = new byte[512];
        /** Blocks that can't be flown through. */
        final long[] shut = new long[8];
    }

    private final Brick[] bricks = new Brick[SLOTS];
    /** Columns of bits: solid, lava, and lava with what is under it and will be soon. */
    private final int[] solid = new int[FULL * FULL], lava = new int[FULL * FULL], falls = new int[FULL * FULL];
    private final float[] a = new float[FULL * FULL * 8], b = new float[8 * FULL * 8];
    private Pilot.Space space;
    private Brick recent;
    private int now;
    private double lavaExtra;
    /** How long a brick stays good, in ticks, and how long when part of it isn't loaded yet. */
    int keep = 100, keepUnloaded = 20;
    /** Bricks worked out so far. */
    long made;

    /** Start of a tick. @param lavaExtra lava counts as this much nearer than it is */
    void tick(Pilot.Space space, double lavaExtra) {
        this.space = space;
        now++;
        recent = null;
        if (lavaExtra != this.lavaExtra) {
            clear();
            for (Brick k : bricks) if (k != null) k.known = false;
        }
        this.lavaExtra = lavaExtra;
    }

    /** Blocks have changed. */
    void clear() {
        for (Brick k : bricks) if (k != null) k.until = Integer.MIN_VALUE;
        recent = null;
    }

    /** This block has changed: so have the bricks within reach of it. */
    void forget(int x, int y, int z) {
        for (int bx = x - PAD >> 3; bx <= x + PAD >> 3; bx++) {
            for (int bz = z - PAD >> 3; bz <= z + PAD >> 3; bz++) {
                for (int by = y - PAD >> 3; by <= y + PAD >> 3; by++) {
                    Brick k = bricks[slot(bx, by, bz)];
                    if (k != null && k.x == bx && k.y == by && k.z == bz) k.until = Integer.MIN_VALUE;
                }
            }
        }
        recent = null;
    }

    /** A whole chunk has changed. */
    void forgetChunk(int cx, int cz) {
        for (int bx = (cx << 4) - PAD >> 3; bx <= (cx << 4) + 15 + PAD >> 3; bx++) {
            for (int bz = (cz << 4) - PAD >> 3; bz <= (cz << 4) + 15 + PAD >> 3; bz++) {
                for (int by = 0; by < 16; by++) {
                    Brick k = bricks[slot(bx, by, bz)];
                    if (k != null && k.x == bx && k.z == bz) k.until = Integer.MIN_VALUE;
                }
            }
        }
        recent = null;
    }

    private static int slot(int bx, int by, int bz) {
        return (bx & 31) << 9 | (bz & 31) << 4 | by & 15;
    }

    private Brick brick(int x, int y, int z) {
        int bx = x >> 3, by = y >> 3, bz = z >> 3;
        Brick k = recent;
        if (k != null && k.x == bx && k.y == by && k.z == bz) return k;
        int slot = slot(bx, by, bz);
        k = bricks[slot];
        if (k == null) bricks[slot] = k = new Brick();
        else if (k.x != bx || k.y != by || k.z != bz) k.known = false;
        else if (k.until >= now) return recent = k;
        k.x = bx;
        k.y = by;
        k.z = bz;
        make(k);
        return recent = k;
    }

    private void make(Brick k) {
        made++;
        int x0 = (k.x << 3) - PAD, y0 = (k.y << 3) - PAD, z0 = (k.z << 3) - PAD;
        boolean anySolid = false, anyLava = false;
        long blocks = 1;
        for (int x = 0; x < FULL; x++) {
            for (int z = 0; z < FULL; z++) {
                int bits = space.column(x0 + x, y0, z0 + z), s = bits & 0xFFFF, l = bits >>> 16;
                solid[x * FULL + z] = s;
                lava[x * FULL + z] = l;
                // lava flows down until something stops it: keep away from there, though nothing is in the way yet
                int f = falling(x0 + x, y0 + FULL, z0 + z, s | l) ? l | 1 << FULL : l;
                for (int y = FULL - 1; f != 0 && y >= 0; y--) if ((f >> y + 1 & 1) != 0 && (s >> y & 1) == 0) f |= 1 << y;
                f &= (1 << FULL) - 1;
                falls[x * FULL + z] = f;
                blocks = (blocks ^ s ^ (long) f << 16 ^ (long) l << 32) * 0x9E3779B97F4A7C15L;
                blocks ^= blocks >>> 29;
                anySolid |= s != 0;
                anyLava |= f != 0;
            }
        }
        boolean loaded = true;
        for (int x = x0 >> 4; x <= x0 + FULL - 1 >> 4; x++) for (int z = z0 >> 4; z <= z0 + FULL - 1 >> 4; z++) loaded &= space.loaded(x, z);
        // (not all of them made in one tick are due again in one tick)
        k.until = now + (loaded ? keep + (k.x * 7 + k.y * 11 + k.z * 13 & 31) : keepUnloaded);
        // looked at again, and nothing is different (nearly always, also when a chunk comes that was predicted): that was all
        if (k.known && k.blocks == blocks) return;
        k.known = true;
        k.blocks = blocks;
        Arrays.fill(k.dist, (byte) Math.round((FAR + 0.3) / UNIT));
        Arrays.fill(k.shut, 0);
        if (anySolid) measure(k, solid, solid, 0);
        if (anyLava) measure(k, falls, lava, (float) lavaExtra);
    }

    /** Does lava come down into this column from above? @param below what is in the 16 blocks under (x, y, z) */
    private boolean falling(int x, int y, int z, int below) {
        if ((below >> FULL - 1 & 1) != 0) return false;
        for (int up = 0; up < FALL; up++) {
            // a whole section without lava: only a lid in it would matter, and that only makes it safer
            if (!space.lavaIn(x, y + up, z)) {
                up += 15 - (y + up & 15);
                continue;
            }
            int what = space.at(x, y + up, z);
            if (what != Pilot.Space.OPEN) return what == Pilot.Space.LAVA;
        }
        return false;
    }

    /** Nearest set bit for the middle of every block of the brick, one axis after the other. @param shut the ones that are in the way */
    private void measure(Brick k, int[] bits, int[] shut, float nearer) {
        for (int x = 0; x < FULL; x++) {
            for (int z = 0; z < FULL; z++) {
                int m = bits[x * FULL + z], at = (x * FULL + z) * 8;
                for (int y = 0; y < 8; y++) a[at + y] = m == 0 ? NONE : NEAREST[m >> y & 511];
            }
        }
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < FULL; z++) {
                for (int y = 0; y < 8; y++) {
                    float best = NONE;
                    for (int d = 0; d < 9; d++) best = Math.min(best, a[((x + d) * FULL + z) * 8 + y] + AWAY[Math.abs(d - PAD)]);
                    b[(x * FULL + z) * 8 + y] = best;
                }
            }
        }
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) {
                for (int y = 0; y < 8; y++) {
                    float best = NONE;
                    for (int d = 0; d < 9; d++) best = Math.min(best, b[(x * FULL + z + d) * 8 + y] + AWAY[Math.abs(d - PAD)]);
                    boolean in = (bits[(x + PAD) * FULL + z + PAD] >> y + PAD & 1) != 0;
                    int v = Math.round(((in ? -0.5f : (float) Math.sqrt(best)) - nearer) / UNIT), at = y << 6 | z << 3 | x;
                    if (v < k.dist[at]) k.dist[at] = (byte) v;
                    if ((shut[(x + PAD) * FULL + z + PAD] >> y + PAD & 1) != 0) k.shut[y] |= 1L << (z << 3 | x);
                }
            }
        }
    }

    /** Between the distances at x and x + 1: mostly in the same brick, so that it is looked up once. */
    private double between(int x, int y, int z, double fx) {
        byte[] d = brick(x, y, z).dist;
        int at = (y & 7) << 6 | (z & 7) << 3 | x & 7, p = d[at], q = (x & 7) < 7 ? d[at + 1] : brick(x + 1, y, z).dist[at - 7];
        return p + (q - p) * fx;
    }

    boolean shut(int x, int y, int z) {
        return (brick(x, y, z).shut[y & 7] >> ((z & 7) << 3 | x & 7) & 1) != 0;
    }

    /** Room between the gliding hitbox (feet at x y z) and the nearest block, good to about a fifth of a block. No more than FAR; below 0 inside of something. */
    double around(double x, double y, double z) {
        double u = x - 0.5, v = y - 0.2, w = z - 0.5; // the hitbox's middle is at y + 0.3
        int ix = floor(u), iy = floor(v), iz = floor(w);
        double fx = u - ix, fy = v - iy, fz = w - iz;
        double a00, a10, a01, a11;
        if ((ix & 7) < 7 && (iy & 7) < 7 && (iz & 7) < 7) {
            byte[] d = brick(ix, iy, iz).dist;
            int at = (iy & 7) << 6 | (iz & 7) << 3 | ix & 7;
            a00 = d[at] + (d[at + 1] - d[at]) * fx;
            a01 = d[at + 8] + (d[at + 9] - d[at + 8]) * fx;
            a10 = d[at + 64] + (d[at + 65] - d[at + 64]) * fx;
            a11 = d[at + 72] + (d[at + 73] - d[at + 72]) * fx;
        }
        else {
            a00 = between(ix, iy, iz, fx);
            a01 = between(ix, iy, iz + 1, fx);
            a10 = between(ix, iy + 1, iz, fx);
            a11 = between(ix, iy + 1, iz + 1, fx);
        }
        double lo = a00 + (a01 - a00) * fz, hi = a10 + (a11 - a10) * fz;
        return (lo + (hi - lo) * fy) * UNIT - 0.3;
    }

    /** Is anything in the gliding hitbox (feet at x y z), made this much wider on every side? */
    boolean touches(double x, double y, double z, double pad) {
        int x2 = floor(x + 0.3 + pad), y2 = floor(y + 0.6 + pad), z2 = floor(z + 0.3 + pad);
        for (int bx = floor(x - 0.3 - pad); bx <= x2; bx++) {
            for (int bz = floor(z - 0.3 - pad); bz <= z2; bz++) {
                for (int by = floor(y - pad); by <= y2; by++) if (shut(bx, by, bz)) return true;
            }
        }
        return false;
    }

    static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}

package dev.volytone.brain.pathing;

import java.util.ArrayList;
import java.util.List;

/**
 * The parts of the native-pathfinder glue that need no Minecraft class, so they can be compiled and tested on their own:
 * how a chunk is laid out in the boolean[] the native library takes, a voxel ray walk, the long unpacking, and the
 * calibration that finds out the layout from the library itself instead of trusting memory.
 */
final class NativeGeometry {
    private NativeGeometry() {
    }

    /**
     * The array the library takes is 16 x 16 x 256 for a context of max height 128 (nether-pathfinder 1.6 refuses anything but
     * 16 * 16 * 256 or 16 * 16 * 384 elements, as its error message says). The Nether only uses y 0..127 of it ({@link #WORLD_Y});
     * the cells above are filled solid so the native side never routes over the roof.
     */
    static final int SIZE_X = 16, SIZE_Z = 16, SIZE_Y = 256, CELLS = SIZE_X * SIZE_Z * SIZE_Y;
    static final int WORLD_Y = 128;

    /**
     * Order of the three axes in the flat array, major to minor. {@code index = x * sx + z * sz + y * sy}.
     * X_Z_Y is x * 4096 + z * 256 + y; Y_Z_X is y * 256 + z * 16 + x.
     */
    enum Layout {
        X_Z_Y(0, 1, 2), X_Y_Z(0, 2, 1), Z_X_Y(1, 0, 2), Z_Y_X(1, 2, 0), Y_X_Z(2, 0, 1), Y_Z_X(2, 1, 0);

        final int sx, sz, sy;

        // axis ids: 0 = x, 1 = z, 2 = y
        Layout(int major, int middle, int minor) {
            int[] size = {SIZE_X, SIZE_Z, SIZE_Y};
            int[] stride = new int[3];
            stride[minor] = 1;
            stride[middle] = size[minor];
            stride[major] = size[middle] * size[minor];
            sx = stride[0];
            sz = stride[1];
            sy = stride[2];
        }

        int index(int x, int y, int z) {
            return x * sx + z * sz + y * sy;
        }
    }

    // ------------------------------------------------------------------------------------------------ ray walk

    /** 0 = free, anything else stops a ray (the caller's own codes: blocked, unknown ...). */
    interface Classifier {
        int classify(int x, int y, int z);
    }

    /** Result of a walk: {@code state == 0}: every cell on the way was free. Otherwise the first cell that wasn't, and its state. */
    record Walk(int state, int x, int y, int z) {
        static final Walk CLEAR = new Walk(0, 0, 0, 0);

        boolean clear() {
            return state == 0;
        }
    }

    /** Every cell a segment passes through (Amanatides-Woo), start and end cells included; stops at the first one that isn't free. */
    static Walk walk(double x0, double y0, double z0, double x1, double y1, double z1, Classifier c) {
        int x = (int) Math.floor(x0), y = (int) Math.floor(y0), z = (int) Math.floor(z0);
        int ex = (int) Math.floor(x1), ey = (int) Math.floor(y1), ez = (int) Math.floor(z1);
        double dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
        int sx = Integer.signum((int) Math.signum(dx)), sy = (int) Math.signum(dy), sz = (int) Math.signum(dz);
        double tdx = dx != 0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tdy = dy != 0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tdz = dz != 0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
        double tx = dx > 0 ? (x + 1 - x0) * tdx : dx < 0 ? (x0 - x) * tdx : Double.POSITIVE_INFINITY;
        double ty = dy > 0 ? (y + 1 - y0) * tdy : dy < 0 ? (y0 - y) * tdy : Double.POSITIVE_INFINITY;
        double tz = dz > 0 ? (z + 1 - z0) * tdz : dz < 0 ? (z0 - z) * tdz : Double.POSITIVE_INFINITY;
        int steps = Math.abs(ex - x) + Math.abs(ey - y) + Math.abs(ez - z) + 1;
        for (int i = 0; i < steps; i++) {
            int st = c.classify(x, y, z);
            if (st != 0) return new Walk(st, x, y, z);
            if (x == ex && y == ey && z == ez) break;
            if (tx <= ty && tx <= tz) {
                x += sx;
                tx += tdx;
            }
            else if (ty <= tz) {
                y += sy;
                ty += tdy;
            }
            else {
                z += sz;
                tz += tdz;
            }
        }
        return Walk.CLEAR;
    }

    // ------------------------------------------------------------------------------------------------ unpacking

    /**
     * The packing of the library's route points: Minecraft 1.12's {@code BlockPos.toLong}, x in bits 38-63, y in bits 26-37,
     * z in bits 0-25 (signed). NOT the 1.21 {@code BlockPos.asLong} (x, z, y). Measured against nether-pathfinder 1.6: a route
     * from (5, 60, 5) decoded with the 1.21 order came out as (5, 5, 999424). The caller still checks every point.
     */
    static int unpackX(long p) {
        return (int) (p >> 38);
    }

    static int unpackY(long p) {
        return (int) (p << 26 >> 52);
    }

    static int unpackZ(long p) {
        return (int) (p << 38 >> 38);
    }

    static long pack(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) y & 0xFFFL) << 26 | (long) z & 0x3FFFFFFL;
    }

    // ------------------------------------------------------------------------------------------------ calibration

    /** What the calibration needs from the native library, on a throw-away context. */
    interface Probe {
        /** Put a chunk (0, 0) into the context, replacing whatever is there. */
        void insert(boolean[] data) throws Exception;

        boolean visible(double x0, double y0, double z0, double x1, double y1, double z1) throws Exception;
    }

    record Calibration(Layout layout, String error) {
        boolean ok() {
            return error == null;
        }
    }

    /**
     * Finds out, from the library's own answers, that {@code true} means solid, that inserting replaces a chunk, that the
     * array is copied (not kept), and which of the six axis orders the flat array uses. Fails closed: when the answers fit no
     * single layout clearly, no layout is returned and nothing is ever inserted for real.
     */
    static Calibration calibrate(Probe p) {
        try {
            // ---- polarity, replacement and copy semantics
            boolean[] data = new boolean[CELLS];
            p.insert(data);
            if (!p.visible(2.5, 64.5, 2.5, 13.5, 64.5, 13.5)) return fail("an all-false chunk blocks a ray: 'true' is not 'solid' in this build, or insertChunkData does not work as assumed");
            java.util.Arrays.fill(data, true);
            p.insert(data);
            if (p.visible(2.5, 64.5, 2.5, 13.5, 64.5, 13.5)) return fail("an all-true chunk lets a ray through: 'true' is not 'solid', or inserting a chunk again does not replace it");
            java.util.Arrays.fill(data, false);
            if (p.visible(2.5, 64.5, 2.5, 13.5, 64.5, 13.5)) return fail("the library keeps a reference to the array it was given instead of copying it");

            // ---- layout: a lopsided test world, written with one layout, read back through rays
            boolean[][] worlds = new boolean[Layout.values().length][];
            Layout[] hyp = Layout.values();
            boolean[] solid = new boolean[CELLS]; // the test world in (x, y, z) terms, indexed as X_Z_Y
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    for (int y = 0; y < 128; y++) {
                        boolean s = x == 8 || (y == 50 && z < 8) || (z == 12 && y > 80) || (x == 3 && z == 3 && y > 100 && y < 110);
                        solid[Layout.X_Z_Y.index(x, y, z)] = s;
                    }
                }
            }
            p.insert(solid);
            // what each hypothesis reads out of that array
            for (int h = 0; h < hyp.length; h++) {
                boolean[] w = new boolean[CELLS];
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) for (int y = 0; y < 128; y++) w[Layout.X_Z_Y.index(x, y, z)] = solid[hyp[h].index(x, y, z)];
                worlds[h] = w;
            }
            // end points: cells that are free under every hypothesis, so what a ray does at its ends is the same whatever the layout
            List<int[]> free = new ArrayList<>();
            for (int x = 1; x < 15; x++) {
                for (int z = 1; z < 15; z++) {
                    for (int y = 2; y < 126; y++) {
                        boolean all = true;
                        for (boolean[] w : worlds) if (w[Layout.X_Z_Y.index(x, y, z)]) {
                            all = false;
                            break;
                        }
                        if (all) free.add(new int[]{x, y, z});
                    }
                }
            }
            if (free.size() < 100) return fail("calibration world left too few free cells (" + free.size() + ")");
            long rng = 0x9E3779B97F4A7C15L;
            int[] score = new int[hyp.length];
            int informative = 0;
            for (int i = 0; i < 400 && informative < 80; i++) {
                rng = rng * 6364136223846793005L + 1442695040888963407L;
                int[] a = free.get((int) ((rng >>> 33) % free.size()));
                rng = rng * 6364136223846793005L + 1442695040888963407L;
                int[] b = free.get((int) ((rng >>> 33) % free.size()));
                if (Math.abs(a[0] - b[0]) + Math.abs(a[1] - b[1]) + Math.abs(a[2] - b[2]) < 8) continue;
                boolean[] expect = new boolean[hyp.length];
                boolean differ = false;
                for (int h = 0; h < hyp.length; h++) {
                    final boolean[] w = worlds[h];
                    expect[h] = walk(a[0] + 0.5, a[1] + 0.5, a[2] + 0.5, b[0] + 0.5, b[1] + 0.5, b[2] + 0.5,
                        (x, y, z) -> w[Layout.X_Z_Y.index(x, y, z)] ? 1 : 0).clear();
                    if (h > 0 && expect[h] != expect[0]) differ = true;
                }
                if (!differ) continue; // no information
                informative++;
                boolean seen = p.visible(a[0] + 0.5, a[1] + 0.5, a[2] + 0.5, b[0] + 0.5, b[1] + 0.5, b[2] + 0.5);
                for (int h = 0; h < hyp.length; h++) if (expect[h] == seen) score[h]++;
            }
            if (informative < 20) return fail("only " + informative + " usable calibration rays");
            int best = 0;
            for (int h = 1; h < hyp.length; h++) if (score[h] > score[best]) best = h;
            int second = -1;
            for (int h = 0; h < hyp.length; h++) if (h != best && score[h] > second) second = score[h];
            String table = java.util.Arrays.toString(score) + " of " + informative + " for " + java.util.Arrays.toString(hyp);
            if (score[best] < informative * 0.95) return fail("no layout explains the rays well enough: " + table);
            if (second > informative * 0.85) return fail("two layouts fit the rays about equally: " + table);
            return new Calibration(hyp[best], null);
        }
        catch (Exception e) {
            return fail(e.toString());
        }
    }

    private static Calibration fail(String why) {
        return new Calibration(null, why);
    }
}

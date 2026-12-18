package dev.volytone.brain.terrain;

/**
 * One predicted Nether chunk (16 x 128 x 16), two bits per block: solid and lava. 8 KB, nothing else. x and z are the
 * local 0..15 coordinates, y is 0..127.
 */
public final class PredictedChunk {
    public static final int HEIGHT = 128;
    /** The two bit sets; the Java object and its map entry come on top of this (see {@link TerrainCache}). */
    public static final int BYTES = 2 * 512 * Long.BYTES;

    public final int chunkX, chunkZ;
    private final long[] solid = new long[512]; // 16 * 128 * 16 = 32768 bits
    private final long[] lava = new long[512];
    /** Only the quick prediction (see NetherTerrainGenerator.coarse): good for the long route, not for flying through. */
    public volatile boolean coarse;
    /** Client tick this chunk was last read in; the cache drops the least recently used first. */
    volatile int lastUsed;
    /** The generator can't say what is here (a structure that could not be built): the chunk is not cached, the cells stay UNKNOWN. */
    private volatile boolean uncertain;

    public PredictedChunk(int chunkX, int chunkZ) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
    }

    public void markUncertain() {
        uncertain = true;
    }

    public boolean isUncertain() {
        return uncertain;
    }

    private static int index(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }

    public void setSolid(int x, int y, int z) {
        int i = index(x, y, z);
        solid[i >> 6] |= 1L << (i & 63);
    }

    /** Lava in every block under this y (a multiple of 4): what isn't worked out at the bottom (VanillaNetherGenerator.LOW). */
    public void lavaBelow(int y) {
        int words = Math.min(lava.length, y * 256 / 64);
        for (int i = 0; i < words; i++) {
            lava[i] = -1L;
            solid[i] = 0;
        }
    }

    public void setLava(int x, int y, int z) {
        int i = index(x, y, z);
        lava[i >> 6] |= 1L << (i & 63);
    }

    public boolean isSolid(int x, int y, int z) {
        int i = index(x, y, z);
        return (solid[i >> 6] >>> (i & 63) & 1L) != 0;
    }

    public boolean isLava(int x, int y, int z) {
        int i = index(x, y, z);
        return (lava[i >> 6] >>> (i & 63) & 1L) != 0;
    }

    /** The 16 blocks of a row along x, bit 0 = x 0. */
    public int solidRow(int y, int z) {
        return (int) (solid[y << 2 | z >> 2] >>> ((z & 3) << 4)) & 0xFFFF;
    }

    public int lavaRow(int y, int z) {
        return (int) (lava[y << 2 | z >> 2] >>> ((z & 3) << 4)) & 0xFFFF;
    }
}

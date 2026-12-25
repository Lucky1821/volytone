package dev.volytone.brain.terrain;

import java.util.function.BooleanSupplier;

/**
 * Whatever works out the base terrain of a Nether chunk from the world seed. Called on one worker thread (but
 * for {@link #prepare}), never on the game thread. See README.md in this folder for what an implementation has to do.
 */
public interface NetherTerrainGenerator {
    /** Fill {@code out} with the solid and lava cells of chunk (chunkX, chunkZ). Anything not set stays air. */
    void generate(int chunkX, int chunkZ, PredictedChunk out) throws Exception;

    /**
     * The quick prediction, for the far part of a route: the shape of the caves without their decoration. Any thread, several
     * at once, at the same time as {@link #generate}.
     *
     * @return false (nothing done) where only {@link #generate} can say what is there, or when there is no quick one
     */
    default boolean coarse(int chunkX, int chunkZ, PredictedChunk out) throws Exception {
        return false;
    }

    /** Which way the flight goes (a direction of length 1): chunks nearer to the player come first. Worker thread. */
    /** The game's density at one block (above 0 rock), NaN when this generator can't say, or not yet. Any thread, without waiting. */
    default double density(int x, int y, int z) {
        return Double.NaN;
    }

    default void heading(double x, double z) {
    }

    /**
     * Get a head start on chunks that will be asked for soon (as ChunkPos.toLong, the soonest first). Called on a second
     * thread, at the same time as {@link #generate}.
     *
     * @param stop asked before every chunk: true once nobody needs them any more
     */
    default void prepare(long[] next, BooleanSupplier stop) {
    }

    /** What went wrong so far, "" when nothing did. Any thread. */
    default String problems() {
        return "";
    }

    String name();

    /** Nobody needs it any more: a {@link #generate} under way may give up. Any thread, without waiting. */
    default void close() {
    }
}

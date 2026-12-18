package dev.volytone.brain.pathing;

import dev.volytone.brain.terrain.PredictedChunk;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Turns the chunks Volytone knows into the {@code boolean[]} the native pathfinder takes: {@code true} = something
 * the route must not enter. The array layout is whatever {@link NativeGeometry#calibrate} found the library to use; this class
 * is only built after that succeeded.
 *
 * Three sources, in order of trust: a REAL loaded chunk (read with the same rule the Java pathfinder uses, so both agree on
 * what blocks), a PREDICTED chunk (solid or lava), and for everything else {@link #solidFill()}: a chunk nobody knows is
 * solid for the native side, never air.
 */
final class NativeChunkEncoder {
    private final NativeGeometry.Layout layout;
    /** Shared and never modified: the calibration proved the library copies what it is given. */
    private final boolean[] allSolid = new boolean[NativeGeometry.CELLS];

    NativeChunkEncoder(NativeGeometry.Layout layout) {
        this.layout = layout;
        java.util.Arrays.fill(allSolid, true);
    }

    NativeGeometry.Layout layout() {
        return layout;
    }

    boolean[] solidFill() {
        return allSolid;
    }

    /** Any thread: a predicted chunk never changes once it is in the cache. Solid and lava both block. */
    boolean[] encode(PredictedChunk p) {
        boolean[] out = new boolean[NativeGeometry.CELLS];
        for (int y = 0; y < PredictedChunk.HEIGHT; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (p.isSolid(x, y, z) || p.isLava(x, y, z)) out[layout.index(x, y, z)] = true;
                }
            }
        }
        return solidAboveWorld(out);
    }

    /**
     * GAME THREAD ONLY (reads the world). The chunk must be loaded. About 1-2 ms, which is why the backend does at most two per
     * pass. Rows of the world outside y 0..127 are ignored: the Nether is 128 high.
     */
    boolean[] encodeReal(World world, int chunkX, int chunkZ) {
        WorldChunk chunk = world.getChunk(chunkX, chunkZ);
        ChunkSection[] sections = chunk.getSectionArray();
        int bottom = world.getBottomY();
        boolean[] out = new boolean[NativeGeometry.CELLS];
        BlockPos.Mutable pos = new BlockPos.Mutable();
        for (int si = 0; si < sections.length; si++) {
            ChunkSection sec = sections[si];
            if (sec == null || sec.isEmpty()) continue;
            for (int ly = 0; ly < 16; ly++) {
                int y = bottom + si * 16 + ly;
                if (y < 0 || y >= PredictedChunk.HEIGHT) continue;
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState st = sec.getBlockState(x, ly, z);
                        if (st.isAir()) continue;
                        pos.set(chunkX * 16 + x, y, chunkZ * 16 + z);
                        if (FlightPathfinder.blocks(world, pos, st)) out[layout.index(x, y, z)] = true;
                    }
                }
            }
        }
        return solidAboveWorld(out);
    }

    /** The rows of the array above the Nether (y 128..255) are solid: the native route stays under the roof. */
    private boolean[] solidAboveWorld(boolean[] out) {
        for (int y = NativeGeometry.WORLD_Y; y < NativeGeometry.SIZE_Y; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) out[layout.index(x, y, z)] = true;
            }
        }
        return out;
    }
}

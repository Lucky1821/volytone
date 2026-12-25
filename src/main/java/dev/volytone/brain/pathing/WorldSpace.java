package dev.volytone.brain.pathing;

import dev.volytone.brain.terrain.PredictedChunk;
import dev.volytone.brain.terrain.TerrainProvider;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;

/**
 * What {@link Pilot} sees of the world: loaded chunks as they are, the others as predicted, and solid where nobody knows. The
 * same idea of what is in the way as {@link FlightPathfinder#blocks}. Game thread only.
 */
public final class WorldSpace implements Pilot.Space {
    /** A chunk as it is this tick. */
    private static final class Column {
        int x, z, tick = -1;
        /** Null: not loaded, or only a placeholder. */
        ChunkSection[] sections;
        /** Then what it is expected to look like, null: nobody knows. */
        PredictedChunk predicted;
        /** Not cut by the world border. */
        boolean inside;
        /** Is there lava in it, per section: 0 not looked yet, 1 no, 2 yes. */
        byte[] lava = new byte[0];
    }

    /** A section of a chunk as {@link #column} sees it this tick: the columns looked at so far, a bit a block. */
    private static final class Bits {
        int x, y, z, tick = -1;
        final int[] at = new int[256];
        final long[] seen = new long[4];
    }

    private final Bits[] sections = new Bits[512];
    /** What a block is, asked once a kind of block: 0 not yet, 1 open, 2 solid, 3 burns, 4 lava (open for someone who can swim in it). */
    private final Reference2ByteOpenHashMap<BlockState> kinds = new Reference2ByteOpenHashMap<>();
    private BlockState lastState;
    private int lastKind;

    private final Column[] columns = new Column[64];
    private final BlockPos.Mutable pos = new BlockPos.Mutable();
    private World world;
    private TerrainProvider terrain;
    private boolean lavaOk;
    private int tick, bottom;

    public WorldSpace() {
        for (int i = 0; i < columns.length; i++) columns[i] = new Column();
    }

    /**
     * Start of a tick: what was looked up before counts no more.
     *
     * @param terrain predicted chunks, null for none
     * @param lavaOk  lava is nothing to worry about (fire resistance)
     */
    public void tick(World world, TerrainProvider terrain, boolean lavaOk) {
        this.world = world;
        this.terrain = terrain;
        this.lavaOk = lavaOk;
        bottom = world.getBottomY() >> 4;
        tick++;
    }

    /** The flight is over: let go of the world. */
    public void clear() {
        world = null;
        terrain = null;
        for (int i = 0; i < columns.length; i++) columns[i] = new Column();
    }

    private Column column(int cx, int cz) {
        Column c = columns[(cx & 7) << 3 | cz & 7];
        if (c.tick == tick && c.x == cx && c.z == cz) return c;
        c.tick = tick;
        c.x = cx;
        c.z = cz;
        c.sections = TerrainProvider.realChunk(world, cx, cz) ? world.getChunk(cx, cz).getSectionArray() : null;
        c.inside = world.getWorldBorder().contains(cx * 16, cz * 16) && world.getWorldBorder().contains(cx * 16 + 15.99, cz * 16 + 15.99);
        c.predicted = c.sections == null && terrain != null ? terrain.chunkInUse(cx, cz) : null;
        int n = c.sections == null ? 0 : c.sections.length;
        if (c.lava.length != n) c.lava = new byte[n];
        else java.util.Arrays.fill(c.lava, (byte) 0);
        return c;
    }

    @Override
    public int at(int x, int y, int z) {
        Column c = column(x >> 4, z >> 4);
        if (!c.inside && !world.getWorldBorder().contains(x + 0.5, z + 0.5)) return SOLID;
        if (c.sections == null) {
            if (terrain == null) return SOLID;
            return switch (terrain.kindAt(x, y, z)) {
                case AIR -> OPEN;
                case LAVA -> lavaOk ? OPEN : LAVA;
                default -> SOLID;
            };
        }
        int i = (y >> 4) - bottom;
        if (i < 0) return SOLID;
        ChunkSection s = i < c.sections.length ? c.sections[i] : null;
        if (s == null || s.isEmpty()) return OPEN;
        BlockState st = s.getBlockState(x & 15, y & 15, z & 15);
        if (st.isAir()) return OPEN;
        pos.set(x, y, z);
        if (lava(st)) return lavaOk && st.getCollisionShape(world, pos).isEmpty() ? OPEN : LAVA;
        if (st.isOf(Blocks.FIRE) || st.isOf(Blocks.SOUL_FIRE)) return LAVA; // burns like lava when brushed past
        return FlightPathfinder.blocks(world, pos, st) ? SOLID : OPEN;
    }

    /** The same as {@link #at} 16 times, for a third of the work. */
    @Override
    public int column(int x, int y, int z) {
        int low = bits(x, y >> 4, z), k = y & 15;
        if (k == 0) return low;
        int high = bits(x, (y >> 4) + 1, z), mask = 0xFFFF >>> k;
        return low >>> k & (mask | mask << 16) | high << 16 - k & ~(mask | mask << 16);
    }

    /** ... of one section: 16 blocks from its lowest one up. */
    private int bits(int x, int sy, int z) {
        int cx = x >> 4, cz = z >> 4, i = (cx & 7) << 6 | (cz & 7) << 3 | sy & 7, at = (x & 15) << 4 | z & 15;
        Bits b = sections[i];
        if (b == null) sections[i] = b = new Bits();
        if (b.tick != tick || b.x != cx || b.y != sy || b.z != cz) {
            b.tick = tick;
            b.x = cx;
            b.y = sy;
            b.z = cz;
            java.util.Arrays.fill(b.seen, 0);
        }
        if ((b.seen[at >> 6] >>> at & 1) != 0) return b.at[at];
        b.seen[at >> 6] |= 1L << at;
        return b.at[at] = look(x, sy, z);
    }

    private int look(int x, int sy, int z) {
        Column c = column(x >> 4, z >> 4);
        if (!c.inside && !world.getWorldBorder().contains(x + 0.5, z + 0.5)) return 0xFFFF;
        int solid = 0, lava = 0, lx = x & 15, lz = z & 15;
        if (c.sections == null) { // (as TerrainProvider.kindAt)
            if (terrain == null || sy < 0 || sy >= 16) return 0xFFFF;
            if (sy >= 8) return 0;
            PredictedChunk p = c.predicted;
            if (p == null) return 0xFFFF;
            for (int k = 0, y = sy << 4; k < 16; k++, y++) {
                if (y == 0 || y == 127) solid |= 1 << k;
                else if (p.isLava(lx, y, lz)) lava |= lavaOk ? 0 : 1 << k;
                else if (p.isSolid(lx, y, lz)) solid |= 1 << k;
            }
            return solid | lava << 16;
        }
        int i = sy - bottom;
        if (i < 0) return 0xFFFF;
        ChunkSection s = i < c.sections.length ? c.sections[i] : null;
        if (s == null || s.isEmpty()) return 0;
        for (int k = 0; k < 16; k++) {
            int kind = kind(s.getBlockState(lx, k, lz), x, sy << 4 | k, z);
            if (kind == 2) solid |= 1 << k;
            else if (kind == 3 || kind == 4 && !lavaOk) lava |= 1 << k;
        }
        return solid | lava << 16;
    }

    private int kind(BlockState st, int x, int y, int z) {
        if (st == lastState) return lastKind;
        int kind = kinds.getByte(st);
        if (kind == 0) {
            pos.set(x, y, z);
            if (st.isAir()) kind = 1;
            else if (lava(st)) kind = st.getCollisionShape(world, pos).isEmpty() ? 4 : 3;
            else if (st.isOf(Blocks.FIRE) || st.isOf(Blocks.SOUL_FIRE)) kind = 3;
            else kind = FlightPathfinder.blocks(world, pos, st) ? 2 : 1;
            if (st.getBlock().hasDynamicBounds()) return kind; // (a shulker box, a piston on the move: each one is different)
            kinds.put(st, (byte) kind);
        }
        lastState = st;
        return lastKind = kind;
    }

    @Override
    public boolean loaded(int chunkX, int chunkZ) {
        return column(chunkX, chunkZ).sections != null;
    }

    @Override
    public boolean lavaIn(int x, int y, int z) {
        Column c = column(x >> 4, z >> 4);
        if (c.sections == null) return true; // (a predicted chunk: cheap to look at)
        int i = (y >> 4) - bottom;
        if (i < 0 || i >= c.sections.length || c.sections[i] == null || c.sections[i].isEmpty()) return false;
        if (c.lava[i] == 0) c.lava[i] = (byte) (c.sections[i].hasAny(WorldSpace::lava) ? 2 : 1);
        return c.lava[i] == 2;
    }

    private static boolean lava(BlockState st) {
        return st.getFluidState().isIn(FluidTags.LAVA);
    }
}

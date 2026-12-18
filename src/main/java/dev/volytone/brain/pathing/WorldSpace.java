package dev.volytone.brain.pathing;

import dev.volytone.brain.terrain.TerrainProvider;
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
        /** Not cut by the world border. */
        boolean inside;
        /** Is there lava in it, per section: 0 not looked yet, 1 no, 2 yes. */
        byte[] lava = new byte[0];
    }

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

    private Column column(int cx, int cz) {
        Column c = columns[(cx & 7) << 3 | cz & 7];
        if (c.tick == tick && c.x == cx && c.z == cz) return c;
        c.tick = tick;
        c.x = cx;
        c.z = cz;
        c.sections = TerrainProvider.realChunk(world, cx, cz) ? world.getChunk(cx, cz).getSectionArray() : null;
        c.inside = world.getWorldBorder().contains(cx * 16, cz * 16) && world.getWorldBorder().contains(cx * 16 + 15.99, cz * 16 + 15.99);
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

package dev.volytone.brain;

import com.volytrafly.modules.movement.volytrafly.VolytraFly;
import dev.volytone.Pause;
import dev.volytone.VolytraFlyModes;
import dev.volytone.api.Brain;
import dev.volytone.brain.pathing.FlightPathfinder;
import dev.volytone.brain.pathing.NativePathfinderBackend;
import dev.volytone.brain.pathing.Pilot;
import dev.volytone.brain.pathing.RoofLine;
import dev.volytone.brain.pathing.SafeGround;
import dev.volytone.brain.pathing.StartCell;
import dev.volytone.brain.pathing.WorldSpace;
import dev.volytone.brain.route.RouteField;
import dev.volytone.brain.route.RoutePlanner;
import dev.volytone.brain.terrain.PredictedChunk;
import dev.volytone.brain.terrain.TerrainProvider;
import dev.volytone.modules.Volytone.Arrive;
import dev.volytone.modules.Volytone.Rotate;
import dev.volytone.modules.Volytone;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.entity.player.PlayerMoveEvent;
import meteordevelopment.meteorclient.mixin.PlayerMoveC2SPacketAccessor;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.mixininterface.IVec3d;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.misc.AutoReconnect;
import meteordevelopment.meteorclient.utils.misc.input.Input;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.component.EnchantmentEffectComponentTypes;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.MovementType;
import net.minecraft.fluid.FluidState;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.network.packet.s2c.common.DisconnectS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket;
import net.minecraft.network.packet.s2c.play.EntityDamageS2CPacket;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Volytone's brain: everything about flying (path search, steering, speed, digging, elytra, logout).
 * The module ({@link Volytone}) only holds the settings and forwards events here.
 */
public class BrainImpl implements Brain {
    /** Never land on these (or on anything with liquid in it). */
    private static final Set<Block> BAD_FLOOR = Set.of(Blocks.MAGMA_BLOCK, Blocks.CAMPFIRE, Blocks.SOUL_CAMPFIRE, Blocks.CACTUS,
        Blocks.SWEET_BERRY_BUSH, Blocks.POWDER_SNOW, Blocks.POINTED_DRIPSTONE, Blocks.WITHER_ROSE, Blocks.FIRE, Blocks.SOUL_FIRE,
        Blocks.LAVA_CAULDRON, Blocks.NETHER_PORTAL, Blocks.END_PORTAL, Blocks.END_GATEWAY, Blocks.SCAFFOLDING, Blocks.COBWEB);

    private enum Phase { TakeOff, Flying, Landing }

    private static final MinecraftClient mc = MinecraftClient.getInstance();
    private final Volytone m;

    private final Volytone.Coord targetX;
    private final Volytone.Coord targetZ;
    private final Setting<Arrive> arrive;
    private final Volytone.Coord targetY;
    private final Setting<Integer> cruiseHeight;
    private final Setting<Boolean> waitForChunks;
    private final Setting<Rotate> rotate;
    private final Setting<Integer> cruiseDistance;
    private final Setting<Double> hitboxPadding;
    private final Setting<Integer> setbackPause;
    private final Setting<Boolean> slowOnSetback;
    private final Setting<Boolean> enableVolytraFly;
    private final Setting<Boolean> logoutOnArrival;
    private final Setting<Integer> minDurability;
    private final Setting<Boolean> swapElytra;
    private final Setting<Boolean> mendWithXp;
    private final Setting<Integer> mendAt;
    private final Setting<Boolean> emergencyLand;
    private final Setting<Integer> searchRadius;
    private final Setting<Integer> maxNodes;
    private final Setting<Integer> computeMs;
    private final Setting<Boolean> allowLowGaps;
    private final Setting<Double> wallAvoidance;
    private final Setting<Boolean> mineThrough, digWhenStuck;
    private final Setting<Integer> mineCost;
    private final Setting<Double> braking;
    private final Setting<Boolean> keepVfSink;
    private final Setting<Double> blockDistance;
    private final Setting<Boolean> followVfRamp;
    private final Setting<Double> acceleration;
    private final Setting<Boolean> renderPath;
    private final Setting<SettingColor> pathColor;
    private final Setting<SettingColor> goalColor;

    // --- state ---
    private VolytraFly vf;
    private RegistryKey<World> dimension;
    private Phase phase;
    private boolean holdingForward;

    private FlightPathfinder search;
    private List<Vec3d> path = new ArrayList<>();
    private boolean pathReachesGoal, pathEndsAtFrontier, pathUsesPrediction;
    private int pathIdx;
    private BlockPos goalNode;
    private int warmupTicks;
    private int goalCheckAge, ticksSinceSearch, failures, retryIn, noCarrotTicks, waitMsgAge, takeoffWait, groundTicks;
    private boolean replanNow, landingWarned, hoverOnly, emergencyLanding;
    private int setbackTicks, swapCooldown, jumps, lowCeilingWarned;
    private double setbackCap = Double.POSITIVE_INFINITY, setbackCapV = Double.POSITIVE_INFINITY;
    private double curV;
    private static final double MIN_V = 0.5;
    private static final DebugLog LOG = new DebugLog();
    private Vec3d dbgVfMove = Vec3d.ZERO, dbgOurMove = Vec3d.ZERO, dbgCarrot;
    private double dbgSH;
    private int dbgSetbacks;
    private int ticksSinceSetback, setbackMsgAge = -10000;
    /** Dead-end watch: the nearest to the goal we've been since the last dead end or pull-back, and where that was. */
    private double deBest = Double.NaN;
    private Vec3d deBestPos;
    /** Dead-end watch: false once that nearest point has been marked, until we get nearer to the goal than it again. */
    private boolean deArmed = true;
    /** Dead-end watch: where we were every second (x, y, z, age, deBest then), oldest first. */
    private final java.util.ArrayDeque<double[]> deTrail = new java.util.ArrayDeque<>();
    private double bestProgress;
    private int noProgressTicks, stuckStrikes, exemptTicks, lineupTicks;
    // what the SERVER says about our glide (from its entity-flags updates): -1 unknown, 0 not gliding, 1 gliding
    private volatile int srvGlide = -1;
    private volatile boolean srvSeenTrue;
    private int pendingStartAge = -1, startSentAge = -100000, desyncFixes, unconfirmedTicks;
    private boolean glidingLastTick;
    /**
     * How high in its cell the route runs. It was 0.1 - a tenth of a block over whatever is underneath, so over the tops
     * of the Nether's big fungi (and every crest) the glide kept touching the block below; the server takes that for
     * landing, closes the elytra and pulls us back. 0.25 still fits a 1-high gap (the gliding hitbox is 0.6 tall).
     */
    // (0.18, not 0.25: when the server closes the elytra it stands us up, 1.8 tall - from 0.25 that pokes 0.05 into the
    // ceiling of a 2-high passage, an "in wall" tick of damage each time; 0.18 + 1.8 fits)
    private static final double NODE_Y = 0.18;
    private int loopLogAge = -10000, tunnelEndAge = -100000;
    private float camYaw = Float.NaN, camPitch;
    private long lastTickNano;
    private double tickDtMs = 50;
    private final float[] dtRing = new float[60];
    private int dtIdx, catchups, pairedWarnAge = -100000;
    private boolean pairedTicks;
    private final Vec3d[] posRing = new Vec3d[30];
    private java.lang.reflect.Field minimizedField;
    private boolean minimizedLookupFailed;
    private int minimizedLogAge = -100000;

    /**
     * A minimised Minecraft window throttles the whole game to 10 frames a second, and at 10 FPS two ticks run per frame:
     * our movement packets leave in pairs and the server pulls us back about 11 times a minute (38 of 40 pull-backs in
     * one bad stretch were at exactly 10 FPS). While a flight is running, tell the game's frame limiter the window is
     * not minimised: nothing is drawn for a minimised window anyway, the loop just keeps its normal pace. The real
     * state is put back when the flight stops (and by the game itself whenever the window is restored or minimised).
     */
    private void keepFrameRate() {
        try {
            net.minecraft.client.util.Window w = mc.getWindow();
            if (!w.isMinimized() || minimizedLookupFailed) return;
            if (minimizedField == null) {
                for (String n : new String[] {"field_52735", "minimized"}) {
                    try {
                        java.lang.reflect.Field f = net.minecraft.client.util.Window.class.getDeclaredField(n);
                        if (f.getType() != boolean.class) continue;
                        f.setAccessible(true);
                        minimizedField = f;
                        break;
                    }
                    catch (NoSuchFieldException ignored) {
                    }
                }
                if (minimizedField == null) {
                    minimizedLookupFailed = true;
                    LOG.warn("[VG] can't find the window's minimised flag - the game will run at 10 FPS while minimised");
                    return;
                }
            }
            if (!minimizedField.getBoolean(w)) return;
            minimizedField.setBoolean(w, false);
            if (w.isMinimized()) { // not the flag isMinimized() reads after all: put it back and leave it alone
                minimizedField.setBoolean(w, true);
                minimizedLookupFailed = true;
                return;
            }
            if (mc.player.age - minimizedLogAge > 6000) {
                minimizedLogAge = mc.player.age;
                LOG.info("[VG] window minimised: keeping the game at its normal tick pace for the flight (no 10 FPS throttle)");
            }
        }
        catch (Throwable t) {
            minimizedLookupFailed = true;
            LOG.warn("[VG] couldn't lift the minimised-window throttle", t);
        }
    }

    /** Give the frame limiter the window's real state back. */
    private void restoreFrameRate() {
        try {
            if (minimizedField == null) return;
            net.minecraft.client.util.Window w = mc.getWindow();
            boolean real = org.lwjgl.glfw.GLFW.glfwGetWindowAttrib(w.getHandle(), org.lwjgl.glfw.GLFW.GLFW_ICONIFIED) == org.lwjgl.glfw.GLFW.GLFW_TRUE;
            minimizedField.setBoolean(w, real);
        }
        catch (Throwable ignored) {
        }
    }
    private int posIdx;

    /**
     * Burn damage shows up several ticks after its cause, by which time we're 5-10 blocks on: look back along the last
     * 30 positions for the nearest lava / fire, and say how near it was and where (so we know whether the route brushed
     * it, or it was overhead where only a standing-height hitbox would reach).
     */
    private void logHeatSource() {
        double best = Double.MAX_VALUE;
        String what = null;
        BlockPos.Mutable q = new BlockPos.Mutable();
        for (int k = 0; k < posRing.length; k++) {
            Vec3d pp = posRing[((posIdx - 1 - k) % posRing.length + posRing.length) % posRing.length];
            if (pp == null) continue;
            int bx = MathHelper.floor(pp.x), by = MathHelper.floor(pp.y), bz = MathHelper.floor(pp.z);
            for (int dx = -2; dx <= 2; dx++) for (int dy = -2; dy <= 3; dy++) for (int dz = -2; dz <= 2; dz++) {
                q.set(bx + dx, by + dy, bz + dz);
                BlockState st = mc.world.getBlockState(q);
                boolean lava = st.getFluidState().isIn(FluidTags.LAVA), fire = st.isOf(Blocks.FIRE) || st.isOf(Blocks.SOUL_FIRE);
                if (!lava && !fire) continue;
                // gap between the block and our gliding hitbox (0.6 x 0.6 x 0.6 at pp)
                double gx = Math.max(0, Math.max(q.getX() - (pp.x + 0.3), (pp.x - 0.3) - (q.getX() + 1)));
                double gy = Math.max(0, Math.max(q.getY() - (pp.y + 0.6), pp.y - (q.getY() + 1)));
                double gz = Math.max(0, Math.max(q.getZ() - (pp.z + 0.3), (pp.z - 0.3) - (q.getZ() + 1)));
                double g = Math.sqrt(gx * gx + gy * gy + gz * gz);
                if (g < best) {
                    best = g;
                    what = String.format("%s at %d %d %d, %.2f from the hitbox %d ticks ago (side %.2f, above %.2f, below %.2f)", lava ? "lava" : "fire",
                        q.getX(), q.getY(), q.getZ(), g, k, Math.hypot(gx, gz), Math.max(0, q.getY() - (pp.y + 0.6)), Math.max(0, pp.y - (q.getY() + 1)));
                }
            }
        }
        LOG.info("[VG] heat source: {}", what == null ? "no lava or fire within 2 blocks of the last 30 positions" : what);
    }
    private Vec3d takeoffAnchor;
    private int takeoffStill, takeoffForce, footSetbacks, footSetbackAge = -100000;
    private boolean lowTakeoff;
    private int footTicks;
    private String takeoffDoing = "nothing";
    private final LongOpenHashSet plannedMine = new LongOpenHashSet(); // path cells the search meant to dig out
    private int unplannedLogAge = -10000;
    private boolean instantOff, ahSuspended;
    private int lastGroundDigAge = -100000;

    /** Walking speed on foot (blocks/tick): the Speed module's own speed while it's on. */
    private double walkSpeed() {
        double def = Tuning.d("tunnel.walk.speed", 0.2);
        try {
            var sp = Modules.get().get(meteordevelopment.meteorclient.systems.modules.movement.speed.Speed.class);
            if (sp == null || !sp.isActive() || !Tuning.b("walk.use.speed", true)) return def;
            Setting<?> v = sp.settings.get("vanilla-speed");
            if (v != null && v.get() instanceof Number n) return MathHelper.clamp(n.doubleValue() / 20.0, def, Tuning.d("tunnel.walk.max", 0.4));
        }
        catch (Throwable ignored) {
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    private Setting<Boolean> antiHungerOnGround() {
        try {
            var ah = Modules.get().get(meteordevelopment.meteorclient.systems.modules.player.AntiHunger.class);
            Setting<?> on = ah == null ? null : ah.settings.get("on-ground");
            return on != null && on.get() instanceof Boolean ? (Setting<Boolean>) on : null;
        }
        catch (Throwable t) {
            return null;
        }
    }

    /**
     * Digging while standing: Anti-Hunger's "on-ground" trick would make the server count it as digging in the air (5x
     * slower, one-hit breaks refused). Pause just that option while we dig on foot and tell the server we're standing.
     */
    private void groundTruthForDigging() {
        lastGroundDigAge = mc.player.age;
        if (!groundSpoofed()) return;
        Setting<Boolean> on = antiHungerOnGround();
        if (on == null) return;
        on.set(false);
        ahSuspended = true;
        mc.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.OnGroundOnly(true, mc.player.horizontalCollision));
        LOG.info("[VG] digging on foot: Anti-Hunger's on-ground trick paused");
    }

    private void restoreAntiHunger() {
        if (!ahSuspended) return;
        ahSuspended = false;
        Setting<Boolean> on = antiHungerOnGround();
        if (on != null) on.set(true);
        LOG.info("[VG] Anti-Hunger's on-ground trick back on");
    }
    private int instantFails, instantBreaks, instantOffAge = -100000;

    /**
     * Anti-Hunger's "on-ground" option tells the server we're never on the ground: mining then counts as "in the air"
     * (5x slower, and one-hit breaks are refused). True while that's happening.
     */
    private boolean groundSpoofed() {
        try {
            var ah = Modules.get().get(meteordevelopment.meteorclient.systems.modules.player.AntiHunger.class);
            if (ah == null || !ah.isActive()) return false;
            Setting<?> on = ah.settings.get("on-ground");
            return on == null || Boolean.TRUE.equals(on.get());
        }
        catch (Throwable t) {
            return true;
        }
    }
    private float travelYaw = Float.NaN;
    private int mineModeTicks, stallTicks, creepTicks, mineTicks, searchTicks;
    private int carrotIdx = -1;
    private boolean carrotTight;
    private boolean mending;
    private final java.util.ArrayDeque<String> history = new java.util.ArrayDeque<>(); // last 40 ticks, for snapshots
    private int snapAge = -10000;
    private int lastMoveEventAge = -1;
    private double lastCmdSpeed; // length of the move we sent last tick (speed changes are limited per tick)
    private Vec3d lastCmd = Vec3d.ZERO; // the move we sent last tick (direction changes are limited per tick)
    private int slowAfterSetback, dvLimited, lavaTicks, takeoffFails, hardBrakes, creepEscapes, wallClips;
    private boolean lavaOkNow; // fire resistance with enough time left: lava may be flown through
    private Object hpWorld;
    private static final Vec3d[] AXES6 = {new Vec3d(1, 0, 0), new Vec3d(-1, 0, 0), new Vec3d(0, 1, 0), new Vec3d(0, -1, 0), new Vec3d(0, 0, 1), new Vec3d(0, 0, -1)};

    private int fireResTicks() {
        var e = mc.player.getStatusEffect(net.minecraft.entity.effect.StatusEffects.FIRE_RESISTANCE);
        if (e == null) return 0;
        return e.isInfinite() ? Integer.MAX_VALUE : e.getDuration();
    }
    private float lastHp = -1;
    private volatile String lastDamageType = "?";
    private volatile long lastDamageAt;
    private long damageTotalMilli; // total damage taken this flight, in thousandths of a heart-half
    private int lastHurtAge = -10000;
    private BlockPos fixedGoal;
    private Vec3d flightStart;
    /** Ticks since there was last a point of the route in sight. Unlike noCarrotTicks a new route doesn't reset it. */
    private int lostTicks;
    private Vec3d stuckSpot; // where the route was last started over
    private Vec3d lostAt; // where there was last no way of flying the route
    private int mendTicks, mendCooldown, throwCooldown, mendBelow = -1;
    private BlockPos digOutTarget, digging;
    private Vec3d stillAnchor;
    private int stillTicks, digTicks;
    private final java.util.ArrayDeque<double[]> progress = new java.util.ArrayDeque<>(); // {age, distance left}
    private double curSpeed, dbgTargetSpeed, dbgClearAhead;
    private Vec3d lastMovePos, lastWant = Vec3d.ZERO;
    private BlockPos mineTarget;
    private Vec3d mineFrom;
    private final LongOpenHashSet noMine = new LongOpenHashSet();

    // the long route through the Nether's caves
    private RoutePlanner planner;
    private RouteField guide;   // the newest one, null: every search finds its own way
    private int guideOffTicks, guideWaited, holdSearchTicks, checkIdx;
    private int blockedAge = -10000;  // the last place where the route turned out to be blocked
    private long blockedChunk;
    private boolean replanAhead;      // plan again, but from a little further on: the way there is fine
    // how far it has got along the route: see watchdog()
    private RouteField progressBy;
    private boolean progressGuided;
    private double progressBase, progressLast, nearestYet;
    private int nearestTicks;
    private List<Vec3d> guideLine = List.of(); // drawn: the long route from the end of the path on
    private RouteField guideLineOf;
    private List<Vec3d> guideLineFrom;

    // steering that keeps its distance
    private final Pilot pilot = new Pilot();
    private final WorldSpace space = new WorldSpace();
    private int pilotHitAge = -10000;
    private long pilotNanos, pilotCalls;

    public BrainImpl(Volytone m) {
        this.m = m;
        this.targetX = m.targetX;
        this.targetZ = m.targetZ;
        this.arrive = m.arrive;
        this.targetY = m.targetY;
        this.cruiseHeight = m.cruiseHeight;
        this.waitForChunks = m.waitForChunks;
        this.rotate = m.rotate;
        this.cruiseDistance = m.cruiseDistance;
        this.hitboxPadding = m.hitboxPadding;
        this.setbackPause = m.setbackPause;
        this.slowOnSetback = m.slowOnSetback;
        this.enableVolytraFly = m.enableVolytraFly;
        this.logoutOnArrival = m.logoutOnArrival;
        this.minDurability = m.minDurability;
        this.swapElytra = m.swapElytra;
        this.mendWithXp = m.mendWithXp;
        this.mendAt = m.mendAt;
        this.emergencyLand = m.emergencyLand;
        this.searchRadius = m.searchRadius;
        this.maxNodes = m.maxNodes;
        this.computeMs = m.computeMs;
        this.allowLowGaps = m.allowLowGaps;
        this.wallAvoidance = m.wallAvoidance;
        this.mineThrough = m.mineThrough;
        this.digWhenStuck = m.digWhenStuck;
        this.mineCost = m.mineCost;
        this.braking = m.braking;
        this.keepVfSink = m.keepVfSink;
        this.blockDistance = m.blockDistance;
        this.followVfRamp = m.followVfRamp;
        this.acceleration = m.acceleration;
        this.renderPath = m.renderPath;
        this.pathColor = m.pathColor;
        this.goalColor = m.goalColor;
    }

    /** Start (or redirect) a goto. y == null: land at x z. */
    @Override
    public void go(int x, Integer y, int z) {
        if (mc.world != null && !mc.world.getWorldBorder().contains(x + 0.5, z + 0.5)) {
            m.error("%d %d is outside the world border.", x, z);
            return;
        }
        if (y != null && mc.world != null) {
            int clamped = MathHelper.clamp(y, mc.world.getBottomY() + 1, mc.world.getTopYInclusive() - 2);
            if (clamped != y) m.warning("Y %d is outside the world, using %d.", y, clamped);
            y = clamped;
        }
        targetX.set(x);
        targetZ.set(z);
        if (y != null) {
            arrive.set(Arrive.Hover);
            targetY.set(y);
        }
        else arrive.set(Arrive.Land);

        if (m.isActive()) {
            newGoal();
            m.info("Now flying to %s.", targetString());
        }
        else m.toggle();
    }

    /** What belongs to one goal: forgotten when a goto starts, and when it is sent somewhere else in mid-flight. */
    private void newGoal() {
        fixedGoal = null;
        if (mc.player != null) flightStart = mc.player.getEntityPos();
        emergencyLanding = false;
        deBest = Double.NaN; // (a goal further away than the last one looked like a dead end)
        deTrail.clear();
        guideOffTicks = 0;
        badSpots.clear();
        landFails = 0;
        lostTicks = 0;
        stuckSpot = lostAt = null;
        roofStraight = roofWaiting = false; // (it would go on straight at full speed for a tick, whatever the new goal is)
        progress.clear();
        resetRoute();
    }

    private String targetString() {
        return arrive.get() == Arrive.Hover ? targetX.get() + " " + targetY.get() + " " + targetZ.get() : targetX.get() + " " + targetZ.get();
    }

    @Override
    public void activate() {
        if (mc.player == null || mc.world == null) {
            m.toggle();
            return;
        }
        vf = Modules.get().get(VolytraFly.class);
        if (vf == null) {
            m.error("VolytraFly isn't loaded.");
            m.toggle();
            return;
        }
        String vfMode = VolytraFlyModes.conflict(vf);
        if (vfMode != null) {
            m.error("VolytraFly's %s is on. Turn it off first: it can't be used together with Volytone.", vfMode);
            m.toggle();
            return;
        }
        if (!VolytraFlyModes.keyCheckFound()) m.warning("Volytone doesn't know this version of VolytraFly: the flight may not work properly.");
        resetAgeStamps();
        hpWorld = mc.world; // (known from here on: a hit during the warm-up counts)
        lastHp = mc.player.getHealth() + mc.player.getAbsorptionAmount();
        if (!hasElytra()) {
            FindItemResult packed = InvUtils.find(st -> LivingEntity.canGlideWith(st, EquipmentSlot.CHEST), 0, 35);
            if (packed.found()) {
                InvUtils.move().from(packed.slot()).toArmor(2);
                m.chatter("Put the elytra from your inventory on.");
            }
        }
        if (!hasElytra() && !InvUtils.find(st -> LivingEntity.canGlideWith(st, EquipmentSlot.CHEST), 0, 35).found()) {
            m.error("Put an elytra on first.");
            m.toggle();
            return;
        }
        m.weEnabledVf = false;
        if (!vf.isActive()) {
            if (!enableVolytraFly.get()) {
                m.error("VolytraFly is off (turn it on, or turn on enable-volytrafly).");
                m.toggle();
                return;
            }
            vf.toggle();
            m.weEnabledVf = true;
        }
        LOG.info("[VG] flight settings: logout-on-arrival={}, mine-through-walls={}", logoutOnArrival.get(), mineThrough.get());

        dimension = mc.world.getRegistryKey();
        phase = mc.player.isGliding() ? Phase.Flying : Phase.TakeOff;
        takeoffWait = 0;
        TerrainProvider tpStart = TerrainProvider.current();
        // (on the ground only: back in the world in mid-air after a log in, waiting would be a fall)
        warmupTicks = !mc.player.isGliding() && mc.player.isOnGround() && tpStart != null && tpStart.disabledReason() == null && mc.world.getRegistryKey() == World.NETHER
            ? m.predictionWarmup.get() * 20 : 0;
        if (warmupTicks > 0) m.chatter("Predicting the terrain ahead for %d s before taking off.", m.predictionWarmup.get());
        groundTicks = 0;
        jumps = 0;
        lowCeilingWarned = 0;
        setbackTicks = 0;
        setbackCap = Double.POSITIVE_INFINITY;
        setbackCapV = Double.POSITIVE_INFINITY;
        ticksSinceSetback = 0;
        swapCooldown = 0;
        takeoffFails = 0;
        travelYaw = Float.NaN;
        // (the time since the last flight is no tick; and a ring full of zeros looked like a game at 10 FPS)
        lastTickNano = 0;
        java.util.Arrays.fill(dtRing, 50);
        pairedTicks = false;
        pilot.reset();
        newGoal();
        // (now, not after the warm-up: a refused goto leaves a paused one as it is)
        if (mc.player.isOnGround() && !mc.player.isGliding() && !checkElytra(true)) return;

        Vec3d p = mc.player.getEntityPos();
        double dist = Math.hypot(targetX.get() + 0.5 - p.x, targetZ.get() + 0.5 - p.z);
        m.info("Flying to %s (%.0f blocks).", targetString(), dist);
    }

    private void resetRoute() {
        search = null;
        path = new ArrayList<>();
        pathReachesGoal = pathEndsAtFrontier = false;
        pathIdx = 0;
        goalNode = null;
        landSpots = null;
        landRadius = LAND_NEAR;
        landWait = landNoWay = 0;
        hoverInstead = null;
        goalCheckAge = 0;
        ticksSinceSearch = 0;
        failures = 0;
        retryIn = 0;
        noCarrotTicks = 0;
        replanNow = true;
        landingWarned = false;
        hoverOnly = false;
        bestProgress = nearestYet = Double.MAX_VALUE;
        noProgressTicks = nearestTicks = 0;
        stuckStrikes = 0;
        guideWaited = holdSearchTicks = checkIdx = 0;
        replanAhead = false;
        mineModeTicks = 0;
        tunneling = autoDig = blockedIn = false;
        walledIn = 0;
        stallTicks = 0;
        creepTicks = 0;
        mineTicks = 0;
        mineTarget = null;
        lastMovePos = null;
        digOutTarget = null;
        digging = null;
        mending = false;
        stillAnchor = null;
        stillTicks = 0;
        noMine.clear();
        curSpeed = 0;
        curV = 0;
        if (phase == Phase.Landing) phase = Phase.Flying;
    }

    @Override
    public void deactivate() {
        restoreFrameRate();
        restoreAntiHunger();
        releaseSwimKeys();
        if (stowedElytraSlot >= 0 && mc.player != null && !mc.player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)
            && mc.player.getInventory().getStack(stowedElytraSlot).isOf(Items.ELYTRA)) InvUtils.move().from(stowedElytraSlot).toArmor(2);
        stowedElytraSlot = -1;
        releaseForward();
        TerrainProvider tp = TerrainProvider.current();
        if (tp != null) tp.clearHeading();
        NativePathfinderBackend.clearGoal();
        closePlanner();
        pathUsesPrediction = false;
        search = null;
        if (job != null) job.cancel = true; // (nothing looks at it any more)
        job = null;
        path = new ArrayList<>();
        // (they held on to the whole world, and to the long route's map, until the next flight)
        hpWorld = null;
        space.clear();
        guideLineOf = progressBy = null;
        guideLineFrom = null;
        if (m.weEnabledVf && vf != null && vf.isActive() && mc.player != null && mc.player.isOnGround()) vf.toggle();
        m.weEnabledVf = false;
    }

    private void releaseForward() {
        if (!holdingForward) return;
        holdingForward = false;
        KeyBinding fwd = mc.options.forwardKey;
        fwd.setPressed(Input.isPressed(fwd));
    }

    // what the steering remembers there may be only what was predicted (it ran into the difference, or stopped short of it)
    @Override
    public void chunk(int chunkX, int chunkZ) {
        pilot.chunkCame(chunkX, chunkZ);
    }

    @Override
    public void block(int x, int y, int z) {
        pilot.changed(x, y, z);
    }

    @Override
    public void packet(PacketEvent.Receive event) {
        if (event.packet instanceof EntityDamageS2CPacket dp && mc.player != null && dp.entityId() == mc.player.getId()) {
            lastDamageType = dp.sourceType().getIdAsString() + (dp.sourcePosition().isPresent() ? "@" + v(dp.sourcePosition().get()) : "")
                + (dp.sourceCauseId() > 0 ? " cause#" + dp.sourceCauseId() : "");
            lastDamageAt = System.currentTimeMillis();
        }
        if (event.packet instanceof net.minecraft.network.packet.s2c.play.EntityTrackerUpdateS2CPacket tp && mc.player != null && tp.id() == mc.player.getId()) {
            for (var e : tp.trackedValues()) {
                if (e.id() == 0 && e.value() instanceof Byte fb) {
                    int g = (fb & 0x80) != 0 ? 1 : 0;
                    if (g != srvGlide) LOG.info("[VG] server says gliding={} (flags {}, client gliding={}, {} ticks after asking)", g == 1, Integer.toHexString(fb & 0xff), mc.player.isGliding(), mc.player.age - startSentAge);
                    srvGlide = g;
                    if (g == 1) srvSeenTrue = true;
                }
            }
        }
        if (!(event.packet instanceof PlayerPositionLookS2CPacket pk) || mc.player == null || vf == null) return;
        Vec3d toPos = pk.change().position();
        String rel = String.valueOf(pk.relatives());
        mc.execute(() -> {
            try {
                if (m.isActive() && mc.player != null && vf != null) onSetback(toPos, rel);
            }
            catch (Throwable t) {
                LOG.error("[VG] setback handling failed", t);
            }
        });
    }

    private void onSetback(Vec3d to, String relatives) {
        Vec3d at = mc.player.getEntityPos();
        dbgSetbacks++;
        snapshot("server setback #" + dbgSetbacks + " -> server pos " + v(to));
        {
            StringBuilder sb = new StringBuilder();
            int fast = 0, slow = 0;
            for (int i = 0; i < dtRing.length; i++) {
                float d = dtRing[(dtIdx + i) % dtRing.length]; // oldest first
                if (d < 30) fast++;
                if (d > 80) slow++;
                sb.append(Math.round(d)).append(' ');
            }
            LOG.info("[VG] tick spacing before setback #{} (ms, oldest first; {} short, {} long, paired={}, fps {}, server tps {}, {} s since its last tick): {}", dbgSetbacks, fast, slow, pairedTicks, mc.getCurrentFps(),
                String.format("%.1f", meteordevelopment.meteorclient.utils.world.TickRate.INSTANCE.getTickRate()),
                String.format("%.1f", meteordevelopment.meteorclient.utils.world.TickRate.INSTANCE.getTimeSinceLastTick()), sb.toString().trim());
        }
        LOG.info("[VG] SETBACK #{} phase={} gliding={} ticksSinceLast={} at=({}) server=({}) dist={} relatives={} vfMove=({}) ourMove=({}) sH={} cap={} vfStart={} vfH={} vfV={} yaw={} pitch={} travelYaw={} carrot=({}) setbackTicksLeft={} pathSize={} idx={} srvGlide={}",
            dbgSetbacks, phase, mc.player.isGliding(), ticksSinceSetback, v(at), v(to), String.format("%.2f", at.distanceTo(to)), relatives,
            v(dbgVfMove), v(dbgOurMove), String.format("%.2f", dbgSH), String.format("%.2f", setbackCap),
            vf.startSpeed.get(), vf.horizontalSpeed.get(), vf.verticalSpeed.get(),
            String.format("%.1f", mc.player.getYaw()), String.format("%.1f", mc.player.getPitch()), String.format("%.1f", travelYaw),
            dbgCarrot == null ? "none" : v(dbgCarrot), setbackTicks, path.size(), pathIdx, srvGlide);
        // the server pulled us back: hover a moment, then carry on from wherever we are now (slower)
        setbackTicks = setbackPause.get();
        ticksSinceSetback = 0;
        deBest = Double.NaN; // (the server moved us, not a dead end)
        deTrail.clear();
        mc.player.setVelocity(0, 0, 0);
        if (!mc.player.isGliding()) {
            // pulled back while on foot: the server doesn't accept where we're walking (a block it has that we don't see)
            if (mc.player.age - footSetbackAge > 100) footSetbacks = 0;
            footSetbackAge = mc.player.age;
            if (++footSetbacks == Tuning.i("foot.setbacks.max", 5)) {
                LOG.info("[VG] {} pull-backs on foot at ({}) - not walking on, taking off from here", footSetbacks, v(mc.player.getEntityPos()));
                m.warning("The server won't let the bot walk on here - taking off instead.");
                takeoffForce = Tuning.i("takeoff.force.ticks", 100) * 2;
                tunneling = false;
                noRoomTicks = 0;
                groundNudge = null;
                replanNow = true;
                footSetbacks = 0;
            }
        }
        // the pull-back also turns the camera to where the SERVER has us looking - straight down, because that's what we
        // tell it while gliding. Put the player's own view back.
        if (!Float.isNaN(camYaw) && Tuning.b("setback.keep.camera", true)) {
            mc.player.setYaw(camYaw);
            mc.player.setPitch(camPitch);
        }
        lastMovePos = null;
        curSpeed = 0;
        curV = 0;
        lastCmdSpeed = 0;
        lastCmd = Vec3d.ZERO;
        slowAfterSetback = Tuning.i("setback.slow.ticks", 0);
        if (slowOnSetback.get() && mc.player.isGliding()) {
            double floor = Math.max(1.0, vf.startSpeed.get());
            double now = Math.min(setbackCap, topSpeed());
            setbackCap = Math.max(floor, now * Tuning.d("setback.cut", 0.8));
            double nowV = Math.min(setbackCapV, Math.max(MIN_V, vf.verticalSpeed.get()));
            setbackCapV = Math.max(MIN_V, nowV * Tuning.d("setback.cut", 0.8));
        }
        if (mc.player.age - setbackMsgAge > 200) {
            setbackMsgAge = mc.player.age;
            if (setbackCap < 100) m.warning("Server pulled you back - slowing to %.0f blocks/second across, %.0f up/down.", setbackCap * 20, setbackCapV * 20);
            else m.warning("Server pulled you back.");
        }
    }

    /** "123456 blocks left, 9.8 blocks/s, ~3h 29m" (speed over the last minute). */
    @Override
    public String statusLine() {
        if (mc.player == null) return "";
        Vec3d p = mc.player.getEntityPos();
        double left = Math.hypot(targetX.get() + 0.5 - p.x, targetZ.get() + 0.5 - p.z);
        String s = String.format("%.0f blocks left", left);
        if (phase == Phase.Landing) return s + ", landing";
        double[] first = progress.peekFirst();
        if (first != null && mc.player.age - first[0] >= 200) {
            double perSec = (first[1] - left) / ((mc.player.age - first[0]) / 20.0);
            if (perSec > 0.1) {
                long secs = (long) (left / perSec);
                s += String.format(", %.1f blocks/s, ~%s", perSec, secs >= 3600 ? (secs / 3600) + "h " + (secs % 3600 / 60) + "m" : (secs / 60) + "m " + (secs % 60) + "s");
            }
            else s += ", not getting closer right now";
        }
        if (mineTarget != null) s += ", digging";
        return s;
    }

    @Override
    public String infoString() {
        if (mc.player == null) return null;
        if (phase == Phase.Landing) return "landing";
        Vec3d p = mc.player.getEntityPos();
        return String.format("%.0fm", Math.hypot(targetX.get() + 0.5 - p.x, targetZ.get() + 0.5 - p.z));
    }

    // ------------------------------------------------------------------ tick

    @Override
    public void tick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;
        TerrainProvider terrain = TerrainProvider.current();
        if (terrain != null) {
            terrain.setHeading(targetX.get() + 0.5 - mc.player.getX(), targetZ.get() + 0.5 - mc.player.getZ()); // predict towards the goal
            NativePathfinderBackend.setGoal(targetX.get() + 0.5, targetZ.get() + 0.5); // and let the native planner look for a way there
            if (terrain.takeInvalidation()) replanNow = true; // a prediction turned out wrong: plan again on what is known now
        }
        camYaw = mc.player.getYaw();
        camPitch = mc.player.getPitch();
        if (Tuning.b("fps.keep.minimized", true)) keepFrameRate();
        // how evenly are OUR ticks spaced? After a hitch the game runs the missed ticks back to back, and their movement
        // packets reach the server in one bunch - to the server that's several ticks' worth of movement in one
        long nowNano = System.nanoTime();
        tickDtMs = lastTickNano == 0 ? 50 : (nowNano - lastTickNano) / 1e6;
        lastTickNano = nowNano;
        dtRing[dtIdx++ % dtRing.length] = (float) tickDtMs;
        posRing[posIdx++ % posRing.length] = mc.player.getEntityPos();
        // The game at ~10 FPS (minimised window) runs two ticks per frame: the movement packets go out in pairs, and to the
        // server each pair is one tick moving twice as far / changing speed twice as fast. Fly at half pace while it lasts.
        int shortTicks = 0;
        for (int i = 1; i <= 20; i++) if (dtRing[((dtIdx - i) % dtRing.length + dtRing.length) % dtRing.length] < 30) shortTicks++;
        boolean nowPaired = shortTicks >= (pairedTicks ? 3 : 7) && Tuning.b("paired.adapt", true);
        if (nowPaired != pairedTicks) {
            pairedTicks = nowPaired;
            boolean minimised = false;
            try {
                minimised = mc.getWindow().isMinimized();
            }
            catch (Throwable ignored) {
            }
            LOG.info("[VG] ticks {} (fps {}, window minimised={})", nowPaired ? "are coming in pairs - flying at half pace" : "are even again - normal pace", mc.getCurrentFps(), minimised);
            if (nowPaired && mc.player.age - pairedWarnAge > 6000) {
                pairedWarnAge = mc.player.age;
                m.warning("The game is running at ~%d FPS%s: packets go out in bunches and the server pulls back more. Flying at half pace until the frame rate is back - keep the Minecraft window open (it can be behind other windows) for full speed.", mc.getCurrentFps(), minimised ? " (window minimised)" : "");
            }
        }
        if (ahSuspended && mc.player.age - lastGroundDigAge > Tuning.i("dig.truth.hold", 60)) restoreAntiHunger();

        if (mc.world.getRegistryKey() != dimension) {
            m.info("Changed dimension - stopping.");
            m.toggle();
            return;
        }
        if (!vf.isActive()) {
            m.info("VolytraFly was turned off - stopping.");
            m.weEnabledVf = false;
            m.toggle();
            return;
        }
        String vfMode = VolytraFlyModes.conflict(vf);
        if (vfMode != null) {
            m.warning("VolytraFly's %s was turned on - stopping.", vfMode);
            m.toggle();
            return;
        }
        updateGuide(mc.player.getEntityPos());
        // ---- prediction warm-up: stay on the ground while the corridor ahead is generated, so the first path already uses it
        if (warmupTicks > 0) {
            TerrainProvider tpw = TerrainProvider.current();
            // (in lava, burning or being hit: no standing around - everything that deals with that comes after this)
            boolean trouble = mc.player.isInLava() || mc.player.isOnFire() || mc.player.hurtTime > 0;
            boolean falling = !mc.player.isOnGround() && mc.player.fallDistance > 1; // (walked off an edge meanwhile)
            if (mc.player.isGliding() || trouble || falling || tpw == null || tpw.disabledReason() != null) warmupTicks = 0;
            else {
                warmupTicks--;
                if (warmupTicks == 0) {
                    LOG.info("[VG] prediction warm-up done: corridor {} chunks ahead", tpw.reachChunks());
                    resetRoute();
                    replanNow = true;
                }
                else return;
            }
        }
        // ---- damage: log every hit (type, where), and log out before dying
        // ---- fire resistance: lava allowed while there's time to spare; replan when that changes
        int fr = fireResTicks();
        boolean ok = Tuning.b("fireres.lava.paths", false) && fr > Tuning.i("fireres.path.ticks", 1500);
        if (ok != lavaOkNow) {
            lavaOkNow = ok;
            replanNow = true;
            LOG.info("[VG] fire resistance {} ({} ticks left) - lava {}", ok ? "on" : "off/ending", fr == Integer.MAX_VALUE ? "inf" : fr, ok ? "allowed" : "avoided");
        }

        float hp = mc.player.getHealth() + mc.player.getAbsorptionAmount();
        if (hpWorld != mc.world) {
            hpWorld = mc.world;
            lastHp = -1;
            resetAgeStamps();
        }
        if (lastHp >= 0 && hp < lastHp - 0.01f && System.currentTimeMillis() - lastDamageAt > 1500) {
            LOG.info("[VG] hp {} -> {} without a damage packet (absorption ended / resync) - not counted", String.format("%.1f", lastHp), String.format("%.1f", hp));
            lastHp = hp;
        }
        if (lastHp >= 0 && hp < lastHp - 0.01f) {
            float lost = lastHp - hp;
            damageTotalMilli += Math.round(lost * 1000);
            boolean fresh = System.currentTimeMillis() - lastDamageAt < 1500;
            LOG.info("[VG] DAMAGE -{} hp (now {}) type={} fire={} lava={} fall={} gliding={} hCollide={} vCollide={} speed={} total={}",
                String.format("%.1f", lost), String.format("%.1f", hp), fresh ? lastDamageType : "unknown(" + lastDamageType + ")",
                mc.player.isOnFire(), mc.player.isInLava(), String.format("%.1f", mc.player.fallDistance), mc.player.isGliding(),
                mc.player.horizontalCollision, mc.player.verticalCollision, String.format("%.2f", lastCmdSpeed),
                String.format("%.1f", damageTotalMilli / 1000.0));
            snapAge = -10000;
            snapshot("damage -" + String.format("%.1f", lost) + " " + (fresh ? lastDamageType : "?"));
            lastHurtAge = mc.player.age;
            if (fresh && (lastDamageType.contains("lava") || lastDamageType.contains("fire"))) logHeatSource();
        }
        lastHp = hp;
        if (hp <= Tuning.d("logout.hp", 8) && mc.player.age - lastHurtAge < 40 && !mc.player.isCreative()) {
            logoutPaused(String.format("Health down to %.1f and still taking damage (%s) - logged out to stay alive.", hp, lastDamageType));
            return;
        }

        if (lavaSwim()) {
            if (lavaTicks == 0 && mc.player.isInLava()) {
                m.warning("In lava - swimming out.");
                snapAge = -10000;
                snapshot("in lava");
            }
            if (mc.player.isInLava()) lavaTicks++;
            needBlock = true;
            if (phase != Phase.TakeOff) phase = Phase.TakeOff;
            search = null;
            lastHpKeep();
            return;
        }
        if (lavaTicks > 0 && !mc.player.isInLava()) {
            LOG.info("[VG] out of lava after {} ticks", lavaTicks);
            lavaTicks = 0;
            resetRoute();
        }
        if (!hasElytra()) {
            // not on - but is there one in the inventory? Put that on rather than calling the elytra gone.
            FindItemResult packed = InvUtils.find(st -> LivingEntity.canGlideWith(st, EquipmentSlot.CHEST), 0, 35);
            if (packed.found()) {
                InvUtils.move().from(packed.slot()).toArmor(2);
                stowedElytraSlot = -1;
                LOG.info("[VG] elytra wasn't on - put the one from slot {} back on", packed.slot());
                lastHpKeep();
                return;
            }
            if (!mc.player.isOnGround()) {
                logoutPaused("Elytra gone mid-air - logged out before the fall.");
                return;
            }
            m.error("No elytra on - stopping.");
            if (emergencyLanding) logoutPaused("Elytra gone, no spare - logged out on the ground.");
            else m.toggle();
            return;
        }
        // ---- lava: never just stop - climb out (up, or back along the path), keep trying
        if (mc.player.isInLava()) {
            if (lavaTicks == 0) {
                m.warning("In lava - climbing out.");
                snapAge = -10000;
                snapshot("in lava");
            }
            lavaTicks++;
            if (lavaTicks % 20 == 0) replanNow = true;
        }
        else if (lavaTicks > 0) {
            LOG.info("[VG] out of lava after {} ticks", lavaTicks);
            lavaTicks = 0;
            replanNow = true;
        }
        if (mc.player.isTouchingWater()) {
            m.warning("In water - stopping (the elytra can't fly in water).");
            if (emergencyLanding) logoutPaused("Elytra worn out, no spare - came down in water and logged out.");
            else m.toggle();
            return;
        }

        if (mc.player.age % 20 == 0) {
            if (mc.player.age % 20 == 0) LOG.info("[VG] dig mode={} creep={} stall={} mineTarget={} mineTicks={} speed={} target={} clearAhead={} vSpeed={} capV={} dvLimited={} hardBrakes={} wallClips={}",
            mineModeTicks, creepTicks, stallTicks, mineTarget, mineTicks, String.format("%.2f", curSpeed),
            String.format("%.2f", dbgTargetSpeed), String.format("%.1f", dbgClearAhead), String.format("%.2f", curV), String.format("%.2f", setbackCapV), dvLimited, hardBrakes, wallClips);
        if (mc.player.age % 20 == 0) LOG.info("[VG] tick phase={} gliding={} onGround={} pos=({}) vel=({}) vfMove=({}) ourMove=({}) sH={} cap={} setbackTicks={} path={}/{} reachesGoal={} frontier={} search={} noProgress={} strikes={} fwdHeld={} vfOn={}",
                phase, mc.player.isGliding(), mc.player.isOnGround(), v(mc.player.getEntityPos()), v(mc.player.getVelocity()),
                v(dbgVfMove), v(dbgOurMove), String.format("%.2f", dbgSH), String.format("%.2f", setbackCap), setbackTicks,
                pathIdx, path.size(), pathReachesGoal, pathEndsAtFrontier, search != null, noProgressTicks, stuckStrikes,
                mc.options.forwardKey.isPressed(), vf.isActive());
        }
        if (mc.player.age % 200 == 0 && pilotCalls > 0) {
            LOG.info("[VG] steering: {} ms per tick, {} bricks of blocks looked at; long route: {}", String.format("%.2f", pilotNanos / 1e6 / pilotCalls), pilot.bricks(),
                planner == null ? "off" : routeLine());
            pilotNanos = pilotCalls = 0;
        }
        if (mc.player.age % 20 == 0) {
            Vec3d pp = mc.player.getEntityPos();
            progress.addLast(new double[] {mc.player.age, Math.hypot(targetX.get() + 0.5 - pp.x, targetZ.get() + 0.5 - pp.z)});
            while (progress.size() > 61) progress.pollFirst();
        }
        if (setbackTicks > 0) setbackTicks--;
        if (mineModeTicks > 0) mineModeTicks--;
        if (creepTicks > 0) creepTicks--;
        int recoverEvery = Math.max(1, Tuning.i("setback.recover.ticks", 100));
        if (++ticksSinceSetback % recoverEvery == 0 && setbackCapV != Double.POSITIVE_INFINITY) {
            setbackCapV *= Tuning.d("setback.recover", 1.15);
            if (setbackCapV >= Math.max(vf.verticalSpeed.get(), MIN_V)) setbackCapV = Double.POSITIVE_INFINITY;
        }
        if (ticksSinceSetback % recoverEvery == 0 && setbackCap != Double.POSITIVE_INFINITY) {
            setbackCap *= Tuning.d("setback.recover", 1.15); // no rubberbands for a while: creep back up
            if (setbackCap >= Math.max(topSpeed(), 1)) setbackCap = Double.POSITIVE_INFINITY;
        }
        if (swapCooldown > 0) swapCooldown--;
        // (another goal: the long route in hand is still the old one's, so nothing more this tick)
        if (!checkElytra(false) || !updateGoal()) return;

        // The elytra just closed in mid-air (the server closes it with every pull-back): our velocity is whatever the
        // glide physics left in it while we were steering by hand - several blocks a tick. Left alone it flings us away
        // from where the server has us before the elytra is open again; the server rejects that, opens the elytra at ITS
        // position, and pulls us back again as soon as we move. Fall from rest instead.
        boolean glNow = mc.player.isGliding();
        if (!glNow && !mc.player.isOnGround() && !mc.player.isInLava() && !mc.player.isTouchingWater() && stowedElytraSlot < 0 && Tuning.b("air.drop.velocity", true)) {
            Vec3d vel = mc.player.getVelocity();
            double hv = Math.hypot(vel.x, vel.z);
            if (glidingLastTick || hv > Tuning.d("air.drift.max", 0.05)) {
                if (glidingLastTick && (hv > 0.3 || vel.y < -0.5)) LOG.info("[VG] elytra closed at ({}) - dropped the leftover velocity ({})", v(mc.player.getEntityPos()), v(vel));
                mc.player.setVelocity(0, glidingLastTick ? MathHelper.clamp(vel.y, -0.1, 0) : vel.y, 0);
            }
        }
        glidingLastTick = glNow;
        // opening the elytra is two steps: the tick before, we started gliding on our side only, so that the movement
        // packet in between told the server the truth about "on ground" (NoFall says "on ground" while falling fast,
        // and the server refuses to open an elytra for someone on the ground - without telling us)
        if (pendingStartAge >= 0 && mc.player.age > pendingStartAge) {
            if (mc.player.isGliding() && mc.player.isInLava()) {
                mc.player.stopGliding(); // dropped into lava in the tick between: never ask the server to open it in there
                LOG.info("[VG] elytra: not opening - in lava");
            }
            else if (mc.player.isGliding()) {
                mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
                startSentAge = mc.player.age;
                if (srvGlide != 1) srvGlide = 0;
                LOG.info("[VG] elytra: open sent at ({}) vy={} fall={}", v(mc.player.getEntityPos()), String.format("%.2f", mc.player.getVelocity().y), String.format("%.1f", mc.player.fallDistance));
            }
            pendingStartAge = -1;
        }
        // we think we're gliding but the server never confirmed it: every move would be pulled back. Close it here too
        // and open it again properly.
        if (mc.player.isGliding() && srvGlide == 0 && srvSeenTrue && pendingStartAge < 0 && Tuning.b("glide.desync.fix", true)
            && mc.player.age - startSentAge > Tuning.i("glide.confirm.ticks", 20)) {
            desyncFixes++;
            LOG.info("[VG] glide desync #{} at ({}): the server doesn't have us gliding - closing the elytra here and opening it again", desyncFixes, v(mc.player.getEntityPos()));
            mc.player.stopGliding();
            startSentAge = mc.player.age;
        }

        boolean gliding = mc.player.isGliding();
        Vec3d pos = mc.player.getEntityPos();

        if (gliding && phase == Phase.Flying && lastMoveEventAge >= 0 && mc.player.age - lastMoveEventAge > 1) {
            history.addLast("t" + mc.player.age + " NO MOVE EVENT since t" + lastMoveEventAge + " pos(" + v(pos) + ")");
            while (history.size() > 40) history.pollFirst();
        }
        if (mending) updateMend(pos, gliding);
        if (digging != null && !FlightPathfinder.blocks(mc.world, digging, mc.world.getBlockState(digging))) {
            boolean byServer = pendingBreak.containsKey(digging.asLong());
            brokeAge.put(digging.asLong(), byServer ? mc.player.age - 1000 : mc.player.age);
            pilot.changed(digging.getX(), digging.getY(), digging.getZ());
            if (!byServer) lastBrokeAge = mc.player.age;
            digging = null;
            if (pendingBreak.size() > 200) pendingBreak.clear();
        }
        if (brokeAge.size() > 400) brokeAge.clear();
        updateMining(pos, gliding);
        updateDigOut(pos, gliding);
        if (autoDig && gliding) dugOut(pos);
        if (rotate.get() == Rotate.ServerOnly && gliding) {
            // the server simulates a vanilla glide from our look direction and deals fly-into-wall damage when THAT hits
            // something: looking straight up/down gives it no forward speed. Every gliding tick - also while hovering to
            // dig or mend (hovering with the camera's own direction cost 4 hp every 4 s).
            double simPitch = Tuning.d("sim.pitch", 90);
            Rotations.rotate(Float.isNaN(travelYaw) ? mc.player.getYaw() : travelYaw, simPitch < -90.5 ? mc.player.getPitch() : simPitch);
        }
        if (gliding && phase == Phase.Flying && !watchdog(pos)) return;

        // arrived?
        // (or already on the goal: a route of one node counts as none, so it hovered there and looked for a longer one for ever)
        if (phase == Phase.Flying && (pathReachesGoal && !path.isEmpty() && pos.distanceTo(path.getLast()) < 0.9
            || goalNode != null && pos.distanceTo(Vec3d.ofBottomCenter(goalNode).add(0, NODE_Y, 0)) < 0.9)) {
            if (arrive.get() == Arrive.Hover || hoverOnly) {
                if (emergencyLanding) { // (never hover on with an elytra that is about to break)
                    logoutPaused("Elytra worn out, no spare and nowhere safe to land at " + targetString() + " - logged out.");
                    return;
                }
                if (Pause.arrived(m)) return;
                if (hoverOnly) m.warning("Hovering above %s - nowhere safe to land there.", targetString());
                m.info("Arrived at %s.", targetString());
                m.toggle();
                if (logoutOnArrival.get()) logout("Arrived at " + targetString() + ".");
                return;
            }
            phase = Phase.Landing;
            landTicks = landStall = 0;
            landBest = Double.MAX_VALUE;
        }
        if (phase == Phase.Landing) {
            groundTicks = mc.player.isOnGround() ? groundTicks + 1 : 0;
            if (groundTicks == 0 && !landingStuck(pos)) return;
            if (groundTicks >= 2) {
                BlockPos b = mc.player.getBlockPos();
                m.info("Landed at %d %d %d.", b.getX(), b.getY(), b.getZ());
                if (emergencyLanding) {
                    logoutPaused(String.format("Elytra worn out, no spare - landed at %d %d %d and logged out.", b.getX(), b.getY(), b.getZ()));
                    return;
                }
                m.toggle();
                if (logoutOnArrival.get()) logout(String.format("Arrived at %d %d %d.", b.getX(), b.getY(), b.getZ()));
                return;
            }
        }

        // keep VolytraFly's forward held while we're flying a path; release it otherwise (or we'd walk)
        boolean wantForward = gliding && phase == Phase.Flying;
        if (wantForward) {
            holdingForward = true;
            mc.options.forwardKey.setPressed(true);
        }
        else releaseForward();

        if (!gliding && phase != Phase.Landing) takeOff();
        else if (gliding && phase == Phase.TakeOff) {
            phase = Phase.Flying;
            jumps = 0;
            takeoffFails = 0;
        }

        // path searching
        ticksSinceSearch++;
        if (retryIn > 0) retryIn--;
        if (holdSearchTicks > 0) holdSearchTicks--;
        if (keepsRoute()) checkRoute();
        // allow-nether-roof: straight at the goal while the way is clear - no path, no search
        boolean wasRoof = roofStraight;
        roofStraight = roofStraightOk(pos);
        if (roofStraight != wasRoof) LOG.info("[VG] nether roof: {}", roofStraight ? "straight at the goal" : "something in the way (or near the goal) - planning a path");
        if (!roofStraight) roofWaiting = false;
        if (roofChecks > 0 && (mc.player.age - roofStatAge >= 200 || mc.player.age < roofStatAge)) { // what the roof's look ahead costs (bench; a new player starts at age 0)
            roofStatAge = mc.player.age;
            LOG.info("[VG] roof checks: {} in 10 s, {} ms each on average, {} ms at most; {} ticks waiting for chunks", roofChecks,
                String.format(java.util.Locale.ROOT, "%.3f", roofNanos / 1e6 / roofChecks), String.format(java.util.Locale.ROOT, "%.3f", roofMaxNanos / 1e6), roofWaitTicks);
            roofChecks = roofNanos = roofMaxNanos = roofWaitTicks = 0;
        }
        if (roofStraight) {
            search = null;
            if (!path.isEmpty()) {
                path = new ArrayList<>();
                pathIdx = 0;
                pathReachesGoal = pathEndsAtFrontier = false;
            }
        }
        if (job != null && job.f != search) { // dropped or replaced: the worker lets it go
            job.cancel = true;
            job = null;
        }
        if (search != null) {
            FlightPathfinder.Status s;
            double gain;
            int expanded;
            if (Tuning.b("search.thread", true)) {
                // on its own thread: a whole core for it, and no frames lost while it runs
                if (job == null) {
                    job = new SearchJob(search);
                    try {
                        searchWorker.execute(job);
                        // with nothing to fly meanwhile: wait a moment, so that a quick one is used this tick. Else it can come with the
                        // next one (none of 480 searches in flight took less than this)
                        long until = path.isEmpty() ? System.nanoTime() + (long) (Tuning.d("search.thread.wait.ms", 2) * 1_000_000L) : 0;
                        while (until != 0 && job.status == FlightPathfinder.Status.RUNNING && System.nanoTime() < until) Thread.onSpinWait();
                    }
                    catch (java.util.concurrent.RejectedExecutionException e) {
                        job.status = FlightPathfinder.Status.FAILED;
                    }
                }
                s = job.status;
                gain = job.gain;
                expanded = job.expanded;
            }
            else {
                // hovering / about to run out of path: we're not flying anyway, so search harder
                boolean idle = path.isEmpty() || pathIdx >= path.size() - 3 || dbgOurMove.lengthSquared() < 1e-4;
                int ms = idle ? Math.max(computeMs.get(), Tuning.i("search.ms.idle", 20)) : computeMs.get();
                s = search.step(ms * 1_000_000L);
                gain = search.bestGain();
                expanded = search.expanded();
            }
            boolean finish = false;
            // don't sit there searching every cave: after 1.5 s (5 s when the destination is loaded) take the best so far
            // ...but only settle for "closest so far" if that actually gets us somewhere (else it's a dead-end pocket)
            if (s == FlightPathfinder.Status.RUNNING && ++searchTicks > (goalNode == null ? Tuning.i("search.ticks.partial", 30) : Tuning.i("search.ticks.goal", 100))
                && (gain >= Tuning.d("search.min.gain", 16) || searchTicks > Tuning.i("search.ticks.max", 160))) {
                if (job == null || !job.finish) LOG.info("[VG] search out of time after {} ticks ({} nodes) - using the closest so far", searchTicks, expanded);
                finish = true;
            }
            // enough for the next few seconds: the rest is planned from there on, knowing more
            if (s == FlightPathfinder.Status.RUNNING && goalNode == null && keepsRoute() && searchTicks >= Tuning.i("search.quick.ticks", 8)
                && gain >= Tuning.d("search.quick.gain", 150)) finish = true;
            if (finish) {
                if (job != null) job.finish = true; // (the answer comes a moment later)
                else s = search.finishNow();
            }
            if (s != FlightPathfinder.Status.RUNNING) {
                job = null;
                searchDone(s);
            }
        }
        else if (phase != Phase.Landing && retryIn == 0 && !roofStraight && needReplan(pos)) startSearch();
    }

    /** Flying straight at the goal on top of the Nether roof (allow-nether-roof), with no path. */
    private boolean roofStraight;

    /**
     * Can we fly straight at the goal along the roof? On top of it, flying, nothing else to do, not near the goal yet (there the
     * landing is planned as usual), and the way ahead clear for a while at this speed - with some more room to start again
     * than to keep going, so that it doesn't flip back and forth at the edge of something.
     */
    private boolean roofStraightOk(Vec3d pos) {
        roofRoom = Double.POSITIVE_INFINITY;
        roofFrom = pos;
        if (!m.onNetherRoof() || phase != Phase.Flying || !mc.player.isGliding() || emergencyLanding) return false;
        if (mending || digOutTarget != null || mineTarget != null || digHold != null || creepTicks > 0 || mc.player.isInLava()) return false;
        double dx = targetX.get() + 0.5 - pos.x, dz = targetZ.get() + 0.5 - pos.z, d = Math.hypot(dx, dz);
        double near = Math.max(Tuning.d("roof.near", 64), lastCmdSpeed * Tuning.d("roof.near.ticks", 10));
        if (d < near) return false;
        double look = Math.min(d, Math.max(Tuning.d("roof.look", 32), Math.max(lastCmdSpeed, 1) * Tuning.d("roof.look.ticks", 20)));
        double pad = hitboxPadding.get() + (roofStraight ? 0 : Tuning.d("roof.start.pad", 0.5));
        // the boxes clearLine sweeps: the hitbox with its padding, and the lava margin
        RoofLine.Box hit = new RoofLine.Box(0.3 + pad, Math.min(pad, Tuning.d("pad.below.max", 0.05)), 0.6 + pad);
        double lm = lavaOkNow ? 0 : pad <= 0.051 ? Tuning.d("lava.margin.tight", 0.7) : Tuning.d("lava.margin", 1.2);
        RoofLine.Box lava = lm > 0 ? new RoofLine.Box(0.3 + lm, lm, 0.6 + lm) : null;
        long t0 = System.nanoTime();
        RoofLine.Ahead a = RoofLine.sweep(pos.x, pos.y, pos.z, dx / d, dz / d, look, Math.max(pos.y, roofY()), hit, lava,
            Tuning.i("lava.fall.range", 24), waitForChunks.get(), roofWorld);
        long took = System.nanoTime() - t0;
        roofChecks++;
        roofNanos += took;
        roofMaxNanos = Math.max(roofMaxNanos, took);
        // something in the way: plan a path round it. A chunk that hasn't loaded: fly up to its edge and wait there (roofMove)
        if (a.stop() == RoofLine.Stop.BLOCK) return false;
        if (a.stop() == RoofLine.Stop.UNKNOWN) roofRoom = a.clear();
        return true;
    }

    /** RoofLine's view of the world: blocks as clearBox sees them, lava as lavaIn does. Chunk sections of nothing but air are skipped. */
    private final RoofLine.World roofWorld = new RoofLine.World() {
        @Override
        public boolean known(int cx, int cz) {
            return mc.world.getChunkManager().isChunkLoaded(cx, cz) && !(FlightPathfinder.EMPTY_IS_UNLOADED && TerrainProvider.isPlaceholder(mc.world, cx, cz));
        }

        @Override
        public boolean solid(int x, int z, int y0, int y1) {
            for (int y = y0; y <= y1; y++) {
                if (airSection(x, y, z)) {
                    y |= 15; // (and the rest of that section)
                    continue;
                }
                cpos.set(x, y, z);
                BlockState cs = mc.world.getBlockState(cpos);
                if (lavaOkNow && cs.getFluidState().isIn(FluidTags.LAVA) && cs.getCollisionShape(mc.world, cpos).isEmpty()) continue;
                if (FlightPathfinder.blocks(mc.world, cpos, cs)) return true;
            }
            return false;
        }

        @Override
        public boolean lava(int x, int z, int y0, int y1, int fall) {
            for (int y = y0; y <= y1; y++) {
                if (airSection(x, y, z)) {
                    y |= 15;
                    continue;
                }
                cpos.set(x, y, z);
                if (mc.world.getBlockState(cpos).getFluidState().isIn(FluidTags.LAVA)) return true;
            }
            // a lava fall coming down onto this column (nothing can be in a section of air)
            for (int y = y1 + 1; y <= y1 + fall; y = (y | 15) + 1) {
                if (!airSection(x, y, z)) return FlightPathfinder.lavaAbove(mc.world, x, y1, z, fall);
            }
            return false;
        }
    };

    /** Nothing but air in the chunk section of this block (unloaded chunks too: they read as air)? */
    private boolean airSection(int x, int y, int z) {
        WorldChunk c = mc.world.getChunk(x >> 4, z >> 4);
        ChunkSection[] sections = c.getSectionArray();
        int si = c.getSectionIndex(y);
        return si < 0 || si >= sections.length || sections[si] == null || sections[si].isEmpty();
    }

    /**
     * Roof flight with wait-for-chunks: how far it may go before a chunk that hasn't loaded (blocks along the way, from
     * roofFrom). Infinite when nothing like that is ahead.
     */
    private double roofRoom = Double.POSITIVE_INFINITY;
    private Vec3d roofFrom = Vec3d.ZERO;
    /** Held back this tick by a chunk that hasn't loaded yet (roof flight): waiting, not stuck. */
    private boolean roofWaiting;
    private long roofChecks, roofNanos, roofMaxNanos, roofWaitTicks;
    private int roofStatAge;

    /** Feet height to fly at over the roof (a block above the bedrock). */
    private double roofY() {
        return Volytone.ROOF_TOP + Tuning.d("roof.height", 1);
    }

    /** The move for flying straight along the roof: full speed at the goal, back up to roofY if we sank below it. */
    private Vec3d roofMove(Vec3d pos, double vTop, double vTopV) {
        roofWaiting = false;
        double dx = targetX.get() + 0.5 - pos.x, dz = targetZ.get() + 0.5 - pos.z, d = Math.hypot(dx, dz);
        if (d < 1e-6) return Vec3d.ZERO;
        double ux = dx / d, uz = dz / d, h = vTop;
        if (roofRoom != Double.POSITIVE_INFINITY) {
            // a chunk ahead hasn't loaded yet: up to its edge at most this tick (braking is free), and wait there
            double room = roofRoom - ((pos.x - roofFrom.x) * ux + (pos.z - roofFrom.z) * uz) - Tuning.d("roof.edge.margin", 0.3);
            if (room < h) {
                h = Math.max(0, room);
                roofWaiting = true;
                roofWaitTicks++;
            }
        }
        double vy = pos.y < roofY() ? Math.min(vTopV, roofY() - pos.y) : 0;
        dbgCarrot = new Vec3d(pos.x + ux * Math.min(d, 32), Math.max(pos.y, roofY()), pos.z + uz * Math.min(d, 32));
        dbgTargetSpeed = h;
        return new Vec3d(ux * h, vy, uz * h);
    }

    private static int durability(ItemStack s) {
        return s.getMaxDamage() - s.getDamage();
    }

    /** Swap a worn-out elytra / land before it breaks. False = stopped. */
    /**
     * The worn elytra: mend it, swap it, or land. False when this tick is over: the flight stopped or got another goal.
     *
     * @param starting the goto isn't under way yet, so there is nothing to keep of it
     */
    private boolean checkElytra(boolean starting) {
        ItemStack chest = mc.player.getEquippedStack(EquipmentSlot.CHEST);
        if (mendCooldown > 0) mendCooldown--;
        if (mending) return true;
        if (!chest.isOf(Items.ELYTRA) || !chest.isDamageable()) return true;
        int dur = durability(chest);
        if (mendWithXp.get() && dur <= mendAt.get() && mendCooldown == 0 && phase == Phase.Flying && mc.player.isGliding()
            && EnchantmentHelper.hasAnyEnchantmentsWith(chest, EnchantmentEffectComponentTypes.REPAIR_WITH_XP)
            && InvUtils.find(Items.EXPERIENCE_BOTTLE).found()) {
            mending = true;
            mendTicks = 0;
            throwCooldown = 0;
            m.info("Elytra at %d durability - mending it with XP bottles.", dur);
            return true;
        }
        if (dur > minDurability.get()) return true;
        if (swapCooldown > 0) return true;

        if (swapElytra.get()) {
            // the freshest spare (unbreakable ones count as best)
            int min = minDurability.get(), best = -1, bestDur = min * 2;
            for (int i = 0; i < 36; i++) {
                ItemStack st = mc.player.getInventory().getStack(i);
                if (!st.isOf(Items.ELYTRA)) continue;
                int d = st.isDamageable() ? durability(st) : Integer.MAX_VALUE;
                if (d > bestDur) {
                    best = i;
                    bestDur = d;
                }
            }
            if (best >= 0) {
                InvUtils.move().from(best).toArmor(2);
                swapCooldown = 20;
                m.info("Elytra at %d durability - put on a fresh one.", dur);
                return true;
            }
        }

        if (!mc.player.isGliding() && phase == Phase.TakeOff) {
            if (!mc.player.isOnGround()) return true; // closed in mid-air (a pull-back): it has to open again, worn or not
            if (emergencyLanding) { // down already
                BlockPos b = mc.player.getBlockPos();
                logoutPaused(String.format("Elytra worn out, no spare - came down at %d %d %d and logged out.", b.getX(), b.getY(), b.getZ()));
                return false;
            }
            m.error("Elytra is at %d durability and there's no spare - not taking off.", durability(chest));
            // (started in mid-jump, so it was taken, and a paused goto with it: keep it)
            if (starting || !Pause.pause(m, false)) m.toggle();
            return false;
        }
        if (emergencyLand.get() && !emergencyLanding && phase != Phase.Landing) {
            String was = Pause.breakOff(m); // (on the way back to a pause spot: the goal after it)
            Vec3d p = mc.player.getEntityPos();
            m.warning("Elytra at %d durability and no spare - landing here. Use .vgoto %s to carry on afterwards.", durability(chest), was);
            int x = MathHelper.floor(p.x), z = MathHelper.floor(p.z);
            m.goTo(x, null, z, x, null, z); // (through Volytone: the goal waypoint moves here too)
            emergencyLanding = true; // (after it: a new goal clears it)
            return false;
        }
        return true;
    }

    /** No real progress for 10 s: plan again; keeps happening with nothing to wait for = give up. */
    private boolean watchdog(Vec3d pos) {
        double d = wayLeft(pos);
        if (d < bestProgress - 2) {
            bestProgress = d;
            noProgressTicks = 0;
            stuckStrikes = 0;
            exemptTicks = 0;
            return true;
        }
        if (mending) return true;
        if (mineTarget != null || digOutTarget != null || tunneling) { // digging has its own time limits - but never hang on them
            if (++exemptTicks < Tuning.i("watchdog.exempt.ticks", 500)) return true;
            exemptTicks = 0;
            snapAge = -10000;
            snapshot("no progress for 25 s while digging - starting the route over");
            m.warning("No progress for 25 seconds while digging - starting the route over.");
            BlockPos bad = mineTarget != null ? mineTarget : digOutTarget;
            resetRoute();
            if (bad != null) noMine.add(bad.asLong());
            return true;
        }
        exemptTicks = 0;
        if (++noProgressTicks < Tuning.i("watchdog.ticks", 200)) return true;
        noProgressTicks = 0;
        replanNow = true;
        // (only the end of what is known: a chunk on the route that never comes must not switch this off)
        boolean atFrontierEnd = pathEndsAtFrontier && !path.isEmpty() && pos.distanceTo(path.getLast()) < 4
            || roofStraight && roofWaiting; // (on the roof, at the edge of a chunk that hasn't loaded yet)
        if (atFrontierEnd || setbackTicks > 0 || blockedIn) return true; // (blocked in: said so already, and it goes on looking)
        leaveGuide("no progress for 10 seconds");
        if (++stuckStrikes >= 4) {
            snapAge = -10000;
            snapshot("stuck 40 s - starting over");
            boolean again = stuckSpot != null && pos.distanceTo(stuckSpot) < 4;
            boolean waiting = waitingForChunks(pos, 4); // nothing to dig for, then
            // (right by the goal it may be the goal that is walled in, not us)
            boolean dig = digWhenStuck.get() && !waiting && (goalNode == null || pos.distanceTo(Vec3d.ofCenter(goalNode)) > Tuning.d("stuck.dig.goal", 48));
            stuckSpot = pos;
            stuckStrikes = 0;
            resetRoute();
            if (dig) {
                digOutAlone(pos);
                digSaid = true;
            }
            // the very place it started over last time: one more route from here won't do it either - dig straight out
            if (again && mayDig() && !waiting && startTunnel()) return true;
            m.warning("Stuck for 40 seconds - starting the route over%s.", mayDig() ? " (digging allowed)" : "");
            if (mayDig()) startDigging("Digging allowed while getting unstuck.");
            return true;
        }
        if (mayDig() && mineModeTicks == 0) {
            startDigging("Not getting any closer - planning a new route (digging through if there's no way around).");
            return true;
        }
        snapshot("not getting any closer (strike " + stuckStrikes + ")");
        m.warning("Not getting any closer - planning a new route.");
        return true;
    }

    /**
     * What is left of the way (blocks). With a long route that is what it still costs along it: round a mountain the straight
     * line to the goal gets longer for minutes. Two long routes can't be compared, so a new one only goes on counting from
     * where the last one was.
     */
    private double wayLeft(Vec3d pos) {
        double straight = goalNode != null ? pos.distanceTo(Vec3d.ofBottomCenter(goalNode)) : Math.hypot(targetX.get() + 0.5 - pos.x, targetZ.get() + 0.5 - pos.z);
        // but no detour takes minutes: if the goal itself hasn't come nearer in all that time, the long route leads round in circles
        if (straight < nearestYet - 2) {
            nearestYet = straight;
            nearestTicks = 0;
        }
        else if (guide != null && mineTarget == null && !mending && ++nearestTicks > Tuning.i("route.circle.ticks", 3600)) {
            nearestTicks = 0;
            leaveGuide("the goal came no nearer in 3 minutes");
        }

        int x = MathHelper.floor(pos.x), y = MathHelper.floor(pos.y + 0.05), z = MathHelper.floor(pos.z);
        boolean guided = guide != null && (goalNode == null || leadsToGoal(guide)) && guide.reachable(x, y, z);
        double d = straight;
        if (guided) {
            double left = guide.cost(x, y, z) / guide.perBlock();
            if (!progressGuided) progressBase = 0;
            else if (progressBy != guide) progressBase = progressLast - left;
            d = left + progressBase;
        }
        if (guided != progressGuided) bestProgress = d;
        progressGuided = guided;
        progressBy = guided ? guide : null;
        progressLast = d;
        return d;
    }

    /** The long route doesn't help here: find the way without it for a while. */
    private void leaveGuide(String why) {
        if (guide == null) return;
        guide = null;
        guideOffTicks = Tuning.i("route.off.ticks", 600);
        replanNow = true;
        LOG.info("[VG] without the long route for {} ticks: {}", guideOffTicks, why);
    }

    private boolean hasElytra() {
        return LivingEntity.canGlideWith(mc.player.getEquippedStack(EquipmentSlot.CHEST), EquipmentSlot.CHEST);
    }

    private boolean swimKeys;
    private boolean tunneling;
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap brokeAge = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    private int lastBrokeAge = -10000;
    private Vec3d digHold; // wait here: the block ahead was only just broken (the server may not have agreed yet)
    private Vec3d groundNudge; // a small walking step to apply in the move event (after other modules, e.g. Speed)
    private int centerTicks;
    private List<Vec3d> extendPath; // the path a running search is extending from its end (null: planning from where we are)
    private int extendIdx;
    private int trappedSearches;
    private double takeoffGroundY = Double.NaN, lastAirY = Double.NaN;
    private int airStuckTicks, noRoomTicks;
    private int stowedElytraSlot = -1, outOfLavaTicks;

    private void releaseSwimKeys() {
        if (!swimKeys) return;
        swimKeys = false;
        mc.options.jumpKey.setPressed(meteordevelopment.meteorclient.utils.misc.input.Input.isPressed(mc.options.jumpKey));
        mc.options.forwardKey.setPressed(meteordevelopment.meteorclient.utils.misc.input.Input.isPressed(mc.options.forwardKey));
    }

    private boolean glideBugged, wasGliding, exitStandable;
    private Vec3d bugAnchor;
    private int bugTicks, bugAnchorSetbacks, stowFailAge = -10000;

    /**
     * Everything we remember as "the player's age when...": the age starts again from 0 after a relog, and old stamps
     * from before it then lie about the past (dig() thought it had just broken a block - for ever; the low-health logout
     * thought we'd just been hurt). Called for a new world and when a flight starts.
     */
    private void resetAgeStamps() {
        pilotHitAge = -100000;
        blockedAge = -100000;
        lastHurtAge = lastBrokeAge = glideCloseAge = lavaLogAge = startSentAge = snapAge = setbackMsgAge = loopLogAge = tunnelEndAge = footSetbackAge
            = unplannedLogAge = pairedWarnAge = exitCacheAge = waitMsgAge = -100000;
        if (mc.player == null || instantOffAge > mc.player.age) instantOffAge = -100000; // (not in the same world: that minute goes on)
        pendingStartAge = -1;
        srvGlide = -1;
        srvSeenTrue = false; // (unknown again: trust our own glide flag until the server next says something)
        brokeAge.clear();
        pendingBreak.clear();
        pmTarget = null;
        digging = null;
        takeoffAnchor = null;
        takeoffStill = takeoffForce = footSetbacks = 0;
        needBlock = false;
        fireStep = null;
        wasGliding = glidingLastTick = mc.player != null && mc.player.isGliding();
        // back in mid-trouble (a relog while burning): the low-health logout must not wait for another hit
        if (mc.player != null && (mc.player.isOnFire() || mc.player.isInLava())
            && mc.player.getHealth() + mc.player.getAbsorptionAmount() <= Tuning.d("logout.hp", 8)) lastHurtAge = mc.player.age;
    }

    private Vec3d lavaAnchor;
    private int lavaStillTicks, glideCloseAge = -10000, lavaLogAge = -10000;

    /**
     * Lava without fire resistance, every tick. The rules, all of them:
     *  1. The elytra STAYS ON. (Taking it off to "reset" it made a full inventory and a relog each dangerous: the
     *     elytra could end up packed away with nothing to put it back on.)
     *  2. The elytra is never OPENED in lava - not by us (take-off checks it), not by VolytraFly's auto take-off (held jump
     *     key), not by the game itself (every new press of the jump key in mid-"air" opens it, lava or not: letting go of it
     *     one tick in six opened it ten times in 3 s). So the jump key stays up and we do what it does: swim upwards.
     *  3. Gliding and moving: nothing to do here - the move code flies to the nearest way out ("escaping").
     *  4. Gliding but stuck in the lava (a glide that was opened in here goes nowhere): CLOSE the glide the way VolytraFly
     *     does - a second "start" makes the server toggle it off - and swim.
     *  5. Not gliding: swim (up + forward) to the nearest place to stand, digging what's in the way - unless something
     *     is being eaten: Auto Gap / Auto Eat go first.
     * True while the swim is in charge of this tick.
     */
    private boolean lavaSwim() {
        boolean inLava = mc.player.isInLava(), gliding = mc.player.isGliding();
        Vec3d pos = mc.player.getEntityPos();
        stowedElytraSlot = -1; // (a packed elytra is put back on by the check in tick())

        if (!inLava || lavaOkNow) {
            wasGliding = gliding;
            lavaAnchor = null;
            lavaStillTicks = 0;
            // hopping out onto the shore: keep walking forward a moment, then hand over to the normal take-off. Jump comes
            // up AT ONCE: VolytraFly's auto take-off timer starts on a jump-key press and fires on the first tick, 8 or more
            // later, that finds the key down - left down across a hop it fired back in the lava.
            if (swimKeys) {
                mc.options.jumpKey.setPressed(false);
                if (mc.player.isOnGround() || gliding || lavaOkNow || ++outOfLavaTicks > Tuning.i("lava.hop.ticks", 8)) releaseSwimKeys();
            }
            return false;
        }
        outOfLavaTicks = 0;

        if (gliding) {
            boolean openedHere = !wasGliding;
            wasGliding = true;
            if (lavaAnchor == null || pos.distanceTo(lavaAnchor) > 1.0) {
                lavaAnchor = pos;
                lavaStillTicks = 0;
            }
            else lavaStillTicks++;
            if (!openedHere && lavaStillTicks <= Tuning.i("lava.still.ticks", 20)) {
                releaseSwimKeys();
                return false; // rule 3: flying out
            }
            // rule 4: always close it on our side; the server's side is closed below (rate-limited)
            if (mc.player.age - lavaLogAge > 20) {
                lavaLogAge = mc.player.age;
                LOG.info("[VG] lava: glide {} at ({}) - closing it and swimming (server gliding={})", openedHere ? "was opened in the lava" : "stuck for " + lavaStillTicks + " ticks", v(pos), srvGlide);
            }
            mc.player.stopGliding();
            pendingStartAge = -1;
            lavaAnchor = null;
            lavaStillTicks = 0;
        }
        wasGliding = false;
        // swimming, but the server still has a glide open (the one just closed here, or one VolytraFly opened): a second
        // "start" makes it toggle that off. Only when it really is open - to a server that has none, "start" would OPEN
        // one, in lava - and not more than once a second.
        if (srvGlide == 1 && mc.player.age - glideCloseAge > 20) {
            glideCloseAge = mc.player.age;
            mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
            LOG.info("[VG] lava: asked the server to close its glide");
        }

        // rule 5: swim
        Vec3d exit = lavaExit(pos);
        Vec3d aim = exit;
        if (exit == null || !exitStandable) {
            // no shore in reach: swim up to the surface, then along it towards where we're going
            double dx = targetX.get() + 0.5 - pos.x, dz = targetZ.get() + 0.5 - pos.z, l = Math.hypot(dx, dz);
            if (exit != null && exit.y > pos.y + 1.2) aim = exit;
            else if (l > 1) aim = new Vec3d(pos.x + dx / l * 6, pos.y, pos.z + dz / l * 6);
        }
        BlockPos dig = null;
        if (aim != null) {
            Vec3d d = aim.subtract(pos);
            double l = Math.hypot(d.x, d.z);
            if (l > 0.05) mc.player.setYaw((float) Math.toDegrees(Math.atan2(-d.x, d.z)));
            if (mc.player.horizontalCollision && l > 0.6) {
                for (double h : new double[] {1.0, 0.2}) {
                    BlockPos b = BlockPos.ofFloored(pos.x + d.x / l * 0.8, pos.y + h, pos.z + d.z / l * 0.8);
                    if (exitStandable && exit != null && b.getY() < MathHelper.floor(exit.y)) continue; // that's the shore itself
                    if (swimDiggable(b)) {
                        dig = b;
                        break;
                    }
                }
            }
        }
        if (dig == null && (aim == null || aim.y > pos.y + 1.5)) {
            BlockPos above = BlockPos.ofFloored(pos.x, pos.y + 1.9, pos.z);
            if (swimDiggable(above)) dig = above;
        }
        boolean eating = mc.player.isUsingItem() || mc.options.useKey.isPressed();
        if (dig != null && !eating) dig(dig);
        swimKeys = true;
        BlockPos feetCell = BlockPos.ofFloored(pos.x, pos.y + 0.1, pos.z);
        boolean submerged = !mc.world.getBlockState(feetCell).getFluidState().isEmpty();
        mc.options.jumpKey.setPressed(false); // (rule 2)
        if (submerged || aim == null || aim.y > pos.y + 0.6) {
            if (mc.player.isOnGround() && mc.player.getFluidHeight(FluidTags.LAVA) <= mc.player.getSwimHeight()) mc.player.jump();
            else mc.player.addVelocity(0, 0.04, 0); // LivingEntity.swimUpward
        }
        mc.options.forwardKey.setPressed(aim != null && Math.hypot(aim.x - pos.x, aim.z - pos.z) > 0.06);
        if (mc.player.age % 20 == 0) LOG.info("[VG] lava swim: pos=({}) exit={} standable={} dig={} eating={} onGround={} hp={}", v(pos), exit == null ? "none" : v(exit),
            exitStandable, dig, eating, mc.player.isOnGround(), String.format("%.1f", mc.player.getHealth()));
        return true;
    }

    /** Lava or something solid within n blocks below. */
    private boolean surfaceBelow(Vec3d pos, int n) {
        BlockPos.Mutable q = new BlockPos.Mutable();
        for (int i = 0; i <= n; i++) {
            q.set(MathHelper.floor(pos.x), MathHelper.floor(pos.y) - i, MathHelper.floor(pos.z));
            BlockState st = mc.world.getBlockState(q);
            if (!st.getFluidState().isEmpty() || !st.getCollisionShape(mc.world, q).isEmpty()) return true;
        }
        return false;
    }

    private void lastHpKeep() {
    }

    /** Dig-out rule when wedged: breakable, and no fluid above it or level with it on any side (below is fine). */
    private boolean stuckDiggable(BlockPos b) {
        BlockState st = mc.world.getBlockState(b);
        if (st.getCollisionShape(mc.world, b).isEmpty() || st.hasBlockEntity() || noMine.contains(b.asLong())) return false;
        float h = st.getHardness(mc.world, b);
        if (h < 0 || h >= 20) return false;
        for (BlockPos n : new BlockPos[] {b.up(), b.north(), b.south(), b.east(), b.west()}) {
            if (!mc.world.getBlockState(n).getFluidState().isEmpty()) return false;
        }
        return !(mc.world.getBlockState(b.up()).getBlock() instanceof net.minecraft.block.FallingBlock);
    }

    /** Is there room to open the elytra here: 3 clear blocks above the floor, 2 clear ahead, no lava touching. */
    private boolean roomToTakeOff(BlockPos feet) {
        for (int i = 0; i < 3; i++) {
            BlockPos c = feet.up(i);
            if (FlightPathfinder.blocks(mc.world, c, mc.world.getBlockState(c))) return false;
        }
        int open = 0;
        for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            BlockPos a = feet.offset(d).up();
            if (!FlightPathfinder.blocks(mc.world, a, mc.world.getBlockState(a)) && !FlightPathfinder.blocks(mc.world, a.up(), mc.world.getBlockState(a.up()))) open++;
        }
        return open >= 1;
    }

    /** The next block to dig to get take-off room here (up first, then towards where we're going); null if none. */
    private BlockPos roomDigTarget(BlockPos feet) {
        for (int i = 1; i <= 2; i++) if (stuckDiggable(feet.up(i))) return feet.up(i);
        double dx = targetX.get() + 0.5 - mc.player.getX(), dz = targetZ.get() + 0.5 - mc.player.getZ();
        net.minecraft.util.math.Direction first = Math.abs(dx) > Math.abs(dz)
            ? (dx > 0 ? net.minecraft.util.math.Direction.EAST : net.minecraft.util.math.Direction.WEST)
            : (dz > 0 ? net.minecraft.util.math.Direction.SOUTH : net.minecraft.util.math.Direction.NORTH);
        net.minecraft.util.math.Direction[] order = {first, first.rotateYClockwise(), first.rotateYCounterclockwise(), first.getOpposite()};
        for (net.minecraft.util.math.Direction d : order) {
            for (int i = 2; i >= 1; i--) {
                BlockPos c = feet.offset(d).up(i);
                if (stuckDiggable(c)) return c;
            }
        }
        return null;
    }

    private boolean swimDiggable(BlockPos b) {
        BlockState st = mc.world.getBlockState(b);
        if (st.getCollisionShape(mc.world, b).isEmpty() || st.hasBlockEntity()) return false;
        float h = st.getHardness(mc.world, b);
        return h >= 0 && h < 50 && !noMine.contains(b.asLong());
    }

    private Vec3d exitCache;
    private int exitCacheAge = -1000;

    /** Nearest open (no fluid, 2 high) spot within 12 blocks / 30 up, much preferring one you can stand on; null if none. */
    private Vec3d lavaExit(Vec3d pos) {
        if (mc.player.age - exitCacheAge < 20 && mc.player.age >= exitCacheAge) return exitCache;
        exitCacheAge = mc.player.age;
        BlockPos f = BlockPos.ofFloored(pos);
        BlockPos.Mutable q = new BlockPos.Mutable();
        Vec3d best = null;
        boolean bestStand = false;
        double bestScore = Double.MAX_VALUE;
        // how high the lava goes above us: a shore counts only if it is no more than a block above that surface (a ledge
        // 3 up and 2 away used to win - the swim then burrowed into the cliff under it, for ever)
        int surfaceY = f.getY();
        for (int up = 0; up < 30; up++) {
            q.set(f.getX(), f.getY() + up, f.getZ());
            if (!mc.world.getBlockState(q).getFluidState().isIn(FluidTags.LAVA)) break;
            surfaceY = f.getY() + up + 1;
        }
        for (int dy = -2; dy <= 30; dy++) {
            int r = dy >= -1 && dy <= 4 ? 28 : 12; // look further along our own level (the shore of a lava lake)
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    double dist = Math.sqrt(dx * dx + dz * dz + dy * dy);
                    if (dist + 0 >= bestScore) continue;
                    int x = f.getX() + dx, y = f.getY() + dy, z = f.getZ() + dz;
                    q.set(x, y, z);
                    BlockState a = mc.world.getBlockState(q);
                    if (!a.getFluidState().isEmpty() || !a.getCollisionShape(mc.world, q).isEmpty()) continue;
                    q.set(x, y + 1, z);
                    BlockState h = mc.world.getBlockState(q);
                    if (!h.getFluidState().isEmpty() || !h.getCollisionShape(mc.world, q).isEmpty()) continue;
                    q.set(x, y - 1, z);
                    BlockState below = mc.world.getBlockState(q);
                    boolean stand = below.getFluidState().isEmpty() && !below.getCollisionShape(mc.world, q).isEmpty() && y <= surfaceY + 1;
                    double score = dist + (stand ? 0 : Tuning.d("lava.exit.air.penalty", 40)) + (dy < 0 ? 4 : 0);
                    if (a.getBlock() instanceof net.minecraft.block.AbstractFireBlock) score += 6; // no place to take off from
                    if (stand) {
                        for (net.minecraft.util.math.Direction dd : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
                            q.set(x + dd.getOffsetX(), y, z + dd.getOffsetZ());
                            if (!mc.world.getBlockState(q).getFluidState().isEmpty()) {
                                score += 3;
                                break;
                            }
                        }
                    }
                    if (score < bestScore) {
                        bestScore = score;
                        best = new Vec3d(x + 0.5, y + 0.1, z + 0.5);
                        bestStand = stand;
                    }
                }
            }
        }
        exitCache = best;
        exitStandable = bestStand;
        return best;
    }

    /** Like clearLine but only solid blocks count (we're already in a fluid). */
    private boolean clearSolid(Vec3d a, Vec3d b) {
        Box box = new Box(a.x - 0.3, a.y, a.z - 0.3, a.x + 0.3, a.y + 0.6, a.z + 0.3);
        Vec3d d = b.subtract(a);
        int n = Math.max(1, (int) Math.ceil(d.length() / 0.3));
        BlockPos.Mutable q = new BlockPos.Mutable();
        for (int i = 1; i <= n; i++) {
            Box bb = box.offset(d.multiply(i / (double) n));
            for (int x = MathHelper.floor(bb.minX); x <= MathHelper.ceil(bb.maxX) - 1; x++)
                for (int y = MathHelper.floor(bb.minY); y <= MathHelper.ceil(bb.maxY) - 1; y++)
                    for (int z = MathHelper.floor(bb.minZ); z <= MathHelper.ceil(bb.maxZ) - 1; z++) {
                        q.set(x, y, z);
                        if (!mc.world.getBlockState(q).getCollisionShape(mc.world, q).isEmpty()) return false;
                    }
        }
        return true;
    }

    /** The last thing we touched was lava or a fire: no elytra before we've stood on a good block (6b6t doesn't open it). */
    private boolean needBlock;
    private int goodTicks;
    private BlockPos fireStep; // the cell we're walking to, out of the fire or to where there is room to take off

    /** Is any part of us in a fire? */
    private boolean standsInFire() {
        Box b = mc.player.getBoundingBox().contract(0.01);
        for (BlockPos q : BlockPos.iterate(MathHelper.floor(b.minX), MathHelper.floor(b.minY), MathHelper.floor(b.minZ),
            MathHelper.floor(b.maxX), MathHelper.floor(b.maxY), MathHelper.floor(b.maxZ))) {
            if (isFire(q)) return true;
        }
        return false;
    }

    private boolean isFire(BlockPos q) {
        return mc.world.getBlockState(q).getBlock() instanceof net.minecraft.block.AbstractFireBlock;
    }

    /** On the ground in a fire: walk to the nearest block without one; put it out when there is none. False: can't do either. */
    private boolean leaveFire() {
        BlockPos feet = BlockPos.ofFloored(mc.player.getX(), mc.player.getY() + 0.2, mc.player.getZ());
        fireStep = SafeGround.next(feet, Tuning.i("takeoff.fire.range", 8), new Ground(true));
        if (fireStep == null) {
            takeoffDoing = "in a fire with nowhere to go: putting it out";
            return isFire(feet) && dig(feet);
        }
        takeoffDoing = "walking out of the fire to " + fireStep.toShortString();
        if (fireStep.getY() > feet.getY()) mc.player.jump();
        walkToFireStep();
        return true;
    }

    /**
     * On the ground where it is too low to take off, and nothing to dig: walk to the nearest place with room. (It jumped on the
     * spot in there, and no new route could change that.) False: there is none.
     */
    private boolean leaveLowSpot(BlockPos feet) {
        fireStep = SafeGround.next(feet, Tuning.i("takeoff.room.range", 12), new Ground(false),
            p -> roomToTakeOff(p) && !FlightPathfinder.blocks(mc.world, p.up(3), mc.world.getBlockState(p.up(3))));
        if (fireStep == null) return false;
        takeoffDoing = "walking to where there is room, by " + fireStep.toShortString();
        if (fireStep.getY() > feet.getY()) mc.player.jump();
        walkToFireStep();
        return true;
    }

    /** The world, for someone on foot. */
    private final class Ground implements SafeGround.Cells {
        private final boolean throughFire;

        private Ground(boolean throughFire) {
            this.throughFire = throughFire;
        }

        @Override
        public boolean open(int x, int y, int z) {
            BlockPos q = new BlockPos(x, y, z);
            BlockState st = mc.world.getBlockState(q);
            return st.getFluidState().isEmpty() && st.getCollisionShape(mc.world, q).isEmpty() && (throughFire || !isFire(q));
        }

        @Override
        public boolean floor(int x, int y, int z) {
            BlockPos q = new BlockPos(x, y, z);
            return !mc.world.getBlockState(q).getCollisionShape(mc.world, q).isEmpty();
        }

        @Override
        public boolean fire(int x, int y, int z) {
            return isFire(new BlockPos(x, y, z));
        }
    }

    private void walkToFireStep() {
        double dx = fireStep.getX() + 0.5 - mc.player.getX(), dz = fireStep.getZ() + 0.5 - mc.player.getZ(), l = Math.hypot(dx, dz);
        if (l < 0.02) return;
        double sp = Math.min(Tuning.d("takeoff.fire.walk", 0.2), l);
        groundNudge = new Vec3d(dx / l * sp, 0, dz / l * sp);
    }

    private void takeOff() {
        if (phase != Phase.TakeOff) phase = Phase.TakeOff;
        if (takeoffWait > 0) takeoffWait--;
        // never just stand there: on the ground in one spot for 5 s -> say what we were doing, then plain jump-and-open
        Vec3d tp = mc.player.getEntityPos();
        // (1.5 blocks: shuffling half a block and being pulled back, three times a second for minutes, kept resetting a
        // 0.4-block anchor)
        if (takeoffAnchor != null && tp.distanceTo(takeoffAnchor) < Tuning.d("takeoff.stuck.radius", 1.5)) {
            if (mc.player.isOnGround()) takeoffStill++;
        }
        else {
            takeoffAnchor = tp;
            takeoffStill = 0;
        }
        if (takeoffStill > 0 && takeoffStill % 40 == 0 && mc.player.isOnGround()) LOG.info("[VG] takeoff: on the ground at ({}) for {} ticks - {}", v(tp), takeoffStill, takeoffDoing);
        if (takeoffStill == Tuning.i("takeoff.stuck.ticks", 60) && mc.player.isOnGround()) {
            takeoffStill++;
            snapAge = -10000;
            snapshot("standing still in take-off: " + takeoffDoing);
            m.warning("Standing still (%s) - just taking off.", takeoffDoing);
            takeoffForce = Tuning.i("takeoff.force.ticks", 100);
            tunneling = false;
            noRoomTicks = 0;
            replanNow = true;
        }
        if (takeoffForce > 0) takeoffForce--;
        boolean force = takeoffForce > 0;
        takeoffDoing = "nothing";
        if (Tuning.b("takeoff.block.only", true)) {
            boolean fire = standsInFire();
            goodTicks = !fire && mc.player.isOnGround() ? goodTicks + 1 : 0;
            if (fire) needBlock = true;
            if (fire && mc.player.isOnGround() && leaveFire()) return;
            if (needBlock && goodTicks > 0) {
                // give the server the time to see us here (or the fire gone)
                fireStep = null;
                if (goodTicks <= Tuning.i("takeoff.block.ticks", 5)) {
                    takeoffDoing = "standing on a good block before jumping";
                    return;
                }
                needBlock = false;
            }
            if (fireStep != null && !mc.player.isOnGround()) walkToFireStep(); // hopping up onto it
        }
        else needBlock = false;
        // no headroom to take off here (low tunnel / cave): walk along the path, digging, until there is
        if (mc.player.isOnGround()) {
            BlockPos fc = BlockPos.ofFloored(mc.player.getX(), mc.player.getY() + 0.2, mc.player.getZ());
            boolean roomHere = mc.world.isSpaceEmpty(mc.player, mc.player.getBoundingBox().stretch(0, 1.3, 0)) && roomToTakeOff(fc);
            noRoomTicks = roomHere ? 0 : noRoomTicks + 1;
        }
        boolean crawlingNow = mc.player.getBoundingBox().getLengthY() < 1.0;
        // On the ground with rock to dig within the next few steps of the route: stay on foot and dig through it (one hit
        // a block) rather than open 3 blocks of headroom, take off, dig one block in the air five times slower, have the
        // server close the elytra in the hole, land, and start again - which is what 20% of the time went on in solid
        // rock.
        boolean rockAhead = false;
        if (mc.player.isOnGround() && mayDig() && !force && Tuning.b("walk.rock.ahead", false) && path.size() - pathIdx > 1) {
            int i0 = nearestIndex(tp, Math.max(0, pathIdx - 4), Math.min(path.size(), pathIdx + 8));
            for (int k = i0 + 1; k <= Math.min(path.size() - 1, i0 + Tuning.i("walk.rock.nodes", 4)); k++) {
                BlockPos c = BlockPos.ofFloored(path.get(k));
                if (plannedMine.contains(c.asLong()) && FlightPathfinder.blocks(mc.world, c, mc.world.getBlockState(c))) {
                    rockAhead = true;
                    break;
                }
            }
        }
        // just dropped out of a glide onto the floor: stand still for a few ticks first. Setting off at once got every step
        // pulled back to where the glide had ended (a few centimetres up in the air) until the 5-pull-backs rule cut in.
        footTicks = mc.player.isOnGround() ? footTicks + 1 : 0;
        boolean settled = footTicks >= Tuning.i("walk.settle.ticks", 5);
        if (!settled && mc.player.isOnGround() && (tunneling || crawlingNow)) {
            takeoffDoing = "settling on the ground before walking";
            return;
        }
        if ((!force || crawlingNow) && (tunneling || crawlingNow || rockAhead || noRoomTicks > Tuning.i("walk.noroom.ticks", 20)) && mayDig() && mc.player.isOnGround() && walkTunnel()) {
            takeoffDoing = "walking the tunnel (path " + pathIdx + "/" + path.size() + ", tunneling=" + tunneling + ", crawling=" + crawlingNow + ", noRoom=" + noRoomTicks + ")";
            return;
        }
        if (crawlingNow) {
            takeoffDoing = "crawling: opening the block above";
            // in a 1-high gap and nothing to crawl along (the path goes up/down or has ended): don't try to fly from
            // here - open the block above so we can stand, the normal logic takes over from there
            if (mc.player.isOnGround()) {
                // what keeps us from standing up isn't always the block straight above: standing off-centre, it's the one
                // over the NEXT column (7 s on the ground, "opening the block above" - which was air)
                double px = mc.player.getX(), py = mc.player.getY(), pz = mc.player.getZ();
                BlockPos feetC = BlockPos.ofFloored(px, py + 0.2, pz);
                BlockPos t = null;
                for (BlockPos b : BlockPos.iterate(MathHelper.floor(px - 0.3), MathHelper.floor(py + 0.61), MathHelper.floor(pz - 0.3),
                    MathHelper.floor(px + 0.3), MathHelper.floor(py + 1.79), MathHelper.floor(pz + 0.3))) {
                    if (FlightPathfinder.blocks(mc.world, b, mc.world.getBlockState(b)) && stuckDiggable(b)) {
                        t = b.toImmutable();
                        break;
                    }
                }
                double cx = feetC.getX() + 0.5, cz = feetC.getZ() + 0.5, off = Math.hypot(cx - px, cz - pz);
                BlockPos over = feetC.up();
                if (!FlightPathfinder.blocks(mc.world, over, mc.world.getBlockState(over)) && off > 0.05) {
                    // our own column is open above: just get under it
                    double sp = Math.min(0.1, off);
                    groundNudge = new Vec3d((cx - px) / off * sp, 0, (cz - pz) / off * sp);
                    takeoffDoing = "crawling: moving under the open column";
                }
                else if (t != null && mayDig()) {
                    dig(t);
                    takeoffDoing = "crawling: digging " + t.toShortString() + " to stand up";
                }
                else takeoffDoing = "crawling: nothing overhead is safe to dig";
            }
            return;
        }

        if (mc.player.isOnGround()) {
            BlockPos feet = BlockPos.ofFloored(mc.player.getX(), mc.player.getY() + 0.2, mc.player.getZ());
            takeoffGroundY = mc.player.getY();
            Box body = mc.player.getBoundingBox();
            boolean headroom = mc.world.isSpaceEmpty(mc.player, body.stretch(0, 1.3, 0));
            // A low ceiling is no reason to dig: the elytra only needs us OFF the ground, and a hop of a few centimetres
            // under a 2-high ceiling is that. (Digging headroom before every take-off was the biggest single cause of
            // standing still: 7% of flight time.) One failed round of jumps and we dig after all.
            fireStep = null;
            boolean lowJump = (!headroom || !roomToTakeOff(feet)) && takeoffFails < 1 && Tuning.b("takeoff.low", false)
                && mc.world.isSpaceEmpty(mc.player, body.stretch(0, 0.15, 0));
            if ((!headroom || !roomToTakeOff(feet)) && !lowJump) {
                // small gap / something overhead: don't jump or open the elytra here
                // 1) our own cell has room and we're just standing off-centre under an overhang: step to its centre
                double cx = feet.getX() + 0.5, cz = feet.getZ() + 0.5, off = Math.hypot(cx - mc.player.getX(), cz - mc.player.getZ());
                Box centred = body.offset(cx - mc.player.getX(), 0, cz - mc.player.getZ());
                if (off > 0.05 && centerTicks < 60 && roomToTakeOff(feet) && mc.world.isSpaceEmpty(mc.player, centred.stretch(0, 1.3, 0))) {
                    double sp = Math.min(0.12, off);
                    groundNudge = new Vec3d((cx - mc.player.getX()) / off * sp, 0, (cz - mc.player.getZ()) / off * sp);
                    centerTicks++;
                    takeoffDoing = "stepping to the middle of the block";
                    return;
                }
                // 2) dig what's over our head (any block the body would hit on a jump), then towards where we're going
                if (mayDig()) {
                    BlockPos t = null;
                    Box up = body.stretch(0, 1.3, 0);
                    for (BlockPos b : BlockPos.iterate(MathHelper.floor(up.minX), MathHelper.floor(body.maxY), MathHelper.floor(up.minZ),
                        MathHelper.floor(up.maxX), MathHelper.floor(up.maxY), MathHelper.floor(up.maxZ))) {
                        if (stuckDiggable(b)) {
                            t = b.toImmutable();
                            break;
                        }
                    }
                    if (t == null) t = roomDigTarget(feet);
                    if (t != null && dig(t)) {
                        if (mc.player.age % 40 == 0) LOG.info("[VG] takeoff: no room at {} - digging {}", feet.toShortString(), t.toShortString());
                        takeoffDoing = "no headroom: digging " + t.toShortString();
                        return;
                    }
                }
                // 3) go to where there is room
                if (!force && !settled) {
                    takeoffDoing = "settling on the ground before walking";
                    return;
                }
                if (!force && leaveLowSpot(feet)) return;
                if (mc.player.age % 100 == 0) {
                    snapAge = -10000;
                    snapshot("no room to take off, nothing to dig");
                }
            }
            if (headroom) centerTicks = 0;
            if (takeoffWait == 0) {
                if (++jumps > 8) {
                    jumps = 0;
                    takeoffFails++;
                    m.warning("Couldn't take off after 8 tries (%d) - trying again%s.", takeoffFails, mayDig() ? ", digging upwards" : "");
                    snapAge = -10000;
                    snapshot("takeoff failed x" + takeoffFails);
                }
                BlockPos head = mc.player.getBlockPos().up(2);
                if (FlightPathfinder.blocks(mc.world, head, mc.world.getBlockState(head)) && lowCeilingWarned++ == 0) {
                    m.warning("Low ceiling - taking off may not work here.");
                }
                mc.player.jump();
                takeoffWait = 10;
                lowTakeoff = lowJump && Tuning.b("takeoff.low", false);
                takeoffDoing = "jumped (headroom=" + headroom + (lowJump ? ", low hop" : "") + ")";
            }
            else takeoffDoing = "waiting to jump";
        }
        else {
            // "in the air" but our height isn't changing: the server is holding us here (a block it has under our feet
            // that we don't see) and won't open the elytra - take off from it like from the ground
            double yNow = mc.player.getY();
            airStuckTicks = !Double.isNaN(lastAirY) && Math.abs(yNow - lastAirY) < 0.02 ? airStuckTicks + 1 : 0;
            lastAirY = yNow;
            if (airStuckTicks >= Tuning.i("takeoff.airstuck.ticks", 10) && !mc.player.isInLava()
                && mc.world.isSpaceEmpty(mc.player, new Box(mc.player.getX() - 0.3, mc.player.getY(), mc.player.getZ() - 0.3,
                    mc.player.getX() + 0.3, mc.player.getY() + 3.0, mc.player.getZ() + 0.3))) {
                airStuckTicks = 0;
                takeoffGroundY = yNow;
                takeoffWait = 10;
                mc.player.jump();
                LOG.info("[VG] takeoff: held in mid-air at ({}) - jumping off the unseen ground", v(mc.player.getEntityPos()));
                return;
            }
            // standing height (1.8) plus a little - with 2.5 here and 0.8 of air wanted below, a 3.1-high cave could never
            // satisfy both and the bot jumped on the spot for minutes; a failed round of jumps relaxes both
            double spaceH = takeoffFails >= 1 ? 1.0 : lowTakeoff ? 1.8 : Tuning.d("takeoff.space", 1.85);
            Box standing = new Box(mc.player.getX() - 0.3, mc.player.getY(), mc.player.getZ() - 0.3, mc.player.getX() + 0.3, mc.player.getY() + spaceH, mc.player.getZ() + 0.3);
            boolean space = mc.world.isSpaceEmpty(mc.player, standing);
            boolean falling = mc.player.getVelocity().y < 0, lava = mc.player.isInLava();
            // real air under our feet: opening the elytra a few centimetres above the ground (falling after the server
            // closed it) just puts us down on it, and the server closes the elytra of anyone touching the ground
            double clearBelow = -net.minecraft.entity.Entity.adjustMovementForCollisions(mc.player, new Vec3d(0, -1.0, 0), mc.player.getBoundingBox(), mc.world, java.util.List.of()).y;
            // ...and never right over lava: lava doesn't stop a fall, so "clear below" was true just above a pool, the
            // elytra opened there and we sank in with it open (which bugs the glide)
            // (lava BELOW only - lavaIn() also counts lava anywhere overhead, which blocked every take-off under a lava
            // ceiling for two minutes; and give up on the rule after a failed round of jumps)
            boolean lavaUnder = false;
            if (takeoffFails < 1) {
                Box bb = mc.player.getBoundingBox();
                BlockPos.Mutable q = new BlockPos.Mutable();
                int yTop = MathHelper.floor(bb.minY), yBot = MathHelper.floor(bb.minY - Tuning.d("takeoff.lava.below", 0));
                for (int lx = MathHelper.floor(bb.minX); lx <= MathHelper.floor(bb.maxX) && !lavaUnder; lx++) {
                    for (int lz = MathHelper.floor(bb.minZ); lz <= MathHelper.floor(bb.maxZ) && !lavaUnder; lz++) {
                        for (int ly = yTop; ly >= yBot; ly--) {
                            q.set(lx, ly, lz);
                            BlockState ls = mc.world.getBlockState(q);
                            if (ls.getFluidState().isIn(FluidTags.LAVA)) {
                                lavaUnder = true;
                                break;
                            }
                            if (!ls.getCollisionShape(mc.world, q).isEmpty()) break; // solid ground first: fine
                        }
                    }
                }
            }
            boolean room = clearBelow >= (takeoffFails >= 1 ? 0.4 : lowTakeoff ? Tuning.d("takeoff.low.air", 0.7) : Tuning.d("takeoff.min.air", 0.7)) && !lavaUnder;
            boolean tried = false, ok = false;
            // (a real fall is another matter, and so is having failed twice: then try it anyway)
            boolean offABlock = !needBlock || mc.player.fallDistance > 3 || takeoffFails >= 2;
            if (falling && takeoffWait <= (lowTakeoff ? 9 : 7) && !lava && room && space && offABlock) {
                // what vanilla does when you press jump in the air with an elytra on
                tried = true;
                if (srvGlide == 1 && Tuning.b("glide.desync.fix", true)) {
                    // the server still has us gliding: asking again would CLOSE it - just glide on our side too
                    mc.player.startGliding();
                    ok = true;
                    LOG.info("[VG] elytra: the server already has us gliding - joining it");
                }
                else {
                    ok = mc.player.checkGliding();
                    if (ok && Tuning.b("takeoff.two.step", true)) pendingStartAge = mc.player.age;
                    else if (ok) {
                        mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
                        startSentAge = mc.player.age;
                        if (srvGlide != 1) srvGlide = 0;
                    }
                }
            }
            if (Tuning.b("log.takeoff", false)) LOG.info("[VG] takeoff air: y={} vy={} wait={} lava={} room={} tried={} ok={} gliding={} chest={}",
                String.format("%.2f", mc.player.getY()), String.format("%.2f", mc.player.getVelocity().y), takeoffWait, lava, room, tried, ok,
                mc.player.isGliding(), mc.player.getEquippedStack(EquipmentSlot.CHEST).getItem());
        }
    }

    // ------------------------------------------------------------------ goal / search

    /** False when the goto was sent on to another goal instead. */
    private boolean updateGoal() {
        if (--goalCheckAge > 0) return true;
        goalCheckAge = 20;

        int tx = targetX.get(), tz = targetZ.get();
        BlockPos g = null;
        boolean hovering = hoverOnly;
        if (fixedGoal != null) {
            hoverOnly = false;
            g = fixedGoal;
        }
        else if (mc.world.getChunkManager().isChunkLoaded(tx >> 4, tz >> 4)) {
            hoverOnly = false;
            if (arrive.get() == Arrive.Hover) g = nearestOpen(tx, targetY.get(), tz);
            else {
                g = landingPlace(tx, tz);
                if (g == null && landPending) { // the long route is about to say where
                    goalCheckAge = 5;
                    hoverOnly = hovering;
                    return true;
                }
                if (g == null && hoverInstead != null) {
                    // no way to any landing spot: hover as close as we can get instead of digging to one (digging costs too much time)
                    g = hoverInstead;
                    hoverOnly = true;
                }
                else if (g == null) {
                    // water, lava, magma... - hover over it instead of landing on whatever is there
                    int y = mc.world.getDimension().hasCeiling() ? mc.player.getBlockY() : mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING, tx, tz) + 3;
                    g = nearestOpen(tx, y, tz);
                    hoverOnly = g != null;
                }
                else if (hovering && g.equals(goalNode)) hoverOnly = true; // (still that spot in the air: no place to land on)
            }
            // (flying back to where it was paused, and that spot is closed now: near enough)
            if (g == null && arrive.get() == Arrive.Hover && Pause.arrived(m)) return false;
            if (!landingWarned && (g == null || hoverOnly)) {
                landingWarned = true;
                if (g == null) m.warning(arrive.get() == Arrive.Hover ? "%s is inside blocks - pick another height." : "Nowhere to land or hover at %s.", targetString());
                else if (g == hoverInstead) m.warning("No way to any landing spot near %s - will hover at %d %d %d (%d blocks away) instead of digging.", targetString(),
                    g.getX(), g.getY(), g.getZ(), Math.round(Math.hypot(g.getX() - tx, g.getZ() - tz)));
                else m.warning("Nowhere safe to land near %s (water/lava?) - will hover above it.", targetString());
            }
        }
        if (g != null && !g.equals(goalNode)) {
            boolean first = goalNode == null;
            LOG.info("[VG] goal block {} (was {}), we are at {}", g.toShortString(), first ? "none" : goalNode.toShortString(), mc.player.getBlockPos().toShortString());
            goalNode = g;
            guideWaited = 0;
            if (keepsRoute() && path.size() - pathIdx > 3) {
                replanAhead = true;
                search = null; // it doesn't know where exactly to go
            }
            else {
                replanNow = true;
                // (with nothing to fly meanwhile: one begun a moment too early went through all the air there is, 3 s of hovering)
                if (path.isEmpty()) search = null;
            }
            if (first && arrive.get() == Arrive.Land) m.chatter("Landing spot: %d %d %d.", g.getX(), g.getY(), g.getZ());
            if (arrive.get() == Arrive.Land && !landingWarned && fixedGoal == null && Math.hypot(g.getX() - tx, g.getZ() - tz) > LAND_NEAR + 1) {
                landingWarned = true;
                m.warning("No way to a landing spot right at %s - landing %d blocks away.", targetString(), Math.round(Math.hypot(g.getX() - tx, g.getZ() - tz)));
            }
        }
        return true;
    }

    private BlockPos nearestOpen(int x, int y, int z) {
        for (int r = 0; r <= 4; r++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dy), Math.max(Math.abs(dx), Math.abs(dz))) != r) continue;
                        if (FlightPathfinder.open(mc.world, x + dx, y + dy, z + dz)) return new BlockPos(x + dx, y + dy, z + dz);
                    }
                }
            }
        }
        return null;
    }

    /** Landing spots up to this far from the destination are as good as any; up to LAND_FAR when there is no way to those. */
    private static final int LAND_NEAR = 8, LAND_FAR = 24;
    /** Landing spots it couldn't get down onto this trip (a hole too narrow for the hitbox and its margin...): not chosen again. */
    private final LongOpenHashSet badSpots = new LongOpenHashSet();
    /** Landing: ticks so far, ticks without getting closer to the spot, the closest yet, spots given up on. */
    private int landTicks, landStall, landFails;
    private double landBest;
    /** Where one could land around the destination (the long route finds out which is easiest to get to), and what is wrong with each. */
    private long[] landSpots;
    private float[] landCosts;
    private int landRadius = LAND_NEAR, landChunks, landAge, landWait, landNoWay;
    private boolean landPending;
    private RoutePlanner.Goal routeGoal;

    /**
     * Where to land near x z: at the spot the long route gets to most easily, of all those in every cave above and below the
     * destination. (The nearest one in height was now and then in a closed pocket, on top of the roof, or in a cave whose way in is
     * far off.) Null with {@link #landPending}: not known yet.
     */
    private BlockPos landingPlace(int x, int z) {
        landPending = false;
        if (hoverInstead != null) return null; // decided: hovering
        if (planner == null) return safeLandingNear(x, z, LAND_NEAR);
        int loaded = 0;
        for (int cx = x - landRadius >> 4; cx <= x + landRadius >> 4; cx++) {
            for (int cz = z - landRadius >> 4; cz <= z + landRadius >> 4; cz++) if (mc.world.getChunkManager().isChunkLoaded(cx, cz)) loaded++;
        }
        if (landSpots == null || loaded != landChunks || --landAge <= 0) {
            landChunks = loaded;
            findLandSpots(x, z);
            if (landSpots.length == 0 && landRadius < LAND_FAR) { // lava or a wall all around
                landRadius = LAND_FAR;
                findLandSpots(x, z);
            }
        }
        double far = Math.hypot(mc.player.getX() - x, mc.player.getZ() - z);
        boolean wait = far > 64 || ++landWait < 12;
        if (guide == null || !guide.isFor(landSpots)) { // switched off for a while, or still working on it
            if (goalNode != null) return goalNode;
            landPending = wait && guideOffTicks == 0;
            return landPending ? null : safeLandingNear(x, z, LAND_NEAR);
        }
        int px = mc.player.getBlockX(), py = MathHelper.floor(mc.player.getY() + 0.05), pz = mc.player.getBlockZ();
        long spot = guide.arrival(px, py, pz);
        if (spot != RouteField.NOWHERE) {
            landWait = landNoWay = 0;
            return BlockPos.fromLong(spot);
        }
        boolean known = !Double.isNaN(guide.extraAt(px, py, pz)) && guide.reachable(px, py, pz); // (not while squeezed into a gap)
        if (known && landRadius < LAND_FAR && ++landNoWay >= 3 && far < 120) {
            landRadius = LAND_FAR;
            findLandSpots(x, z);
            LOG.info("[VG] no way to any landing spot within {} blocks of {} {}: looking up to {} blocks away ({} spots)", LAND_NEAR, x, z, LAND_FAR, landSpots.length);
            landWait = 0;
        }
        if (known && landRadius >= LAND_FAR && !wait) {
            // no way to any of them, not even 24 blocks away: hover as close as we can get (digging there costs too much time)
            hoverInstead = hoverPlace(x, z, guide);
            if (hoverInstead != null) {
                LOG.info("[VG] no way to any landing spot near {} {}: hovering at {} instead of digging", x, z, hoverInstead.toShortString());
                return null;
            }
        }
        if (goalNode != null) return goalNode;
        landPending = wait;
        return wait ? null : safeLandingNear(x, z, LAND_NEAR); // dig, then
    }

    /** Where to hover when there is no way to any landing spot; null: not decided (yet). */
    private BlockPos hoverInstead;

    /**
     * The open place nearest x z (horizontally, then nearest our height) that the long route gets out of the same way as we do:
     * to the edge of the known terrain, not to a landing spot (that would be another cave, cut off from ours).
     */
    private BlockPos hoverPlace(int x, int z, RouteField f) {
        int bottom = mc.world.getBottomY() + 1, top = landingTop(), py = mc.player.getBlockY();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -LAND_FAR; dx <= LAND_FAR; dx++) {
            for (int dz = -LAND_FAR; dz <= LAND_FAR; dz++) {
                double d = Math.hypot(dx, dz);
                if (d > LAND_FAR || d * 1000 > bestD || !mc.world.getChunkManager().isChunkLoaded(x + dx >> 4, z + dz >> 4)) continue;
                for (int y = bottom; y < top; y++) {
                    double score = d * 1000 + Math.abs(y - py);
                    if (score >= bestD) continue;
                    if (!FlightPathfinder.open(mc.world, x + dx, y, z + dz) || !FlightPathfinder.open(mc.world, x + dx, y + 1, z + dz)) continue;
                    if (!f.reachable(x + dx, y, z + dz) || f.arrival(x + dx, y, z + dz) != RouteField.NOWHERE) continue;
                    best = new BlockPos(x + dx, y, z + dz);
                    bestD = score;
                }
            }
        }
        return best;
    }

    private void findLandSpots(int x, int z) {
        landAge = 15;
        LongArrayList spots = new LongArrayList();
        FloatArrayList costs = new FloatArrayList();
        int bottom = mc.world.getBottomY() + 1, top = landingTop();
        for (int dx = -landRadius; dx <= landRadius; dx++) {
            for (int dz = -landRadius; dz <= landRadius; dz++) {
                double d = Math.hypot(dx, dz);
                if (d > landRadius || !mc.world.getChunkManager().isChunkLoaded(x + dx >> 4, z + dz >> 4)) continue;
                for (int y = bottom; y <= top; y++) {
                    if (badSpots.contains(BlockPos.asLong(x + dx, y, z + dz)) || !standable(x + dx, y, z + dz) || !safeFloor(new BlockPos(x + dx, y - 1, z + dz))) continue;
                    spots.add(BlockPos.asLong(x + dx, y, z + dz));
                    costs.add((float) (d <= LAND_NEAR ? 3 * d : 3 * LAND_NEAR + 12 * (d - LAND_NEAR)));
                }
            }
        }
        long[] now = spots.toLongArray();
        if (java.util.Arrays.equals(now, landSpots)) return; // nothing new: the routes made for them stay good
        landSpots = now;
        landCosts = costs.toFloatArray();
    }

    /** What the long route should lead to; the same object as long as nothing changes. */
    private RoutePlanner.Goal routeGoal() {
        double x = targetX.get() + 0.5, z = targetZ.get() + 0.5, y = arrive.get() == Arrive.Hover ? targetY.get() : Double.NaN;
        long[] spots = null;
        float[] costs = null;
        if (arrive.get() == Arrive.Land && fixedGoal == null && !hoverOnly && landSpots != null && landSpots.length > 0) {
            spots = landSpots;
            costs = landCosts;
            if (goalNode != null) { // no changing our mind for a few blocks
                costs = landCosts.clone();
                long now = goalNode.asLong();
                for (int i = 0; i < costs.length; i++) if (spots[i] != now) costs[i] += 60;
            }
        }
        else if (goalNode != null) {
            spots = new long[] {goalNode.asLong()};
            costs = new float[1];
        }
        RoutePlanner.Goal g = routeGoal;
        if (g != null && g.x() == x && g.z() == z && Double.compare(g.y(), y) == 0 && (g.spots() == spots || spots != landSpots && java.util.Arrays.equals(g.spots(), spots))
            && java.util.Arrays.equals(g.costs(), costs)) return g;
        return routeGoal = new RoutePlanner.Goal(x, z, y, spots, costs);
    }

    /** Not above this feet height: under the Nether's roof the top of it is out of reach. */
    private int landingTop() {
        int top = mc.world.getTopYInclusive() - 1;
        if (!mc.world.getDimension().hasCeiling()) return top;
        int roof = mc.world.getBottomY() + mc.world.getDimension().logicalHeight();
        return mc.player.getBlockY() < roof ? Math.min(top, roof - 2) : top;
    }

    /** Closest safe landing spot within r blocks (horizontally) of x z, in each column the one nearest below us (then above). */
    private BlockPos safeLandingNear(int x, int z, int r) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                double dd = dx * dx + dz * dz;
                if (dd > r * r || dd >= bestD) continue;
                if (!mc.world.getChunkManager().isChunkLoaded((x + dx) >> 4, (z + dz) >> 4)) continue;
                BlockPos s = landingSpot(x + dx, z + dz);
                if (s != null && !badSpots.contains(s.asLong()) && safeFloor(s.down())) {
                    best = s;
                    bestD = dd;
                }
            }
        }
        return best;
    }

    private boolean safeFloor(BlockPos floor) {
        BlockState st = mc.world.getBlockState(floor);
        if (!st.getFluidState().isEmpty() || BAD_FLOOR.contains(st.getBlock())) return false;
        if (st.getCollisionShape(mc.world, floor).isEmpty()) return false;
        // not right next to lava / fire either
        BlockPos up = floor.up();
        for (BlockPos n : new BlockPos[] {up.north(), up.south(), up.east(), up.west()}) {
            BlockState ns = mc.world.getBlockState(n);
            FluidState fs = ns.getFluidState();
            if (fs.isIn(FluidTags.LAVA) || ns.isOf(Blocks.FIRE) || ns.isOf(Blocks.SOUL_FIRE)) return false;
        }
        return true;
    }

    /** First spot at x z where you can stand: open air with something solid under it. */
    private BlockPos landingSpot(int x, int z) {
        int bottom = mc.world.getBottomY(), top = landingTop();
        if (!mc.world.getDimension().hasCeiling()) {
            int y = mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING, x, z);
            return standable(x, y, z) ? new BlockPos(x, y, z) : null;
        }
        // Nether: the heightmap is the roof - look down from our height, then up
        int from = MathHelper.clamp(mc.player.getBlockY(), bottom + 1, top);
        for (int y = from; y > bottom; y--) if (standable(x, y, z)) return new BlockPos(x, y, z);
        for (int y = from + 1; y <= top; y++) if (standable(x, y, z)) return new BlockPos(x, y, z);
        return null;
    }

    private boolean standable(int x, int y, int z) {
        if (!FlightPathfinder.open(mc.world, x, y, z)) return false;
        BlockPos below = new BlockPos(x, y - 1, z);
        // (not under a lava fall: no route goes there)
        return !mc.world.getBlockState(below).getCollisionShape(mc.world, below).isEmpty() && !FlightPathfinder.lavaAbove(mc.world, x, y, z, 24);
    }

    private boolean leadsToGoal(RouteField f) {
        return f != null && f.arrival(mc.player.getBlockX(), MathHelper.floor(mc.player.getY() + 0.05), mc.player.getBlockZ()) == goalNode.asLong();
    }

    /** Blocks of path still ahead (up to 200). */
    private double wayAhead() {
        double left = 0;
        for (int i = Math.max(pathIdx, 0); i < path.size() - 1 && left < 200; i++) left += path.get(i).distanceTo(path.get(i + 1));
        return left;
    }

    /** The long route: kept up to date while flying (or about to fly) through the Nether's caves. */
    private void updateGuide(Vec3d pos) {
        if (guideOffTicks > 0) guideOffTicks--;
        if (mc.world.getRegistryKey() != World.NETHER || pos.y < 0 || pos.y >= PredictedChunk.HEIGHT - 1 || !Tuning.b("route.long", true)) {
            closePlanner();
            return;
        }
        if (planner == null) planner = new RoutePlanner();
        TerrainProvider tp = TerrainProvider.current();
        if (tp != null && tp.disabledReason() != null) tp = null;
        TerrainProvider.HALF_WIDTH = MathHelper.clamp(Tuning.i("predict.width", 9) / 2, 1, 16);
        TerrainProvider.LENGTH = MathHelper.clamp(Tuning.i("predict.length", 125), 4, 400);
        TerrainProvider.COARSE = Tuning.b("predict.coarse", false);
        TerrainProvider.COARSE_HALF = MathHelper.clamp(Tuning.i("predict.coarse.width", 33) / 2, 1, 40);
        TerrainProvider.COARSE_LENGTH = MathHelper.clamp(Tuning.i("predict.coarse.length", 80), 4, 400);
        TerrainProvider.COARSE_THREADS = MathHelper.clamp(Tuning.i("predict.coarse.threads", 2), 1, 4);
        dev.volytone.brain.route.FarMap.ADAPT = Tuning.i("route.far.adapt", 10);
        dev.volytone.brain.route.FarMap.ADAPT_MARGIN = Tuning.d("route.far.adapt.margin", 0.01);
        dev.volytone.brain.route.FarMap.ADAPT_CHECK = Tuning.b("route.far.adapt.check", false);
        planner.tick(mc.world, pos, mc.options.getClampedViewDistance() + 1, routeGoal(), tp,
            new RoutePlanner.Rules(wallAvoidance.get(), Math.max(0, Tuning.i("path.floor.clearance", 10)), Tuning.d("path.floor.weight", 0.5),
                Tuning.d("path.ceiling.weight", 0.3), Tuning.d("path.floor.touch", 15), Tuning.d("path.lava.cost", 20), Tuning.d("path.tight.cost", 40),
                Math.max(TerrainProvider.LENGTH, TerrainProvider.COARSE ? TerrainProvider.COARSE_LENGTH : 0) * 16 + 200, Tuning.i("route.every.ticks", 60),
                Tuning.d("route.unknown", 1), Tuning.d("route.leave", 10), Tuning.d("route.near", 300), Tuning.i("route.explore.ticks", 5), Tuning.i("route.most", 6000),
                Tuning.b("route.far", true) ? Tuning.d("route.far.length", 3000) : 0, Tuning.d("route.far.width", 1200) / 2));
        guide = guideOffTicks > 0 ? null : planner.field();
        watchDeadEnds(pos);
    }

    /**
     * Dead ends, as the long route can't see them: it goes by chunks, and finds a way through where there is none for the
     * blocks. Going back more than "route.deadend.back" blocks from the nearest point to the goal (not because the server
     * pulled us back), or coming back to where we were 10 to 40 s ago without getting any nearer since: that nearest point
     * was a dead end. The long route keeps away from it from then on, and more so each time it is found again.
     */
    private void watchDeadEnds(Vec3d pos) {
        if (planner == null || !Tuning.b("route.deadend", true) || phase != Phase.Flying || !mc.player.isGliding() || setbackTicks > 0 || ticksSinceSetback < 20) return;
        double d = Math.hypot(targetX.get() + 0.5 - pos.x, targetZ.get() + 0.5 - pos.z);
        if (d < Tuning.d("route.deadend.near", 200)) return; // (the way in to the goal itself)
        double radius = Tuning.d("route.deadend.radius", 32), cost = Tuning.d("route.deadend.cost", 80);
        if (Double.isNaN(deBest) || d < deBest) {
            deBest = d;
            deBestPos = pos;
            deArmed = true;
        }
        else if (deArmed && d - deBest > Tuning.d("route.deadend.back", 100)) {
            // (once: the way back out of it is no dead end - the next one only counts beyond this point)
            LOG.info("[VG] dead end at ({}): {} blocks back from there - the long route keeps away from it now ({} known)", v(deBestPos), Math.round(d - deBest), planner.deadEnds() + 1);
            planner.avoid(deBestPos.x, deBestPos.y, deBestPos.z, radius, cost, Tuning.b("route.deadend.now", true));
            deArmed = false;
            deTrail.clear();
            return;
        }
        int age = mc.player.age;
        if (deTrail.isEmpty() || age - deTrail.peekLast()[3] >= 20) {
            deTrail.addLast(new double[] {pos.x, pos.y, pos.z, age, deBest});
            while (age - deTrail.peekFirst()[3] > 40 * 20) deTrail.pollFirst();
        }
        double near = Tuning.d("route.loop.near", 10), gain = Tuning.d("route.loop.gain", 30);
        for (double[] t : deTrail) {
            if (age - t[3] < 10 * 20) break;
            if (Math.abs(pos.x - t[0]) > near || Math.abs(pos.z - t[2]) > near || pos.squaredDistanceTo(t[0], t[1], t[2]) > near * near || t[4] - deBest > gain) continue;
            LOG.info("[VG] going round in circles: back at ({}) after {} s - the long route keeps away from ({}) now ({} known)", v(pos), (age - (int) t[3]) / 20, v(deBestPos), planner.deadEnds() + 1);
            planner.avoid(deBestPos.x, deBestPos.y, deBestPos.z, radius, cost, Tuning.b("route.deadend.now", true));
            deArmed = false;
            deTrail.clear();
            replanNow = true;
            return;
        }
    }

    private void closePlanner() {
        if (planner != null) planner.close();
        planner = null;
        guide = null;
        guideLine = List.of();
    }

    /**
     * Keep a route as long as it is open, and only plan on from its end ("route.keep")? It used to be planned anew from where we
     * are every few seconds, in case something had changed: every time the turn just begun was the wrong one.
     */
    private boolean keepsRoute() {
        return !lavaOkNow && Tuning.b("route.keep", true);
    }

    /** Open for us, or expected to be in a chunk that hasn't loaded yet? */
    private boolean openAhead(int x, int y, int z) {
        if (TerrainProvider.realChunk(mc.world, x >> 4, z >> 4)) return FlightPathfinder.open(mc.world, x, y, z);
        TerrainProvider tp = TerrainProvider.current();
        return tp != null && tp.kindAt(x, y, z) == TerrainProvider.Kind.AIR && tp.kindAt(x, y + 1, z) == TerrainProvider.Kind.AIR;
    }

    /**
     * Is the rest of the route still open where its chunks have loaded by now? A few points of it per tick. Where it isn't the
     * good part is kept, and the search goes on from there.
     */
    private void checkRoute() {
        if (path.isEmpty() || tunneling || mineModeTicks > 0 || phase == Phase.Landing) return;
        for (int k = 0; k < 32; k++) {
            if (++checkIdx < pathIdx || checkIdx >= path.size()) {
                checkIdx = Math.max(0, pathIdx);
                if (k > 0) return;
            }
            BlockPos f = BlockPos.ofFloored(path.get(checkIdx));
            int x = f.getX(), y = f.getY(), z = f.getZ();
            if (!TerrainProvider.realChunk(mc.world, x >> 4, z >> 4) || FlightPathfinder.open(mc.world, x, y, z) || plannedMine.contains(f.asLong())) continue;
            if (allowLowGaps.get() && !FlightPathfinder.blocks(mc.world, f, mc.world.getBlockState(f))) continue; // only the head is: still fits
            int cut = checkIdx;
            for (double back = 0; cut > pathIdx + 1 && back < Tuning.d("route.cut.back", 20); cut--) back += path.get(cut).distanceTo(path.get(cut - 1));
            boolean news = mc.player.age - blockedAge > 40 || blockedChunk != ChunkPos.toLong(x >> 4, z >> 4);
            if (news) {
                blockedAge = mc.player.age;
                blockedChunk = ChunkPos.toLong(x >> 4, z >> 4);
                LOG.info("[VG] the route is blocked at {} {} {}, {} points ahead: {}", x, y, z, checkIdx - pathIdx, cut <= pathIdx + 3 ? "planning again" : "planning on from before that");
                if (planner != null) { // the long route doesn't know either
                    planner.changed(x >> 4, z >> 4);
                    holdSearchTicks = Tuning.i("route.hold.ticks", 14);
                }
            }
            if (extendPath == path && extendIdx >= cut) search = null;
            if (cut <= pathIdx + 3) {
                if (search == null) replanNow = true;
                return;
            }
            List<Vec3d> good = new ArrayList<>(path.subList(0, cut));
            if (extendPath == path) extendPath = good;
            path = good;
            pathReachesGoal = pathEndsAtFrontier = false;
            ticksSinceSearch = 100;
            checkIdx = pathIdx;
            return;
        }
    }

    private boolean needReplan(Vec3d pos) {
        if (tunneling && !path.isEmpty()) {
            if (pathIdx < path.size() - 2) return false; // digging our way out: don't swap the path
            tunneling = false;
            trappedSearches = 0;
            tunnelEndAge = mc.player.age;
            return true;
        }
        // the long route to this goal is about to be there: a first path without it may set off the wrong way
        if (planner != null && guideOffTicks == 0 && guideWaited < Tuning.i("route.wait.ticks", 30)
            && (goalNode == null ? path.isEmpty() && planner.late() : !leadsToGoal(guide) && (path.isEmpty() || wayAhead() > lastCmdSpeed * 20 + 20))) {
            guideWaited++;
            return false;
        }
        if (replanNow || replanAhead || path.isEmpty()) return true;
        boolean keep = keepsRoute();
        if (!keep) {
            // receding horizon: a route that rests on predicted terrain is planned again often, so that the real chunks - which
            // load as you fly - replace the guesses (and a wrong guess is dropped) long before you reach them
            if (pathUsesPrediction && ticksSinceSearch >= Tuning.i("predict.replan.ticks", 20)) return true;
            if (ticksSinceSearch >= Tuning.i("replan.ticks", 100)) return true; // new chunks / blocks since last time
        }
        if (pathEndsAtFrontier && ticksSinceSearch >= Tuning.i("frontier.replan.ticks", 5) && pos.distanceTo(path.getLast()) < Tuning.d("frontier.replan.distance", 24)) return true;
        if (!pathReachesGoal) {
            // partial path: plan the next piece before we get to its end
            double left = wayAhead();
            if (keep && goalNode == null && holdSearchTicks > 0 && planner != null && planner.late() && left > lastCmdSpeed * 20 + 20) return false; // a moment: see checkRoute()
            double early = Math.min(64, effectiveRadius() / 2.0);
            // (where the terrain after its end is known already: earlier, so that the steering always has a long way to look ahead)
            if (keep && (!pathEndsAtFrontier || pathUsesPrediction)) early = Math.max(early, Math.max(Tuning.d("route.early", 150), lastCmdSpeed * 35 + 30));
            if (left < early && ticksSinceSearch >= 10) return true;
        }
        return false;
    }

    private int effectiveRadius() {
        int view = Math.max(2, mc.options.getClampedViewDistance()) * 16 - 16;
        // Predict terrain on: the chunks past the render distance are answered by the prediction (or the roof), so the
        // search may reach as far as the predicted corridor goes - otherwise it would stop inside the loaded chunks and
        // never use a prediction. Steering still never enters an unloaded chunk (clearBox), so this only plans further.
        TerrainProvider tp = TerrainProvider.current();
        if (tp != null && tp.disabledReason() == null && Tuning.b("predict.extend.radius", true)) {
            view += Math.max(0, tp.reachChunks() - 1) * 16; // as far as the predicted corridor reaches now
        }
        return Math.max(32, Math.min(searchRadius.get(), view));
    }

    private void startSearch() {
        searchTicks = 0;
        boolean urgent = replanNow || path.isEmpty();
        replanNow = false;
        ticksSinceSearch = 0;

        BlockPos start = startBlock();
        // not urgent and still some way to fly: plan the NEXT piece from the end of the current path while we fly it,
        // instead of waiting at the end and planning from there
        extendPath = null;
        if (!urgent && Tuning.b("search.extend", true) && !tunneling && mineModeTicks == 0 && path.size() - pathIdx > 3) {
            int end = path.size() - 1;
            if (keepsRoute()) {
                // the last bit was planned without knowing what comes after it: leave it out. But not where we'll be past by the
                // time the search is done
                double keep = lastCmdSpeed * 36 + 20, out = Tuning.d("route.cut", 30);
                int first = pathIdx;
                for (double way = 0; first < path.size() - 1 && way < keep; first++) way += path.get(first).distanceTo(path.get(first + 1));
                if (replanAhead) end = first;
                else for (double way = 0; end > first && way < out; end--) way += path.get(end).distanceTo(path.get(end - 1));
            }
            for (int ei = end; ei >= Math.max(pathIdx + 2, end - 3); ei--) {
                BlockPos c = BlockPos.ofFloored(path.get(ei));
                if (openAhead(c.getX(), c.getY(), c.getZ())) {
                    start = c;
                    extendPath = path;
                    extendIdx = ei;
                    break;
                }
            }
        }
        replanAhead = false;
        int bottom = mc.world.getBottomY(), top = mc.world.getTopYInclusive() - 1;
        if (vf.limitMaxHeight.get()) top = Math.min(top, (int) Math.floor(vf.maxHeight.get()) - 1);

        double desiredY;
        double yWeight;
        double tripLeft = Math.hypot(targetX.get() + 0.5 - (start.getX() + 0.5), targetZ.get() + 0.5 - (start.getZ() + 0.5));
        FlightPathfinder.FLOOR_CLEARANCE = Math.max(0, Tuning.i("path.floor.clearance", 10));
        FlightPathfinder.FLOOR_WEIGHT = Tuning.d("path.floor.weight", 0.5);
        FlightPathfinder.CEILING_WEIGHT = Tuning.d("path.ceiling.weight", 0.3);
        FlightPathfinder.LAVA_COST = Tuning.d("path.lava.cost", 20);
        FlightPathfinder.FLOOR_TOUCH = Tuning.d("path.floor.touch", 15);
        FlightPathfinder.TIGHT_COST = Tuning.d("path.tight.cost", 40);
        FlightPathfinder.LAVA_OK_COST = Tuning.d("path.lavaok.cost", 6);
        FlightPathfinder.EMPTY_IS_UNLOADED = Tuning.b("nether.empty.unloaded", true);
        FlightPathfinder.GUIDED_WEIGHT = Tuning.d("route.weight", 2);
        FlightPathfinder.GUIDE_NEAR = Math.max(0, Tuning.i("route.guide.near", 2));
        FlightPathfinder.ROUGH = Tuning.b("route.guide.rough", true);
        FlightPathfinder.CUBES = Tuning.b("search.cubes", true);
        FlightPathfinder.CUBES_CHECK = Tuning.b("search.cubes.check", false);
        FlightPathfinder.CUBES_KEEP = Tuning.b("search.cubes.keep", false);
        dev.volytone.brain.terrain.gen.VanillaNetherGenerator.STRUCTURES = Tuning.b("predict.structures", true);
        dev.volytone.brain.terrain.gen.VanillaNetherGenerator.FAST_SURFACE = Tuning.b("predict.surface.fast", true);
        dev.volytone.brain.terrain.gen.VanillaNetherGenerator.CHECK_SURFACE = Tuning.b("predict.surface.check", false);
        dev.volytone.brain.terrain.gen.VanillaNetherGenerator.LOW = Math.max(0, Math.min(64, Tuning.i("predict.low", 32))) & ~15;
        dev.volytone.brain.terrain.gen.VanillaNetherGenerator.features(Tuning.b("predict.features", true));
        boolean onRoof = mc.world.getRegistryKey() == World.NETHER && start.getY() >= 128 && Tuning.b("nether.roof.stay", true);
        if (onRoof) {
            // On top of the Nether roof: stay up there. The cave cruise height (95) would pull every search down into the
            // bedrock, which is either blocked or (in a chunk that isn't loaded) unknown - the search then stopped a few
            // blocks ahead and the flight crawled.
            desiredY = MathHelper.clamp(Math.max(start.getY(), 129), bottom + 1, top - 1);
            yWeight = 0.5;
        }
        else if (mc.world.getDimension().hasCeiling() && tripLeft >= cruiseDistance.get()) {
            desiredY = MathHelper.clamp(Tuning.i("nether.cruise.y", 95), bottom + 1, top - 1);
            yWeight = Tuning.d("nether.cruise.weight", 0.3);
        }
        else if (mc.world.getDimension().hasCeiling() || tripLeft < cruiseDistance.get()) {
            desiredY = MathHelper.clamp(start.getY(), bottom + 1, top - 1);
            yWeight = 0.25;
        }
        else {
            desiredY = MathHelper.clamp(cruiseHeight.get(), bottom + 1, top - 1);
            yWeight = 1.0;
        }

        // hostile mobs within 64 blocks (the nearest 40): the search steers clear of them where it can
        try {
            java.util.ArrayList<net.minecraft.entity.Entity> mobs = new java.util.ArrayList<>();
            for (net.minecraft.entity.Entity e : mc.world.getEntities()) {
                if (e instanceof net.minecraft.entity.mob.HostileEntity && e.isAlive() && e.squaredDistanceTo(mc.player) < 64 * 64) mobs.add(e);
            }
            mobs.sort(java.util.Comparator.comparingDouble(e -> e.squaredDistanceTo(mc.player)));
            int nMobs = Math.min(mobs.size(), Tuning.i("path.mob.max", 40));
            double[] dg = new double[nMobs * 3];
            for (int mi = 0; mi < nMobs; mi++) {
                net.minecraft.entity.Entity e = mobs.get(mi);
                dg[mi * 3] = e.getX();
                dg[mi * 3 + 1] = e.getY() + e.getHeight() / 2;
                dg[mi * 3 + 2] = e.getZ();
            }
            FlightPathfinder.DANGERS = dg;
            FlightPathfinder.DANGER_RADIUS = Tuning.d("path.mob.radius", 5);
            FlightPathfinder.DANGER_COST = Tuning.d("path.mob.cost", 12);
        }
        catch (Throwable t) {
            FlightPathfinder.DANGERS = new double[0];
        }
        // Goal not loaded yet: the search only ends on the best node it can reach, and "best" is measured towards (tx, tz). The
        // native route (checked cell by cell against real / predicted terrain) says which way round the caves that is, so its
        // far point replaces the straight-line target. FlightPathfinder still decides every cell it flies through.
        double guideX = targetX.get() + 0.5, guideZ = targetZ.get() + 0.5;
        if (goalNode == null && guide == null && Tuning.b("native.guide", true)) {
            BlockPos g = NativePathfinderBackend.guide(mc.player.getEntityPos(), Tuning.d("native.guide.look", 1.5) * effectiveRadius());
            if (g != null) {
                guideX = g.getX() + 0.5;
                guideZ = g.getZ() + 0.5;
                LOG.info("[VG] search guided by the native route towards ({}, {}, {})", g.getX(), g.getY(), g.getZ());
            }
        }
        dev.volytone.brain.pathing.CubeCache.INSTANCE.trim(start.getX() >> 4, start.getZ() >> 4, 40); // (kept cubes far behind: forgotten)
        search = new FlightPathfinder(mc.world, start, goalNode, guideX, guideZ, desiredY, yWeight,
            effectiveRadius(), waitForChunks.get(), bottom, top, maxNodes.get(), wallAvoidance.get(), allowLowGaps.get(),
            mineModeTicks > 0 ? mineCost.get() : 0, new LongOpenHashSet(noMine)).lavaOk(lavaOkNow).terrain(TerrainProvider.current()).guide(mineModeTicks > 0 && goalNode != null ? null : guide); // (digging: straight through)
    }

    /** The cell to plan from: our own, or the nearest open one we can get into from here (see {@link StartCell}). */
    private BlockPos startBlock() {
        Vec3d p = mc.player.getEntityPos();
        boolean avoided = inAvoided(p); // in a fire every move touches what routes keep out of: only solid blocks count then
        return StartCell.pick(p, NODE_Y, new StartCell.Cells() {
            @Override
            public boolean open(int x, int y, int z) {
                return FlightPathfinder.open(mc.world, x, y, z);
            }

            @Override
            public boolean passable(int x, int y, int z) {
                BlockPos q = new BlockPos(x, y, z);
                return mc.world.getChunkManager().isChunkLoaded(x >> 4, z >> 4) && !FlightPathfinder.blocks(mc.world, q, mc.world.getBlockState(q));
            }
        }, (a, b) -> avoided ? clearSolid(a, b) : clearLine(a, b, -0.01));
    }

    /** Is the gliding hitbox in something without a collision box that routes keep out of (fire, a cobweb, a portal)? */
    private boolean inAvoided(Vec3d pos) {
        Box b = new Box(pos.x - 0.3, pos.y, pos.z - 0.3, pos.x + 0.3, pos.y + 0.6, pos.z + 0.3).contract(0.01);
        for (BlockPos q : BlockPos.iterate(MathHelper.floor(b.minX), MathHelper.floor(b.minY), MathHelper.floor(b.minZ),
            MathHelper.floor(b.maxX), MathHelper.floor(b.maxY), MathHelper.floor(b.maxZ))) {
            BlockState st = mc.world.getBlockState(q);
            if (st.getFluidState().isEmpty() && FlightPathfinder.blocks(mc.world, q, st) && st.getCollisionShape(mc.world, q).isEmpty()) return true;
        }
        return false;
    }

    /** Nothing to do but wait: at the end of what is known, or the route goes on into a chunk that hasn't really loaded. */
    private boolean waitingForChunks(Vec3d pos, double near) {
        if (path.isEmpty()) return false;
        if (pathEndsAtFrontier && pos.distanceTo(path.getLast()) < near) return true;
        if (!waitForChunks.get()) return false;
        for (int i = Math.max(0, pathIdx); i <= Math.min(path.size() - 1, pathIdx + 3); i++) {
            int cx = MathHelper.floor(path.get(i).x) >> 4, cz = MathHelper.floor(path.get(i).z) >> 4;
            if (!mc.world.getChunkManager().isChunkLoaded(cx, cz) || FlightPathfinder.EMPTY_IS_UNLOADED && TerrainProvider.isPlaceholder(mc.world, cx, cz)) return true;
        }
        return false;
    }

    private void searchDone(FlightPathfinder.Status s) {
        FlightPathfinder done = search;
        search = null;
        LOG.info("[VG] search {} expanded={} pathLen={} predicted={} radius={} guided={} ms={} jumps={} from=({}) kept={} keptColumns={}", s, done.expanded(), done.path().size(),
            done.predictedReads(), effectiveRadius(), done.guided(), String.format(java.util.Locale.ROOT, "%.1f", done.busyMs()), done.jumps(), v(mc.player.getEntityPos()), done.keptHits(), dev.volytone.brain.pathing.CubeCache.INSTANCE.size());
        if (FlightPathfinder.CUBES_CHECK && done.jumpErrors() > 0) LOG.warn("[VG] {} cube jumps would have cost something else block by block", done.jumpErrors());
        TerrainProvider tpDone = TerrainProvider.current();
        if (tpDone != null) tpDone.noteSearch(done.predictedReads(), effectiveRadius(), done.path().size());

        if (tunneling) return; // a search that was still running when we started tunnelling
        List<Vec3d> ext = extendPath;
        extendPath = null;
        if (ext != null && ext == path && keepsRoute() && pathIdx > extendIdx) {
            LOG.info("[VG] already past where the search was to go on from - searching again");
            return;
        }
        if (ext != null && (ext != path || s == FlightPathfinder.Status.FAILED || done.path().size() < 2
            || (s == FlightPathfinder.Status.PARTIAL && !done.endsAtFrontier() && done.bestGain() < Tuning.d("trapped.gain", 8)))) {
            if (ext == path && pathIdx >= path.size() - 6) replanNow = true; // nearly at the end and nothing beyond it: replan from here
            return;
        }
        if (s == FlightPathfinder.Status.FOUND && done.path().size() == 1) {
            // in the goal's block already, or right beside it: that last bit is the route (it counted as no way at all)
            path = new ArrayList<>(List.of(mc.player.getEntityPos(), Vec3d.ofBottomCenter(done.path().getFirst()).add(0, NODE_Y, 0)));
            pathReachesGoal = true;
            pathEndsAtFrontier = pathUsesPrediction = false;
            pathIdx = noCarrotTicks = ticksSinceSearch = failures = trappedSearches = 0;
            return;
        }
        boolean nowhere = s == FlightPathfinder.Status.FAILED || done.path().size() < 2
            || (s == FlightPathfinder.Status.PARTIAL && !done.endsAtFrontier() && done.bestGain() < Tuning.d("trapped.gain", 8));
        trappedSearches = nowhere ? trappedSearches + 1 : 0;
        if (noteWalledIn(nowhere && done.exhausted())) {
            startDigging(null); // (said when it has found where)
            return;
        }
        // (walled in, and not even digging finds a way: looking again won't change that)
        boolean sure = trappedSearches >= Tuning.i("trapped.searches", 2) || walledIn > 0 && done.digs();
        if (nowhere && sure && mayDig() && startTunnel()) return;
        if (blockedIn) { // (it goes on by itself once somebody opens it)
            retryIn = 20;
            replanNow = true;
            return;
        }
        if (s == FlightPathfinder.Status.FAILED || done.path().size() < 2) {
            if (mayDig() && mineModeTicks == 0) {
                startDigging("No way around - digging through.");
                return;
            }
            failures++;
            if (failures >= 8) {
                failures = 0;
                m.warning("Can't find a way from here yet - retrying%s.", mayDig() ? " with digging" : "");
                if (mayDig()) startDigging("Digging allowed: no route found.");
                retryIn = 40;
                return;
            }
            if (failures == 1 || failures % 3 == 0) m.warning("No way forward found yet (tried %d blocks), trying again...", done.expanded());
            retryIn = 20;
            replanNow = true;
            return;
        }

        // Just dug a tunnel to its end and the best route from here leads back the way we came (the end is still inside the
        // rock, so "closest reachable point" is somewhere behind us): don't walk the whole tunnel back - dig on. (40
        // blocks east in 33 s, then two minutes of walking back and forth in it.)
        if (mc.player.age - tunnelEndAge < Tuning.i("tunnel.end.window", 200) && mineThrough.get()) {
            BlockPos lastB = done.path().get(done.path().size() - 1);
            double gx = targetX.get() + 0.5, gz = targetZ.get() + 0.5;
            double dEnd = Math.hypot(gx - (lastB.getX() + 0.5), gz - (lastB.getZ() + 0.5));
            double dHere = Math.hypot(gx - mc.player.getX(), gz - mc.player.getZ());
            if (dEnd > dHere - Tuning.d("tunnel.end.gain", 16)) {
                LOG.info("[VG] the route from the tunnel's end gets no nearer ({} vs {} blocks from the destination) - tunnelling on", String.format("%.0f", dEnd), String.format("%.0f", dHere));
                if (startTunnel()) return;
            }
        }
        if (autoDig && !digSaid && done.digs()) {
            digSaid = true;
            m.warning("Walled in - digging out.");
        }
        failures = 0;
        ticksSinceSearch = 0;
        List<Vec3d> oldPath = path;
        int oldIdx = pathIdx;
        ArrayList<Vec3d> pts = new ArrayList<>(done.path().size());
        for (BlockPos b : done.path()) pts.add(new Vec3d(b.getX() + 0.5, b.getY() + NODE_Y, b.getZ() + 0.5));
        if (plannedMine.size() > 20000) plannedMine.clear();
        for (BlockPos b : done.path()) if (done.plannedMine(b)) plannedMine.add(b.asLong());
        boolean extended = false;
        if (ext != null && extendIdx < oldPath.size()) {
            int from = Math.max(0, oldIdx - 8);
            ArrayList<Vec3d> joined = new ArrayList<>(oldPath.subList(from, Math.max(from, extendIdx)));
            int keep = joined.size();
            // the new piece starts on the node the kept piece ends with: one node twice made "the next node" the spot we
            // were already on - nothing to fly to, and no stuck alarm either (10 s hover)
            while (!joined.isEmpty() && !pts.isEmpty() && joined.get(joined.size() - 1).distanceTo(pts.get(0)) < 0.01) pts.remove(0);
            joined.addAll(pts);
            pts = joined;
            extended = true;
            LOG.info("[VG] path extended: kept {} + {} new nodes", keep, pts.size() - keep);
        }
        path = pts;
        pathReachesGoal = s == FlightPathfinder.Status.FOUND;
        pathEndsAtFrontier = done.endsAtFrontier();
        pathUsesPrediction = done.predictedReads() > 0;
        pathIdx = 0;
        pathIdx = nearestIndex(mc.player.getEntityPos(), 0, extended ? Math.min(path.size(), 56) : path.size());
        noCarrotTicks = 0;
        if (!extended && !oldPath.isEmpty() && oldPath.size() - oldIdx > 12 && path.size() - pathIdx > 12) {
            // compare where the two paths are ~12 nodes ahead
            Vec3d newAhead = path.get(Math.min(path.size() - 1, pathIdx + 12));
            double best = Double.MAX_VALUE;
            for (int i = oldIdx; i < Math.min(oldPath.size(), oldIdx + 40); i++) best = Math.min(best, oldPath.get(i).distanceTo(newAhead));
            if (best > Tuning.d("route.change.dist", 4)) {
                Vec3d oldAhead = oldPath.get(Math.min(oldPath.size() - 1, oldIdx + 12));
                LOG.info("[VG] ROUTE CHANGE at ({}): was heading to ({}), now ({}) - {} apart; search {} {} nodes",
                    v(mc.player.getEntityPos()), v(oldAhead), v(newAhead), String.format("%.1f", best), s, done.expanded());
            }
        }
    }

    // ------------------------------------------------------------------ steering

    /** Top horizontal speed (blocks/tick) before setbacks and turns: Volytone's speed setting, else VolytraFly's. */
    private double topSpeed() {
        return Volytone.get().topSpeed(vf.horizontalSpeed.get(), vf.startSpeed.get());
    }

    @Override
    public void move(PlayerMoveEvent event) {
        if (event.type == MovementType.SELF && mc.player != null && groundNudge != null && !mc.player.isGliding()) {
            ((IVec3d) event.movement).meteor$set(groundNudge.x, event.movement.y, groundNudge.z);
            groundNudge = null;
            return;
        }
        if (event.type != MovementType.SELF || mc.player == null || !mc.player.isGliding() || vf == null || !vf.isActive()) return;
        if (VolytraFlyModes.conflict(vf) != null) return; // (just turned on: the next tick stops the flight)
        // The elytra is open on our side but the server hasn't confirmed it (just opened, or the server closed it with a
        // pull-back): NEVER let VolytraFly's own move through here - that's its full speed from a standstill, the server
        // rejects it, stays where it was (on the ground) and refuses the elytra. Just sink until it's really open.
        boolean confirmed = srvGlide == 1 || !srvSeenTrue || !Tuning.b("glide.wait.confirm", true);
        if (phase == Phase.TakeOff || !confirmed) {
            // (hover: sinking here put us back on the ground after a jump take-off - and the server closes the elytra of
            // anyone touching the ground)
            Vec3d sinkMove = new Vec3d(0, -Tuning.d("glide.wait.sink", 0.0), 0);
            Vec3d adj = net.minecraft.entity.Entity.adjustMovementForCollisions(mc.player, sinkMove, mc.player.getBoundingBox(), mc.world, java.util.List.of());
            ((IVec3d) event.movement).meteor$set(0, adj.y, 0);
            dbgOurMove = new Vec3d(0, adj.y, 0);
            lastCmd = dbgOurMove;
            lastCmdSpeed = Math.abs(adj.y);
            curSpeed = 0;
            curV = 0;
            lastMovePos = null;
            lastMoveEventAge = mc.player.age;
            unconfirmedTicks++;
            mc.player.setVelocity(0, 0, 0);
            history.addLast("t" + mc.player.age + " pos(" + v(mc.player.getEntityPos()) + ") waiting for the server to open the elytra (srv=" + srvGlide + ")");
            while (history.size() > 40) history.pollFirst();
            return;
        }
        if (lastMoveEventAge != mc.player.age - 1) {
            lastCmd = new Vec3d(event.movement.x, event.movement.y, event.movement.z);
            if (lastCmd.length() > 1.0) lastCmd = lastCmd.multiply(1.0 / lastCmd.length());
            lastCmdSpeed = lastCmd.length();
            lastMovePos = null;
            stallTicks = 0;
        }
        lastMoveEventAge = mc.player.age;
        dbgVfMove = new Vec3d(event.movement.x, event.movement.y, event.movement.z);
        double sink = keepVfSink.get() && dbgVfMove.y < 0 && dbgVfMove.y > -Tuning.d("sink.max", 0.5) ? dbgVfMove.y : 0;
        sink = Math.min(sink, -Tuning.d("sink.min", 0)); // optional forced minimum sink // VolytraFly's own glide sink
        if (setbackTicks > 0) {
            ((IVec3d) event.movement).meteor$set(0, sink, 0);
            dbgOurMove = new Vec3d(0, sink, 0);
            lastCmdSpeed = Math.abs(sink);
            lastCmd = new Vec3d(0, sink, 0);
            history.addLast("t" + mc.player.age + " pos(" + v(mc.player.getEntityPos()) + ") setback pause" + (mc.player.horizontalCollision ? " HC" : ""));
            while (history.size() > 40) history.pollFirst();
            return;
        }

        Vec3d pos = mc.player.getEntityPos();

        // pushing but hardly moving (caught on a block corner): line up on the block grid and go one axis at a time
        if (lastMovePos != null && lastWant.length() > 0.3) {
            if (pos.distanceTo(lastMovePos) < 0.3 * lastWant.length()) {
                if (++stallTicks >= Tuning.i("stall.ticks", 4)) {
                    stallTicks = 0;
                    if (creepTicks == 0) {
                        LOG.info("[VG] caught on something at ({}) - lining up on the grid", v(pos));
                        snapshot("caught on something (pushing, not moving)");
                    }
                    creepTicks = Tuning.i("creep.ticks", 60);
                }
            }
            else stallTicks = 0;
        }

        // top speed: the speed setting (or VolytraFly's horizontal speed), never below VolytraFly's minimum; slower after setbacks
        double vMin = Math.max(0.5, vf.startSpeed.get());
        double vTop = topSpeed();
        vTop = Math.min(vTop, setbackCap);
        if (pairedTicks) vTop = Math.min(vTop, Tuning.d("paired.speed.cap", 1.5));
        double capT = Tuning.d("speed.cap", 0); // live experiment: hard cap (blocks/tick), 0 = none
        if (capT > 0) vTop = Math.min(vTop, capT);
        double sH = MathHelper.clamp(curSpeed, Math.min(Math.min(vMin, vTop), Tuning.d("speed.turn.min", 0.8)), vTop); // creep / landing / digging use this as a cap only
        double vTopV = Math.min(Math.max(MIN_V, vf.verticalSpeed.get()), setbackCapV);
        if (pairedTicks) vTopV = Math.min(vTopV, Tuning.d("paired.speed.cap", 1.5));
        double sV = MathHelper.clamp(curV, Math.min(MIN_V, vTopV), vTopV);

        Vec3d want, stop;
        boolean piloting = Tuning.b("pilot.enable", true), byPilot = false;
        if (piloting) setUpPilot(vTop, vTopV);
        double creepSpeed = Math.min(sH, Tuning.d("creep.speed", 0.6));
        if (mineTarget != null || digOutTarget != null || creepTicks > 0 || mending) {
            curSpeed = Math.min(curSpeed, vMin);
            curV = Math.min(curV, MIN_V);
        }
        if (phase == Phase.Landing) curSpeed = Math.min(curSpeed, vMin);
        boolean escaping = mc.player.isInLava() && !lavaOkNow;
        if (escaping) {
            if (phase == Phase.Landing) {
                phase = Phase.Flying;
                replanNow = true;
            }
            double es = Tuning.d("lava.escape.speed", 0.8);
            Vec3d exit = lavaExit(pos);
            Vec3d up = new Vec3d(0, es, 0);
            if (exit != null) {
                Vec3d d = exit.subtract(pos);
                Vec3d direct = d.length() > es ? d.multiply(es / d.length()) : d;
                if (clearSolid(pos, pos.add(direct))) want = direct;
                else if (d.y > 0.2 && clearSolid(pos, pos.add(up))) want = up;
                else {
                    want = Vec3d.ZERO;
                    double[] c = {d.x, d.y, d.z};
                    for (int a = 0; a < 3 && want == Vec3d.ZERO; a++) {
                        double st = MathHelper.clamp(c[a], -es, es);
                        if (Math.abs(st) < 1e-3) continue;
                        Vec3d stepV = a == 0 ? new Vec3d(st, 0, 0) : a == 1 ? new Vec3d(0, st, 0) : new Vec3d(0, 0, st);
                        if (clearSolid(pos, pos.add(stepV))) want = stepV;
                    }
                }
            }
            else want = clearSolid(pos, pos.add(up)) ? up : Vec3d.ZERO;
        }
        // whatever else there is to do: a fast flight can't just stand still. The way to stop was planned along with the last move
        else if (piloting && phase == Phase.Flying && !roofStraight && (mending || digOutTarget != null || mineTarget != null || digHold != null || path.isEmpty())
            && lastCmdSpeed > 0.6 && (stop = pilot.halt(pos)) != null) {
            want = stop;
            byPilot = true;
        }
        else if (phase == Phase.Landing) {
            Vec3d spot = goalNode != null ? Vec3d.ofBottomCenter(goalNode) : (path.isEmpty() ? pos : path.getLast());
            sV = rampV(Math.abs(pos.y - spot.y), vTopV);
            want = landingMove(pos, sV);
        }
        else if (mending) {
            want = Vec3d.ZERO;
            if (mendBelow > 3) {
                Vec3d down = new Vec3d(0, -Math.min(sV, Math.max(0.2, (mendBelow - 2.5) * 0.4)), 0);
                if (clearLine(pos, pos.add(down), -0.01)) want = down;
            }
        }
        else if (digOutTarget != null) want = Vec3d.ZERO;
        else if (mineTarget != null) want = pos.distanceTo(mineFrom) > 0.02 ? creep(pos, mineFrom, creepSpeed) : Vec3d.ZERO;
        else if (digHold != null) want = pos.distanceTo(digHold) > 0.02 ? creep(pos, digHold, creepSpeed) : Vec3d.ZERO;
        else if (creepTicks > 0) want = creepAlong(pos, creepSpeed);
        else if (roofStraight) {
            want = roofMove(pos, vTop, vTopV);
            curSpeed = Math.hypot(want.x, want.z);
            curV = Math.abs(want.y);
            sayWaiting(roofWaiting && curSpeed < 0.5);
        }
        else if (piloting) {
            want = fly(pos);
            if (want != null) {
                byPilot = true;
                sH = Math.max(creepSpeed, Math.hypot(want.x, want.z));
                sV = Math.abs(want.y);
                curSpeed = sH;
                curV = sV;
            }
            else {
                // standing still, and no way of flying gets anywhere: block by block for a moment, or wait for the chunks ahead
                curSpeed = Math.min(curSpeed, vMin);
                curV = Math.min(curV, MIN_V);
                boolean waiting = waitingForChunks(pos, 3);
                if (waiting) want = Vec3d.ZERO;
                else {
                    lostTicks += 4; // (counts as trying to move: see updateDigOut)
                    // (at once, the first time here: what is left of this route is no use, and a new one takes a tenth of a second)
                    if (++noCarrotTicks == 3 || lostAt == null || pos.distanceTo(lostAt) > 4) {
                        lostAt = pos;
                        replanNow = true;
                    }
                    creepTicks = Math.max(creepTicks, Tuning.i("pilot.creep.ticks", 10));
                    want = creepAlong(pos, creepSpeed);
                }
                sayWaiting(waiting);
            }
        }
        else {
            Vec3d carrot = pickCarrot(pos);
            dbgCarrot = carrot;
            if (carrot != null) {
                // brake for what's ahead: clear straight way = distance to the carrot + however far the path keeps going
                // the same way past it (ends at a turn, a wall in the way, or the end of the path)
                double toCarrot = carrot.distanceTo(pos);
                double ahead = toCarrot + straightPast(carrot.subtract(pos));
                double turnMin = Math.min(Math.min(vMin, vTop), Tuning.d("speed.turn.min", 0.8));
                double decelPlan = Tuning.d("decel.plan", 0.15);
                double target = Math.min(vTop, Math.min(turnMin + braking.get() * ahead, Math.sqrt(turnMin * turnMin + 2 * decelPlan * ahead)));
                double vfNow = Math.hypot(dbgVfMove.x, dbgVfMove.z); // what VolytraFly's own ramp is giving this tick
                if (followVfRamp.get() && vfNow > 1e-3) target = Math.min(target, Math.max(Math.min(vMin, vTop), vfNow));
                curSpeed = curSpeed < target ? Math.min(target, Math.max(curSpeed, turnMin) + acceleration.get()) : target; // brake at once
                sH = curSpeed;
                // up/down: same idea, on the vertical share of the straight way ahead
                double vShare = toCarrot > 1e-4 ? Math.abs(carrot.y - pos.y) / toCarrot : 0;
                sV = rampV(ahead * vShare, vTopV);
                dbgTargetSpeed = target;
                dbgClearAhead = ahead;
            }
            else {
                curSpeed = Math.min(curSpeed, vMin);
                curV = Math.min(curV, MIN_V);
            }
            if (carrot == null) {
                boolean atFrontierEnd = waitingForChunks(pos, 3);
                if (!atFrontierEnd && lostTicks > 3) want = creepAlong(pos, creepSpeed); // nothing in a straight line: block by block
                else want = Vec3d.ZERO;
                sayWaiting(atFrontierEnd);
            }
            else if (carrotTight) want = creepAlong(pos, Math.min(sH, 1.0)); // tight spot: on the grid, one axis at a time
            else {
                Vec3d d = carrot.subtract(pos);
                double dh = Math.hypot(d.x, d.z), dy = Math.abs(d.y);
                double t = 1;
                if (dh > 1e-4) t = Math.min(t, sH / dh);
                if (dy > 1e-4) t = Math.min(t, sV / dy);
                want = d.multiply(t);
            }
        }

        if (Math.hypot(want.x, want.z) > 0.05) {
            travelYaw = (float) Math.toDegrees(Math.atan2(-want.x, want.z));
            if (rotate.get() == Rotate.Camera) mc.player.setYaw(travelYaw);
        }
        if (!escaping && sink < 0 && Math.abs(want.y) < -sink) want = new Vec3d(want.x, sink, want.z); // level / hovering: sink like VolytraFly
        // ...but never sink towards lava, and don't sit right on top of it: hovering at the lava sea's surface (waiting for
        // a route) sank the bot into it - 6 hp in 2 s. Keep 1.5 blocks of air over lava while hovering/slow.
        // (only when really hovering - applied to slow descents too, it fought a route that had to go down past a lava
        // pocket and the bot bobbed on the spot)
        if (!lavaOkNow && Math.abs(want.y) <= 0.05 && Math.hypot(want.x, want.z) < 0.05) {
            Box under = mc.player.getBoundingBox();
            boolean lavaUnder = false;
            BlockPos.Mutable lq = new BlockPos.Mutable();
            for (int lx = MathHelper.floor(under.minX); lx <= MathHelper.floor(under.maxX) && !lavaUnder; lx++) {
                for (int lz = MathHelper.floor(under.minZ); lz <= MathHelper.floor(under.maxZ) && !lavaUnder; lz++) {
                    for (int ly = MathHelper.floor(under.minY); ly >= MathHelper.floor(under.minY - Tuning.d("hover.lava.clear", 1.5)); ly--) {
                        lq.set(lx, ly, lz);
                        BlockState ls = mc.world.getBlockState(lq);
                        if (ls.getFluidState().isIn(FluidTags.LAVA)) {
                            lavaUnder = true;
                            break;
                        }
                        if (!ls.getCollisionShape(mc.world, lq).isEmpty()) break;
                    }
                }
            }
            if (lavaUnder) want = new Vec3d(want.x, Tuning.d("hover.lava.rise", 0.15), want.z);
        }
        double len = want.length();
        // the server rejects a move whose speed rose too much over the previous one. On 6b6t: any speed up to ~3
        // blocks/tick at once, above that only what VolytraFly's own ramp does (see Pilot.upTo). Braking and turning: free.
        double ps = pairedTicks ? 0.5 : 1.0; // packets going out in pairs: every per-tick change counts double on the server
        setRamp(ps);
        double lim = pilot.upTo(lastCmdSpeed);
        if (slowAfterSetback > 0) {
            slowAfterSetback--;
            lim = Math.min(lim, Tuning.d("setback.slow.speed", 1.5));
        }
        lim = Math.max(lim, Tuning.d("accel.floor", 0.2));
        if (len > lim && len > 1e-6) want = want.multiply(lim / len);
        // the same limit on the HORIZONTAL speed alone: levelling out of a climb kept the total speed steady while the
        // horizontal part jumped 2.84 -> 3.16 in one tick, and the server pulled us back
        double hPrev = Math.hypot(lastCmd.x, lastCmd.z), hWantNow = Math.hypot(want.x, want.z);
        double limH = pilot.upTo(hPrev);
        if (hWantNow > limH && hWantNow > 1e-6 && Tuning.b("accel.horizontal", true)) want = new Vec3d(want.x * limH / hWantNow, want.y, want.z * limH / hWantNow);
        // (6b6t: no limit on turning or braking - 0. For a server that has one: blocks/tick of change per tick)
        double dvMax = Tuning.d("dv.max", 0) * ps;
        Vec3d dv = want.subtract(lastCmd);
        if (!escaping && dvMax > 0 && dv.length() > dvMax && lastCmd.length() > Tuning.d("dv.free.below", 0.25)) { // crawling: free to line up
            Vec3d limited = lastCmd.add(dv.multiply(dvMax / dv.length()));
            // if the smooth version would run into something, brake instead (straight towards stopping)
            if (!clearLine(pos, pos.add(limited), -0.01)) {
                double ls = lastCmd.length(), dec = Tuning.d("decel.max", 0) > 0 ? Math.min(dvMax, Tuning.d("decel.max", 0) * ps) : dvMax;
                limited = ls > dec ? lastCmd.multiply((ls - dec) / ls) : Vec3d.ZERO;
            }
            want = limited;
            dvLimited++;
        }
        double hNow = Math.hypot(want.x, want.z), hLast = Math.hypot(lastCmd.x, lastCmd.z);
        double maxDrop = Tuning.d("decel.max", 0) * ps; // (0: braking as hard as it likes)
        if (!escaping && maxDrop > 0 && hLast - hNow > maxDrop && hLast > 1e-6) {
            double hNew = hLast - maxDrop;
            boolean reversing = want.x * lastCmd.x + want.z * lastCmd.z < 0;
            double ux = hNow > 1e-4 && !reversing ? want.x / hNow : lastCmd.x / hLast, uz = hNow > 1e-4 && !reversing ? want.z / hNow : lastCmd.z / hLast;
            Vec3d cand = new Vec3d(ux * hNew, want.y, uz * hNew);
            if (clearLine(pos, pos.add(cand), -0.01)) want = cand;
            else {
                // keeping speed would hit something: try the old direction, else accept the hit (logged)
                Vec3d old = new Vec3d(lastCmd.x / hLast * hNew, want.y, lastCmd.z / hLast * hNew);
                if (clearLine(pos, pos.add(old), -0.01)) want = old;
                else hardBrakes++;
            }
        }
        if (Tuning.b("collide.resolve", true) && want.lengthSquared() > 1e-10) {
            Vec3d adj = net.minecraft.entity.Entity.adjustMovementForCollisions(mc.player, want, mc.player.getBoundingBox(), mc.world, java.util.List.of());
            if (Math.abs(adj.x - want.x) > 1e-6 || Math.abs(adj.z - want.z) > 1e-6) {
                wallClips++;
                double lost = Math.hypot(want.x, want.z) - Math.hypot(adj.x, adj.z);
                if (lost > 0.3) LOG.info("[VG] clip avoided at ({}): wanted ({}) -> ({}), {} b/t lost", v(pos), v(want), v(adj), String.format("%.2f", lost));
                // stop a hair short so the game's own collision pass doesn't flag a hit either
                // (a floor in the way of a descent: stop short of it, don't touch down - see NODE_Y)
                double fy = adj.y > want.y + 1e-6 && want.y < 0 && phase != Phase.Landing ? adj.y + Tuning.d("floor.gap", 0.12) : adj.y;
                want = new Vec3d(adj.x * 0.98, fy, adj.z * 0.98);
                // we were about to hit something: line up on the path - but if it was planned like this, there is something
                // here that the plan doesn't know about yet: have another look first
                if (byPilot && mc.player.age - pilotHitAge > 20) pilot.changed();
                else if (!piloting || creepTicks == 0) creepTicks = Math.max(creepTicks, 10);
                pilotHitAge = mc.player.age;
            }
            else if (Math.abs(adj.y - want.y) > 1e-6) {
                double fy = adj.y > want.y && want.y < 0 && phase != Phase.Landing ? adj.y + Tuning.d("floor.gap", 0.12) : adj.y;
                want = new Vec3d(want.x, fy, want.z);
            }
        }
        // The line to the carrot was checked against lava - the move that the speed / turn limits and the collision pass
        // made of it was not (clipped a lava block in a wall). Last check: don't END a move in lava.
        if (!lavaOkNow && !escaping && want.lengthSquared() > 1e-8 && !mc.player.isInLava() && lavaTouches(mc.player.getBoundingBox().offset(want))) {
            Vec3d pick = Vec3d.ZERO;
            for (Vec3d alt : new Vec3d[] {new Vec3d(want.x * 0.5, Math.max(want.y, 0), want.z * 0.5), new Vec3d(0, Math.max(want.y, 0), 0), new Vec3d(0, 0.15, 0)}) {
                Vec3d adj2 = net.minecraft.entity.Entity.adjustMovementForCollisions(mc.player, alt, mc.player.getBoundingBox(), mc.world, java.util.List.of());
                if (!lavaTouches(mc.player.getBoundingBox().offset(adj2))) {
                    pick = adj2;
                    break;
                }
            }
            if (mc.player.age - lavaLogAge > 20) {
                lavaLogAge = mc.player.age;
                LOG.info("[VG] lava dodge at ({}): ({}) would have ended in lava -> ({})", v(pos), v(want), v(pick));
            }
            want = pick;
            creepTicks = Math.max(creepTicks, 10);
            replanNow = true;
        }
        lastCmdSpeed = want.length();
        lastCmd = want;
        // a tick run right after the previous one (catching up after a hitch): its packet lands on the server together
        // with the last one - move only as far as the time that really passed
        if (Tuning.b("tps.sync", false)) {
            double tps = meteordevelopment.meteorclient.utils.world.TickRate.INSTANCE.getTickRate();
            if (tps > 1 && tps < Tuning.d("tps.sync.below", 19.0)) want = want.multiply(Math.max(Tuning.d("tps.sync.min", 0.5), tps / 20.0));
        }
        if (tickDtMs < Tuning.d("tick.catchup.ms", 30) && Tuning.b("tick.catchup.scale", false)) {
            want = want.multiply(Math.max(Tuning.d("tick.catchup.min", 0.0), tickDtMs / 50.0));
            catchups++;
        }
        ((IVec3d) event.movement).meteor$set(want.x, want.y, want.z);
        history.addLast(String.format("t%d pos(%.2f %.2f %.2f) want(%.2f %.4f %.2f) vf(%.2f %.4f %.2f) sH=%.2f sV=%.2f%s%s%s",
            mc.player.age, pos.x, pos.y, pos.z, want.x, want.y, want.z, dbgVfMove.x, dbgVfMove.y, dbgVfMove.z, sH, sV,
            creepTicks > 0 ? " creep" : "", byPilot ? String.format(" pilot room=%.1f", pilot.gap()) : carrotTight ? " tight" : "", mineTarget != null ? " mine" : "")
            + (mc.player.horizontalCollision ? " HC" : "") + (mc.player.verticalCollision ? " VC" : "") + (setbackTicks > 0 ? " sb" : ""));
        while (history.size() > 40) history.pollFirst();
        lastMovePos = pos;
        lastWant = want;
        dbgOurMove = want;
        dbgSH = sH;
    }

    /** The path search runs here, one at a time (see SearchJob). */
    private final java.util.concurrent.ThreadPoolExecutor searchWorker = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "VG path search");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY); // like the terrain prediction and the long route, which it must not starve on a 4-core PC
            return FpsLog.watch(t);
        });
    private SearchJob job;

    /**
     * A path search on the worker thread, until it is done, cancelled, or told to settle for the best so far. The game thread
     * only reads what is volatile here, and the search itself once status is no longer RUNNING. The search reads the world
     * from this thread: block states of loaded chunks (a block that changes meanwhile is seen the next time), the predicted
     * terrain and the long route, which are both made for that.
     */
    private static final class SearchJob implements Runnable {
        final FlightPathfinder f;
        volatile boolean cancel, finish;
        volatile FlightPathfinder.Status status = FlightPathfinder.Status.RUNNING;
        volatile double gain;
        volatile int expanded;

        SearchJob(FlightPathfinder f) {
            this.f = f;
        }

        @Override
        public void run() {
            try {
                while (!cancel) {
                    FlightPathfinder.Status s = finish ? f.finishNow() : f.step(5_000_000L);
                    gain = f.bestGain();
                    expanded = f.expanded();
                    if (s != FlightPathfinder.Status.RUNNING) {
                        status = s;
                        return;
                    }
                }
            }
            catch (Throwable t) {
                LOG.warn("[VG] path search failed: {}", t.toString());
                status = FlightPathfinder.Status.FAILED;
            }
        }
    }

    private void sayWaiting(boolean waiting) {
        if (!waiting || mc.player.age - waitMsgAge <= 200) return;
        waitMsgAge = mc.player.age;
        m.chatter("Waiting for chunks ahead to load...");
    }

    /** The limits of this tick's move, and what there is around: see {@link Pilot}. They match the last checks in {@link #move}. */
    private void setUpPilot(double vTop, double vTopV) {
        double ps = pairedTicks ? 0.5 : 1.0;
        // (VolytraFly's ramp is worked out in here, from our own speed: see setRamp. What VolytraFly itself would do right now
        // is no limit - near blocks it eases down to a crawl, where the route has room to fly on.)
        pilot.top = slowAfterSetback > 0 ? Math.min(vTop, Tuning.d("setback.slow.speed", 1.5)) : vTop;
        // top speed in the Nether's caves: since braking and turning are free, 10 was 51% quicker than 3.5 with the old
        // limits in the test flights (16 of 3000 blocks), and no nearer to the walls
        if (planner != null) pilot.top = Math.min(pilot.top, Math.max(0.5, Tuning.d("pilot.cave.speed", 10)));
        pilot.topV = vTopV;
        setRamp(ps);
        double dvMax = Tuning.d("dv.max", 0), decMax = Tuning.d("decel.max", 0);
        pilot.turn = dvMax <= 0 && decMax <= 0 ? Double.POSITIVE_INFINITY : Math.min(dvMax > 0 ? dvMax : Double.MAX_VALUE, decMax > 0 ? decMax : Double.MAX_VALUE) * ps;
        pilot.endBrake = Tuning.d("pilot.end.brake", 0.15);
        pilot.freeBelow = Tuning.d("dv.free.below", 0.25);
        pilot.minDistance = Math.max(hitboxPadding.get(), Tuning.d("pilot.min.distance", 0.15));
        pilot.wallDistance = Math.max(pilot.minDistance, blockDistance.get());
        pilot.fullSpeed = Tuning.d("pilot.full.speed", 2);
        pilot.lavaDistance = lavaOkNow ? 0 : Tuning.d("lava.margin", 1.2);
        pilot.nearCost = Tuning.d("pilot.near.cost", 1);
        pilot.tries = Tuning.i("pilot.tries", 60);
        pilot.endSpeed = pathReachesGoal ? 0.3 : 1; // (the route goes on from its end in a moment, unless the goal is there)
        pilot.waitForChunks = waitForChunks.get();
        space.tick(mc.world, TerrainProvider.current(), lavaOkNow);
    }

    /**
     * How much faster each move may be than the last: any speed up to accel.free.speed at once, above that what VolytraFly's
     * own ramp does with its settings (horizontal-acceleration-step and -plateau), halved while ticks come in pairs.
     */
    private void setRamp(double ps) {
        pilot.free = Tuning.d("accel.free.speed", 2.95);
        pilot.step = vf.accelerationStep.get();
        pilot.plateau = vf.accelerationPlateau.get();
        pilot.ps = ps;
        pilot.always = Tuning.d("accel.floor", 0.2);
    }

    /** Along the route, keeping away from blocks. Null: at a standstill, and nothing gets on from here. */
    private Vec3d fly(Vec3d pos) {
        if (path.isEmpty()) return Vec3d.ZERO;
        pathIdx = nearestIndex(pos, Math.max(0, pathIdx - 16), Math.min(path.size(), pathIdx + 96));
        if (pathIdx >= path.size() - 1 && pos.distanceTo(path.getLast()) < 0.3) return Vec3d.ZERO;
        long t = System.nanoTime();
        Vec3d move = pilot.choose(pos, lastCmd, path, pathIdx, Integer.MAX_VALUE, space);
        pilotNanos += System.nanoTime() - t;
        pilotCalls++;
        if (move == null) return null;
        noCarrotTicks = lostTicks = 0;
        carrotTight = false;
        dbgCarrot = pilot.aim();
        dbgTargetSpeed = move.length();
        dbgClearAhead = pilot.gap();
        return move;
    }

    /** Vertical speed for this tick: speeds up by acceleration, brakes at once to what the vertical way ahead allows. */
    private double rampV(double verticalAhead, double vTopV) {
        double lo = Math.min(MIN_V, vTopV);
        double target = Math.min(vTopV, lo + braking.get() * verticalAhead);
        curV = curV < target ? Math.min(target, Math.max(curV, lo) + acceleration.get()) : target;
        return Math.max(curV, lo);
    }

    /** How far the path keeps going roughly in direction dir after the carrot (up to 160 blocks). */
    private double straightPast(Vec3d dir) {
        if (carrotIdx < 0 || dir.lengthSquared() < 1e-6) return 0;
        Vec3d u = dir.normalize();
        double run = 0;
        Vec3d from = path.get(Math.min(carrotIdx, path.size() - 1));
        // compare against the overall heading from the carrot (grid paths zig-zag a bit on diagonals)
        for (int i = carrotIdx + 1; i < path.size() && run < 160; i++) {
            Vec3d d = path.get(i).subtract(from);
            double len = d.length();
            if (len < 1e-6) continue;
            if (d.multiply(1 / len).dotProduct(u) < 0.94) break; // turns more than ~20 degrees
            run = len;
        }
        return run;
    }

    /** Follow the path node by node: onto the nearest node's centre, then to the next one, one axis at a time. */
    private Vec3d creepAlong(Vec3d pos, double speed) {
        if (path.isEmpty()) return Vec3d.ZERO;
        pathIdx = nearestIndex(pos, Math.max(0, pathIdx - 16), Math.min(path.size(), pathIdx + 96));
        Vec3d node = path.get(pathIdx);
        if (pathIdx + 1 >= path.size()) return creep(pos, node, speed);
        int ni = pathIdx + 1;
        while (ni + 1 < path.size() && path.get(ni).distanceTo(node) < 0.05) ni++; // the same node twice: skip
        Vec3d next = path.get(ni);
        // already on the way from this node to the next (short steps may not get past halfway in one go): keep going
        if (pos.distanceTo(node) <= 0.08 || segDist(pos, node, next) <= 0.08) return creep(pos, next, speed);
        if (pathIdx > 0 && segDist(pos, path.get(pathIdx - 1), node) <= 0.08) return creep(pos, node, speed);
        return creep(pos, node, speed);
    }

    private static double segDist(Vec3d p, Vec3d a, Vec3d b) {
        Vec3d ab = b.subtract(a);
        double l2 = ab.lengthSquared();
        if (l2 < 1e-9) return p.distanceTo(a);
        double t = MathHelper.clamp(p.subtract(a).dotProduct(ab) / l2, 0, 1);
        return p.distanceTo(a.add(ab.multiply(t)));
    }

    /** A step towards target that doesn't touch anything: straight if clear, else along one axis (biggest first). */
    private Vec3d creep(Vec3d pos, Vec3d target, double speed) {
        Vec3d d = target.subtract(pos);
        double len = d.length();
        if (len < 1e-4) return Vec3d.ZERO;
        Vec3d direct = len > speed ? d.multiply(speed / len) : d;
        // (the game goes along one axis after the other: that can catch on a corner the straight line doesn't touch)
        if (clearLine(pos, pos.add(direct), -0.01) && net.minecraft.entity.Entity.adjustMovementForCollisions(mc.player, direct,
            mc.player.getBoundingBox(), mc.world, java.util.List.of()).squaredDistanceTo(direct) < 1e-8) return direct;

        double[] c = {d.x, d.y, d.z};
        Integer[] order = {0, 1, 2};
        java.util.Arrays.sort(order, (a, b) -> Double.compare(Math.abs(c[b]), Math.abs(c[a])));
        for (double scale : new double[] {1, 0.25}) {
            for (int a : order) {
                double st = MathHelper.clamp(c[a], -speed, speed) * scale;
                if (Math.abs(st) < 1e-4) continue;
                Vec3d mv = a == 0 ? new Vec3d(st, 0, 0) : a == 1 ? new Vec3d(0, st, 0) : new Vec3d(0, 0, st);
                if (clearLine(pos, pos.add(mv), -0.01)) return mv;
            }
        }
        Box here = new Box(pos.x - 0.3, pos.y, pos.z - 0.3, pos.x + 0.3, pos.y + 0.6, pos.z + 0.3);
        Vec3d best = Vec3d.ZERO;
        double bestD = Double.MAX_VALUE;
        for (Vec3d ax : AXES6) {
            Vec3d mv = ax.multiply(0.25);
            if (!clearBox(here.offset(mv).contract(0.01))) continue;
            double dd = pos.add(mv).distanceTo(target);
            if (dd >= len - 0.02) continue; // only steps that get closer
            if (lastCmd.lengthSquared() > 1e-4 && mv.dotProduct(lastCmd) < -0.9 * mv.length() * lastCmd.length()) continue; // never straight back
            if (dd < bestD) {
                bestD = dd;
                best = mv;
            }
        }
        if (best == Vec3d.ZERO && inAvoided(pos)) {
            // in a fire (cobweb, portal...): all of the checks above fail for as long as we're in it, so it hovered there and
            // burned for 8 minutes. Leave it in any direction that isn't solid or lava, towards the target first.
            List<Vec3d> out = new ArrayList<>();
            out.add(direct);
            for (int a : order) {
                double st = MathHelper.clamp(c[a], -speed, speed);
                if (Math.abs(st) >= 1e-4) out.add(a == 0 ? new Vec3d(st, 0, 0) : a == 1 ? new Vec3d(0, st, 0) : new Vec3d(0, 0, st));
            }
            out.add(new Vec3d(0, speed, 0));
            for (Vec3d mv : out) {
                if (!clearSolid(pos, pos.add(mv)) || lavaTouches(here.offset(mv))) continue;
                best = mv;
                break;
            }
        }
        if (best != Vec3d.ZERO) creepEscapes++;
        return best;
    }

    /** Digging out by itself (dig-when-stuck): until it is out it goes on as with mine-through-walls. */
    private boolean autoDig, digSaid;
    /** Walled in by what can't be dug (obsidian, bedrock...): said so, and waiting for a way out. */
    private boolean blockedIn;
    /** Searches in a row that knew every place it can get to, and none of them on the way. */
    private int walledIn;
    private int walledInAge;
    private Vec3d autoDigFrom = Vec3d.ZERO;

    private boolean mayDig() {
        return mineThrough.get() || autoDig;
    }

    /** True when it has to start digging: no way out, and that for 2 seconds (one such search now and then is nothing). */
    private boolean noteWalledIn(boolean closed) {
        if (!closed) {
            walledIn = 0;
            blockedIn = false;
            return false;
        }
        if (walledIn++ == 0) walledInAge = mc.player.age;
        if (mayDig() || !digWhenStuck.get() || mc.player.isInLava() || mc.player.isTouchingWater()) return false;
        if (walledIn < Tuning.i("walled.searches", 3) || mc.player.age - walledInAge < Tuning.i("walled.ticks", 40)) return false;
        digOutAlone(mc.player.getEntityPos());
        return true;
    }

    private void digOutAlone(Vec3d pos) {
        autoDig = true;
        digSaid = false;
        autoDigFrom = pos;
        trappedSearches = takeoffStill = 0;
        LOG.info("[VG] stuck at ({}) - digging out by itself", v(pos));
    }

    /** Out again, and nothing more to dig on the way: from here on it flies as before. */
    private void dugOut(Vec3d pos) {
        if (tunneling || mineTarget != null || digOutTarget != null || digging != null || phase != Phase.Flying || path.isEmpty() && !roofStraight
            || pos.distanceTo(autoDigFrom) < Tuning.d("dug.out.blocks", 8)) return;
        for (int i = Math.max(0, pathIdx); i < path.size(); i++) {
            BlockPos b = BlockPos.ofFloored(path.get(i));
            if (plannedMine.contains(b.asLong()) && FlightPathfinder.blocks(mc.world, b, mc.world.getBlockState(b))) return;
        }
        autoDig = false;
        mineModeTicks = 0;
        LOG.info("[VG] out again at ({})", v(pos));
    }

    /** What keeps a tunnel from being dug here, if it is the block itself (and not lava next to it). */
    private static void noteHard(java.util.Set<String> hard, BlockPos b, BlockState st) {
        float h = st.getHardness(mc.world, b);
        if (h < 0 || h >= 20 || st.hasBlockEntity()) hard.add(net.minecraft.registry.Registries.BLOCK.getId(st.getBlock()).getPath().replace('_', ' '));
    }

    private void startDigging(String msg) {
        mineModeTicks = Tuning.i("dig.mode.ticks", 600); // then plain flying again
        retryIn = 0;
        replanNow = true;
        if (msg != null) m.warning(msg);
        LOG.info("[VG] dig mode on at ({})", v(mc.player.getEntityPos()));
    }

    /**
     * Dump what's around us to latest.log ("[VG] snap" lines): state, the last 40 ticks of movement, the next path
     * points and a block map 7 wide x 7 deep, from 2 below the feet to 3 above. At most one every 2 s.
     */
    private void snapshot(String why) {
        if (mc.player == null || mc.world == null || mc.player.age - snapAge < Tuning.i("snapshot.interval", 40)) return;
        snapAge = mc.player.age;
        Vec3d pos = mc.player.getEntityPos();
        BlockPos f = BlockPos.ofFloored(pos.x, pos.y + 0.05, pos.z);
        StringBuilder sb = new StringBuilder();
        sb.append("\n[VG] snap ===== ").append(why).append(" =====");
        sb.append(String.format("\n[VG] snap pos(%.2f %.2f %.2f) feetBlock=%s vel(%s) gliding=%s onGround=%s hCollide=%s vCollide=%s phase=%s",
            pos.x, pos.y, pos.z, f.toShortString(), v(mc.player.getVelocity()), mc.player.isGliding(), mc.player.isOnGround(),
            mc.player.horizontalCollision, mc.player.verticalCollision, phase));
        sb.append(String.format("\n[VG] snap speed=%.2f vSpeed=%.2f cap=%.2f capV=%.2f vfH=%.2f vfStart=%.2f vfV=%.2f creep=%d stall=%d tight=%s noCarrot=%d setbackTicks=%d dig=%d mine=%s digOut=%s mending=%s",
            curSpeed, curV, setbackCap, setbackCapV, vf.horizontalSpeed.get(), vf.startSpeed.get(), vf.verticalSpeed.get(),
            creepTicks, stallTicks, carrotTight, noCarrotTicks, setbackTicks, mineModeTicks, mineTarget, digOutTarget, mending));
        sb.append(String.format("\n[VG] snap carrot=%s path=%d/%d reachesGoal=%s frontier=%s search=%s goal=%s",
            dbgCarrot == null ? "none" : v(dbgCarrot), pathIdx, path.size(), pathReachesGoal, pathEndsAtFrontier, search != null, goalNode));
        StringBuilder next = new StringBuilder();
        java.util.HashSet<Long> pathCells = new java.util.HashSet<>();
        for (int i = Math.max(0, pathIdx - 2); i < Math.min(path.size(), pathIdx + 12); i++) {
            BlockPos b = BlockPos.ofFloored(path.get(i));
            pathCells.add(b.asLong());
            next.append(i == pathIdx ? " [" : " ").append(b.getX() - f.getX()).append(',').append(b.getY() - f.getY()).append(',').append(b.getZ() - f.getZ()).append(i == pathIdx ? "]" : "");
        }
        sb.append("\n[VG] snap path near (relative to feet block, [current]):").append(next);
        sb.append("\n[VG] snap last ticks:");
        for (String h : history) sb.append("\n[VG] snap   ").append(h);
        // block map: rows = z (north at top), columns = x (west at left)
        sb.append("\n[VG] snap blocks (x -3..3 across, z -3..3 down) @=you o=path X=dig #=solid _=partial .=air ~=water L=lava P=portal F=fire W=web ?=unloaded");
        for (int dy = 3; dy >= -2; dy--) {
            sb.append("\n[VG] snap  y").append(dy >= 0 ? "+" : "").append(dy).append(" (").append(f.getY() + dy).append("):");
            for (int dz = -3; dz <= 3; dz++) {
                sb.append("\n[VG] snap     ");
                for (int dx = -3; dx <= 3; dx++) {
                    BlockPos b = f.add(dx, dy, dz);
                    sb.append(snapChar(b, dx == 0 && dz == 0 && (dy == 0 || dy == 1 && !mc.player.isGliding()), pathCells.contains(b.asLong())));
                }
            }
        }
        LOG.info(sb.toString());
    }

    private char snapChar(BlockPos b, boolean you, boolean onPath) {
        if (!mc.world.getChunkManager().isChunkLoaded(b.getX() >> 4, b.getZ() >> 4)) return '?';
        if (b.equals(mineTarget) || b.equals(digOutTarget)) return 'X';
        BlockState st = mc.world.getBlockState(b);
        if (st.getFluidState().isIn(FluidTags.LAVA)) return 'L';
        if (!st.getFluidState().isEmpty()) return '~';
        if (st.isOf(Blocks.NETHER_PORTAL)) return 'P';
        if (st.isOf(Blocks.FIRE) || st.isOf(Blocks.SOUL_FIRE)) return 'F';
        if (st.isOf(Blocks.COBWEB)) return 'W';
        net.minecraft.util.shape.VoxelShape shape = st.getCollisionShape(mc.world, b);
        if (!shape.isEmpty()) {
            if (you) return '!'; // we're inside a block?!
            Box bb = shape.getBoundingBox();
            boolean full = bb.minX <= 0 && bb.minY <= 0 && bb.minZ <= 0 && bb.maxX >= 1 && bb.maxY >= 1 && bb.maxZ >= 1;
            return full ? '#' : '_';
        }
        if (you) return '@';
        return onPath ? 'o' : '.';
    }

    private void logout(String why) {
        if (mc.player == null) return;
        AutoReconnect ar = Modules.get().get(AutoReconnect.class);
        if (ar != null && ar.isActive()) ar.toggle();
        LOG.info("[VG] logging out: {}", why);
        mc.player.networkHandler.onDisconnect(new DisconnectS2CPacket(Text.literal("[Volytone] " + m.censor(why))));
    }

    /**
     * Log out in the middle of a goto, to stay alive: it stays paused (pause-on-logout), but doesn't resume by itself. The log
     * out comes first. (GameLeftEvent is too late for the pause: the flight is over by then.)
     */
    private void logoutPaused(String why) {
        logout(why);
        if (m.isActive() && !(m.pauseOnLogout.get() && Pause.pause(m, false))) m.toggle();
    }

    /** Blocks between our feet and the first solid block below (up to max); -1 if nothing / lava first. */
    private int groundBelow(Vec3d pos, int max) {
        int fy = MathHelper.floor(pos.y);
        BlockPos.Mutable b = new BlockPos.Mutable();
        for (int i = 1; i <= max; i++) {
            b.set(MathHelper.floor(pos.x), fy - i, MathHelper.floor(pos.z));
            BlockState st = mc.world.getBlockState(b);
            if (st.getFluidState().isIn(FluidTags.LAVA) || st.isOf(Blocks.FIRE) || st.isOf(Blocks.SOUL_FIRE)) return -1; // orbs burn
            if (!st.getFluidState().isEmpty() || !st.getCollisionShape(mc.world, b).isEmpty()) return i - 1;
        }
        return -1;
    }

    /** Hover a few blocks over the ground and throw XP bottles straight down until the elytra is mended. */
    private void updateMend(Vec3d pos, boolean gliding) {
        if (mc.player.isUsingItem() || mc.options.useKey.isPressed()) return; // eating first (see mineTick)
        ItemStack chest = mc.player.getEquippedStack(EquipmentSlot.CHEST);
        FindItemResult xp = InvUtils.find(Items.EXPERIENCE_BOTTLE);
        boolean repaired = chest.isOf(Items.ELYTRA) && chest.isDamageable() && durability(chest) >= chest.getMaxDamage() * 0.95;
        // still wearing down (the XP going to other Mending gear): give up at min-durability so a spare goes on
        boolean worn = chest.isOf(Items.ELYTRA) && chest.isDamageable() && durability(chest) <= minDurability.get();
        if (repaired || worn || !chest.isOf(Items.ELYTRA) || !xp.found() || !gliding || ++mendTicks > 1200) {
            mending = false;
            mendCooldown = repaired ? 100 : 600;
            InvUtils.swapBack();
            replanNow = true;
            if (chest.isOf(Items.ELYTRA) && chest.isDamageable()) {
                if (repaired) m.chatter("Elytra mended (%d durability).", durability(chest));
                else m.warning("Stopped mending at %d durability (%s).", durability(chest), !xp.found() ? "out of XP bottles" : mendTicks > 1200 ? "took too long" : "not flying");
            }
            return;
        }

        mendBelow = groundBelow(pos, 48);
        if (mendBelow < 0) {
            // no ground under us (or lava): the orbs would land too far away - keep flying, try again in 10 s
            mending = false;
            mendCooldown = 200;
            InvUtils.swapBack();
            LOG.info("[VG] mend: no ground below ({}) - later", v(pos));
            return;
        }
        if (mendBelow > 4) return; // still going down (onMove)

        if (throwCooldown > 0) {
            throwCooldown--;
            return;
        }
        if (!xp.isHotbar()) {
            InvUtils.move().from(xp.slot()).toHotbar(8);
            throwCooldown = 4;
            return;
        }
        InvUtils.swap(xp.slot(), true);
        throwCooldown = 2;
        Rotations.rotate(mc.player.getYaw(), 90, 60, () -> mc.interactionManager.interactItem(mc.player, Hand.MAIN_HAND));
    }

    /**
     * On foot in a tunnel (the elytra closed in there): dig the next step 2 blocks high and walk into it, until the
     * tunnel path ends. Mining while standing is 5x faster than mining in the air. False = not handling it (take off
     * normally).
     */
    private boolean walkTunnel() {
        if (path.size() < 2) return false;
        Vec3d pos = mc.player.getEntityPos();
        pathIdx = nearestIndex(pos, Math.max(0, pathIdx - 4), Math.min(path.size(), pathIdx + 8));
        if (pathIdx >= path.size() - 1) {
            if (tunneling) tunnelEndAge = mc.player.age;
            tunneling = false;
            replanNow = true;
            return false;
        }
        Vec3d next = path.get(pathIdx + 1);
        if (next.y > path.get(pathIdx).y + 0.5) return false; // going up: not on foot
        if (next.y < path.get(pathIdx).y - 0.5 && Math.hypot(next.x - path.get(pathIdx).x, next.z - path.get(pathIdx).z) < 0.5) {
            // straight down: stand in the middle of the block, dig the one under our feet, drop, repeat
            Vec3d node = path.get(pathIdx);
            double cdx = node.x - pos.x, cdz = node.z - pos.z, cl = Math.hypot(cdx, cdz);
            if (cl > 0.12) {
                double sp = Math.min(0.15, cl);
                groundNudge = new Vec3d(cdx / cl * sp, 0, cdz / cl * sp);
                return true;
            }
            BlockPos below = BlockPos.ofFloored(pos.x, pos.y - 0.5, pos.z);
            BlockState bs = mc.world.getBlockState(below);
            if (!FlightPathfinder.blocks(mc.world, below, bs)) return true; // already open: we're about to drop
            if (pendingBreak.containsKey(below.asLong()) && mc.player.age - pendingBreak.get(below.asLong()) < Tuning.i("dig.pending.ticks", 16)) return true;
            if (noMine.contains(below.asLong()) || !FlightPathfinder.minable(mc.world, below, bs)) {
                LOG.info("[VG] digging down: {} isn't safe - turning", below.toShortString());
                noMine.add(below.asLong());
                if (tunneling && startTunnel()) return true;
                tunneling = false;
                replanNow = true;
                return false;
            }
            dig(below);
            return true;
        }
        if (Math.hypot(next.x - pos.x, next.z - pos.z) < 0.15 && pathIdx + 2 < path.size()) next = path.get(pathIdx + 2);
        BlockPos here = BlockPos.ofFloored(pos.x, pos.y + 0.2, pos.z);
        BlockPos step = BlockPos.ofFloored(next.x, pos.y + 0.2, next.z);
        int confirm = Tuning.i("dig.confirm.ticks", 8);
        boolean crawling = mc.player.getBoundingBox().getLengthY() < 1.0; // in a 1-high gap the game makes us crawl
        boolean waiting = false;
        // Crawling through a 1-high tunnel tops out at 2 blocks a second; walking a 2-high one does 4, and now that rock
        // breaks in one hit the second block per step costs one tick. So: stand up (open the block above us) and walk -
        // as long as the blocks above are safe to open.
        boolean standUp = false;
        if (crawling && !instantOff && Tuning.b("tunnel.stand", false)) { // off: tunnels are 1x1, crawled
            standUp = true;
            for (BlockPos c : new BlockPos[] {here.up(), step.up()}) {
                BlockState cs = mc.world.getBlockState(c);
                if (FlightPathfinder.blocks(mc.world, c, cs) && (noMine.contains(c.asLong()) || !FlightPathfinder.minable(mc.world, c, cs))) standUp = false;
            }
        }
        boolean low = crawling && !standUp;
        for (BlockPos c : low ? new BlockPos[] {step} : new BlockPos[] {here.up(), step.up(), step}) {
            BlockState st = mc.world.getBlockState(c);
            if (!FlightPathfinder.blocks(mc.world, c, st)) {
                if (brokeAge.containsKey(c.asLong()) && mc.player.age - brokeAge.get(c.asLong()) < confirm) return true; // just broken: wait
                continue;
            }
            brokeAge.remove(c.asLong());
            if (pendingBreak.containsKey(c.asLong()) && mc.player.age - pendingBreak.get(c.asLong()) < Tuning.i("dig.pending.ticks", 16)) {
                waiting = true; // break sent: the server will remove it shortly
                continue;
            }
            if (noMine.contains(c.asLong()) || !FlightPathfinder.minable(mc.world, c, st)) {
                LOG.info("[VG] tunnel on foot: {} isn't safe to dig - turning", c.toShortString());
                noMine.add(c.asLong());
                if (tunneling && startTunnel()) return true;
                tunneling = false;
                replanNow = true;
                return false;
            }
            dig(c);
            return true;
        }
        // The step in front is open (or its break is on its way to the server): use this tick to open the NEXT steps too,
        // as far as we can reach - so the walk never has to stand and wait for a block (it used to dig one step, wait
        // for the server, walk, repeat: 1.3 blocks a second through rock).
        int aheadSteps = Tuning.i("dig.ahead.steps", 5);
        if (aheadSteps > 1 && !mc.player.isUsingItem()) {
            Vec3d eye = mc.player.getEyePos();
            ahead:
            for (int k = 2; k <= aheadSteps; k++) {
                if (pathIdx + k >= path.size()) break;
                Vec3d nk = path.get(pathIdx + k);
                if (Math.abs(nk.y - path.get(pathIdx).y) > 0.5) break; // the tunnel turns up or down there
                BlockPos sk = BlockPos.ofFloored(nk.x, pos.y + 0.2, nk.z);
                for (BlockPos c : low ? new BlockPos[] {sk} : new BlockPos[] {sk.up(), sk}) {
                    BlockState st = mc.world.getBlockState(c);
                    if (!FlightPathfinder.blocks(mc.world, c, st)) continue;
                    if (pendingBreak.containsKey(c.asLong()) && mc.player.age - pendingBreak.get(c.asLong()) < Tuning.i("dig.pending.ticks", 16)) continue;
                    if (eye.squaredDistanceTo(Vec3d.ofCenter(c)) > 20.25 || noMine.contains(c.asLong()) || !FlightPathfinder.minable(mc.world, c, st)) break ahead;
                    dig(c);
                    break ahead;
                }
            }
        }
        if (waiting) return true;
        double dx = next.x - pos.x, dz = next.z - pos.z, l = Math.hypot(dx, dz);
        if (l > 0.05) {
            // crawling goes at the Speed module's pace too (with Speed on, a crawl is as fast as a run)
            double sp = Math.min(crawling && !Tuning.b("walk.use.speed", true) ? Tuning.d("tunnel.crawl.speed", 0.1) : walkSpeed(), l);
            groundNudge = new Vec3d(dx / l * sp, 0, dz / l * sp);
            mc.player.setYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
        }
        if (mc.player.age % 40 == 0) LOG.info("[VG] tunnel on foot: at node {}/{} pos=({})", pathIdx, path.size(), v(pos));
        return true;
    }

    /**
     * Trapped in a pocket: lay a straight 1x1 path from here towards the destination (the compass direction closest
     * to it first, then the others, then up/down), through rock that's safe to dig (never next to lava/water), until
     * it comes out into open space. The normal digging then follows it. False if no direction works.
     */
    private boolean startTunnel() {
        BlockPos start = startBlock();
        double tdx = targetX.get() + 0.5 - mc.player.getX(), tdz = targetZ.get() + 0.5 - mc.player.getZ();
        int[][] dirs = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, -1, 0}, {0, 1, 0}};
        Integer[] order = {0, 1, 2, 3, 4, 5};
        java.util.Arrays.sort(order, (a, b) -> Double.compare(dirs[b][0] * tdx + dirs[b][2] * tdz - Math.abs(dirs[b][1]) * 1e6,
            dirs[a][0] * tdx + dirs[a][2] * tdz - Math.abs(dirs[a][1]) * 1e6));
        int maxLen = Tuning.i("tunnel.max", 40);
        List<Vec3d> best = null;
        int bestDir = -1;
        java.util.TreeSet<String> hard = new java.util.TreeSet<>(java.util.Comparator.reverseOrder()); // (obsidian before bedrock)
        for (int oi : order) {
            int[] d = dirs[oi];
            ArrayList<Vec3d> pts = new ArrayList<>();
            pts.add(new Vec3d(start.getX() + 0.5, start.getY() + NODE_Y, start.getZ() + 0.5));
            int rock = 0, airRun = 0;
            boolean ok = false;
            for (int i = 1; i <= maxLen; i++) {
                BlockPos c = start.add(d[0] * i, d[1] * i, d[2] * i);
                if (c.getY() <= mc.world.getBottomY() + 2 || c.getY() >= mc.world.getTopYInclusive() - 2) break;
                if (!mc.world.getChunkManager().isChunkLoaded(c.getX() >> 4, c.getZ() >> 4)) {
                    ok = rock > 0;
                    break;
                }
                BlockState st = mc.world.getBlockState(c);
                if (!st.getFluidState().isEmpty()) break; // lava / water in the way: not this direction
                if (d[1] == 0) {
                    BlockPos head = c.up();
                    BlockState hs = mc.world.getBlockState(head);
                    if (!hs.getFluidState().isEmpty()) break;
                    if (FlightPathfinder.blocks(mc.world, head, hs) && (noMine.contains(head.asLong()) || !FlightPathfinder.minable(mc.world, head, hs))) {
                        noteHard(hard, head, hs);
                        break;
                    }
                }
                if (FlightPathfinder.blocks(mc.world, c, st)) {
                    if (noMine.contains(c.asLong()) || !FlightPathfinder.minable(mc.world, c, st)) {
                        noteHard(hard, c, st);
                        break;
                    }
                    rock++;
                    airRun = 0;
                }
                else if (FlightPathfinder.lavaAbove(mc.world, c.getX(), c.getY(), c.getZ(), 24)) break;
                else airRun++;
                pts.add(new Vec3d(c.getX() + 0.5, c.getY() + NODE_Y, c.getZ() + 0.5));
                if (rock > 0 && airRun >= 3) {
                    ok = true; // through the rock and out the other side
                    break;
                }
                if (i == maxLen) ok = rock > 0;
            }
            if (ok && pts.size() > 3) {
                best = pts;
                bestDir = oi;
                break;
            }
        }
        if (best == null) {
            LOG.info("[VG] trapped at ({}) but no direction is safe to tunnel {}", v(mc.player.getEntityPos()), hard);
            if (walledIn > 0 && !blockedIn) {
                blockedIn = true;
                m.error(hard.isEmpty() ? "Walled in, and nothing here is safe to dig." : "Walled in by " + String.join(" and ", hard) + " - can't dig out.");
            }
            return false;
        }
        path = best;
        for (Vec3d node : best) plannedMine.add(BlockPos.ofFloored(node).asLong());
        pathIdx = 0;
        pathReachesGoal = false;
        pathEndsAtFrontier = false;
        noCarrotTicks = 0;
        tunneling = digSaid = true;
        blockedIn = false;
        mineModeTicks = Math.max(mineModeTicks, 1200);
        search = null;
        ticksSinceSearch = 0;
        int[] d = dirs[bestDir];
        m.warning("No way out of here - tunnelling %d blocks %s.", best.size() - 1,
            d[1] > 0 ? "up" : d[1] < 0 ? "down" : d[0] > 0 ? "east" : d[0] < 0 ? "west" : d[2] > 0 ? "south" : "north");
        LOG.info("[VG] TUNNEL from {} dir=({},{},{}) len={}", start.toShortString(), d[0], d[1], d[2], best.size() - 1);
        return true;
    }

    private BlockPos pmTarget;
    private int pmStart;
    private boolean pmStopped; // the STOP for it is sent
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap pendingBreak = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(); // STOP sent, waiting for the server

    /**
     * One tick of mining a block with the best hotbar tool. Blocks that would break instantly (netherrack with a good
     * pickaxe while standing) are refused by 6b6t when broken in a single tick - those are mined by packets over a few
     * ticks instead, and we wait for the server to remove the block (no client-side guess, so no ghost blocks).
     */
    private void mineTick(BlockPos t) {
        // eating (Auto Gap / Auto Eat) comes first: switching to the pickaxe every tick cancels it - which is how the bot
        // burned from 18.8 to 7.7 hp in a lava pocket without the golden apple ever being eaten
        if (mc.player.isUsingItem() || mc.options.useKey.isPressed()) return;
        BlockState st = mc.world.getBlockState(t);
        FindItemResult tool = InvUtils.findFastestTool(st);
        if (tool.found() && tool.isHotbar()) InvUtils.swap(tool.slot(), false);
        float delta = st.calcBlockBreakingDelta(mc.player, mc.world, t);
        // standing on the ground: make sure the server knows it before we dig (see onSend)
        if (mc.player.isOnGround() && Tuning.b("dig.ground.truth", true)) groundTruthForDigging();
        boolean truth = mc.player.isOnGround() && !groundSpoofed() && Tuning.b("dig.ground.truth", true);
        if (delta < Tuning.d("dig.packet.above", 0.5)) {
            pmTarget = null;
            lookDo(t, () -> BlockUtils.breakBlock(t, true));
            return;
        }
        // breaks in one hit (netherrack with a good pickaxe) and the server knows we're standing: one packet, like vanilla
        if (instantOff && mc.player.age - instantOffAge > 1200) instantOff = false;
        boolean instant = truth && delta >= 1.0f && !instantOff && Tuning.b("dig.instant", true);
        int need = instant ? 0 : Math.max(Tuning.i("dig.min.ticks", 4), (int) Math.ceil(1.0 / Math.max(delta, 0.01)) + 1);
        int retry = instant ? Tuning.i("dig.instant.retry", 8) : need + 20;
        BlockPos target = t.toImmutable();
        if (!target.equals(pmTarget) || mc.player.age - pmStart > retry) {
            // (retries of the SAME block in a row, and only for a minute: four scattered retries over a whole flight -
            // most of them during a pull-back storm, when the server takes nothing - switched one-hit breaks off for good)
            if (instant && !target.equals(pmTarget)) instantFails = 0;
            if (instant && target.equals(pmTarget) && ++instantFails >= Tuning.i("dig.instant.fails", 4)) {
                instantOff = true;
                instantOffAge = mc.player.age;
                instantFails = 0;
                LOG.info("[VG] the server isn't taking one-hit breaks ({} sent) - timed breaks for a minute", instantBreaks);
            }
            if (instant) {
                instantBreaks++;
                pendingBreak.put(target.asLong(), mc.player.age);
                if (instantBreaks == 1 || instantBreaks % 200 == 0) LOG.info("[VG] one-hit breaks: {} sent, {} retried", instantBreaks, instantFails);
            }
            pmTarget = target;
            pmStart = mc.player.age;
            pmStopped = false;
            lookDo(target, () -> {
                mc.getNetworkHandler().sendPacket(new net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket(
                    net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, target, net.minecraft.util.math.Direction.UP));
                mc.player.swingHand(Hand.MAIN_HAND);
            });
        }
        else if (!instant && !pmStopped && mc.player.age - pmStart >= need) {
            // (not only on that very tick: one missed, e.g. to eat, and the block was started over a second later)
            pmStopped = true;
            pmStart = mc.player.age - need; // (as long to wait for the server as when it is on time)
            lookDo(target, () -> {
                mc.getNetworkHandler().sendPacket(new net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket(
                    net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, target, net.minecraft.util.math.Direction.UP));
                mc.player.swingHand(Hand.MAIN_HAND);
            });
            pendingBreak.put(target.asLong(), mc.player.age);
        }
    }

    /**
     * Look at the block and do it - except while gliding: the server's glide simulation flies where we look, and a look
     * at a wall next to us flies it into that wall (fly-into-wall damage while hovering to dig).
     */
    private void lookDo(BlockPos t, Runnable r) {
        if (mc.player.isGliding() && !Tuning.b("dig.rotate.gliding", false)) r.run();
        else Rotations.rotate(Rotations.getYaw(t), Rotations.getPitch(t), 50, r);
    }

    /** The nearest diggable block in the way between us and a spot (our body swept along the straight line to it). */
    private BlockPos blockerTowards(Vec3d to) {
        Vec3d pos = mc.player.getEntityPos();
        Box box = mc.player.getBoundingBox().stretch(to.subtract(pos)).expand(0.05);
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos b : BlockPos.iterate(MathHelper.floor(box.minX), MathHelper.floor(box.minY), MathHelper.floor(box.minZ),
            MathHelper.floor(box.maxX), MathHelper.floor(box.maxY), MathHelper.floor(box.maxZ))) {
            BlockState st = mc.world.getBlockState(b);
            if (!FlightPathfinder.blocks(mc.world, b, st) || !stuckDiggable(b) || noMine.contains(b.asLong())) continue;
            double d = Vec3d.ofCenter(b).squaredDistanceTo(pos);
            if (d < bestD) {
                bestD = d;
                best = b.toImmutable();
            }
        }
        return best;
    }

    /** Mine pos for one tick (best hotbar tool, look at it). False once it's taken 20 s (then it's left alone). */
    private boolean dig(BlockPos target) {
        if (mc.player.age - lastBrokeAge < Tuning.i("dig.gap.ticks", 1)) return true;
        if (!target.equals(digging)) {
            digging = target.toImmutable();
            digTicks = 0;
            LOG.info("[VG] digging out {} ({}) at ({})", digging, mc.world.getBlockState(digging).getBlock(), v(mc.player.getEntityPos()));
        }
        if (++digTicks > 400) {
            m.warning("Couldn't break %d %d %d in 20 seconds - leaving it.", target.getX(), target.getY(), target.getZ());
            noMine.add(target.asLong());
            digging = null;
            return false;
        }
        mineTick(digging);
        return true;
    }

    /**
     * Last resort: flying, should be moving, but hasn't got more than a block anywhere in 3 s - dig out whatever's
     * around us that's in the way, the block nearest to where we want to go first.
     */
    private void updateDigOut(Vec3d pos, boolean gliding) {
        if (digOutTarget != null && (mineTarget != null || mending || phase != Phase.Flying)) {
            digOutTarget = null; // the path digger has a block of its own: two targets at once cancel each other's progress
            stillTicks = 0;
            return;
        }
        if (digOutTarget != null) {
            BlockState st = mc.world.getBlockState(digOutTarget);
            if (!FlightPathfinder.blocks(mc.world, digOutTarget, st)) { // broken: try moving again
                digOutTarget = null;
                stillTicks = 20;
                replanNow = true;
            }
            else if (!dig(digOutTarget)) {
                digOutTarget = null;
                stillTicks = 20;
            }
            return;
        }

        // (lostTicks, not noCarrotTicks: with nothing in sight the route is planned again every 6 ticks, which started that
        // one from 0 and with it the 3 seconds counted here - so this never came to digging)
        boolean tryingToMove = dbgOurMove.length() > 0.05 || (!path.isEmpty() && lostTicks > 3);
        if (!gliding || phase != Phase.Flying || mineTarget != null || mending || setbackTicks > 0 || path.isEmpty() || !tryingToMove || waitingForChunks(pos, 4)) {
            stillAnchor = pos;
            stillTicks = 0;
            return;
        }
        if (stillAnchor == null || pos.distanceTo(stillAnchor) > 1) {
            stillAnchor = pos;
            stillTicks = 0;
            return;
        }
        ++stillTicks;
        if (stillTicks == Tuning.i("still.creep.ticks", 20) && creepTicks == 0) {
            snapshot("not moving for 1 s while trying to");
            creepTicks = Tuning.i("creep.ticks", 60);
            replanNow = true;
        }
        if (stillTicks < Tuning.i("still.dig.ticks", 60) || !mayDig()) return;
        stillTicks = 0;

        Vec3d toward = path.get(Math.min(path.size() - 1, pathIdx + 1));
        if (toward.distanceTo(pos) < 0.3) toward = path.get(Math.min(path.size() - 1, pathIdx + 2));
        Vec3d dir = toward.subtract(pos);
        if (dir.lengthSquared() > 1e-6) dir = dir.normalize().multiply(0.6);
        Box box = mc.player.getBoundingBox().expand(0.2).stretch(dir);
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos b : BlockPos.iterate(MathHelper.floor(box.minX), MathHelper.floor(box.minY), MathHelper.floor(box.minZ),
            MathHelper.floor(box.maxX), MathHelper.floor(box.maxY), MathHelper.floor(box.maxZ))) {
            BlockState st = mc.world.getBlockState(b);
            if (!FlightPathfinder.blocks(mc.world, b, st) || !stuckDiggable(b)) continue;
            double d = Vec3d.ofCenter(b).squaredDistanceTo(toward);
            if (d < bestD) {
                bestD = d;
                best = b.toImmutable();
            }
        }
        if (best == null) {
            LOG.info("[VG] really stuck at ({}) but nothing around is safe to dig", v(pos));
            snapshot("really stuck, nothing safe to dig");
            return;
        }
        snapshot("really stuck, digging out " + best.toShortString());
        digOutTarget = best;
        m.warning("Really stuck - digging out %d %d %d.", best.getX(), best.getY(), best.getZ());
    }

    /** The next path node or two has a block in it (a hole to dig): fly to the node before it, then mine it. */
    private void updateMining(Vec3d pos, boolean gliding) {
        BlockPos prev = mineTarget;
        mineTarget = null;
        digHold = null;
        if (path.isEmpty() || phase != Phase.Flying || !gliding || mending) {
            mineTicks = 0;
            return;
        }
        int last = path.size() - 1;
        for (int k = Math.max(1, pathIdx); k <= Math.min(last, pathIdx + 2); k++) {
            BlockPos feet = BlockPos.ofFloored(path.get(k));
            BlockState st = mc.world.getBlockState(feet);
            // lava on a route planned under fire resistance is not "a block in the way": it used to trigger a new plan
            // every tick, and the bot wandered back and forth inside the lava sea
            if (lavaOkNow && st.getFluidState().isIn(FluidTags.LAVA) && st.getCollisionShape(mc.world, feet).isEmpty()) continue;
            if (!FlightPathfinder.blocks(mc.world, feet, st)) {
                if (brokeAge.containsKey(feet.asLong()) && mc.player.age - brokeAge.get(feet.asLong()) < Tuning.i("dig.confirm.ticks", 8)) {
                    digHold = path.get(k - 1);
                    break;
                }
                continue;
            }
            brokeAge.remove(feet.asLong()); // solid (again): the server put it back, dig it once more
            if (!tunneling && !plannedMine.contains(feet.asLong()) && Tuning.b("mine.planned.only", true)) {
                // solid, but the route was planned through here as open air (planned before this chunk had loaded): don't
                // dig along a route that was never meant to be dug (it goes diagonally, which a 1x1 hole can't) - plan again
                if (mc.player.age - unplannedLogAge > 40) {
                    unplannedLogAge = mc.player.age;
                    LOG.info("[VG] {} on the route is solid but was planned as open air - planning again", feet.toShortString());
                }
                replanNow = true;
                return;
            }
            if (!mayDig() || noMine.contains(feet.asLong()) || !FlightPathfinder.minable(mc.world, feet, st)) {
                replanNow = true; // something's in the way that we won't dig: plan around it
                tunneling = false;
                return;
            }
            mineTarget = feet.toImmutable();
            mineFrom = path.get(k - 1);
            break;
        }
        if (mineTarget == null) {
            mineTicks = 0;
            lineupTicks = 0;
            return;
        }
        // Digging is done on foot: once we're inside the hole (floor right under us, no room to stand), close the elytra
        // and crawl - a crawl breaks rock in one hit and goes at the Speed module's pace; digging while gliding is five
        // times slower per block (a 35-block tunnel took 27 s in the air). So: tunnels are 1x1, crawled.
        if (Tuning.b("dig.on.foot", true) && !mc.player.isInLava() && mc.player.age - glideCloseAge > 40) {
            double px = mc.player.getX(), py = mc.player.getY(), pz = mc.player.getZ();
            double drop = -net.minecraft.entity.Entity.adjustMovementForCollisions(mc.player, new Vec3d(0, -0.5, 0), mc.player.getBoundingBox(), mc.world, java.util.List.of()).y;
            boolean cantStand = !mc.world.isSpaceEmpty(mc.player, new Box(px - 0.3, py, pz - 0.3, px + 0.3, py + 1.8, pz + 0.3));
            if (drop < 0.49 && cantStand) {
                glideCloseAge = mc.player.age;
                if (srvGlide == 1) mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
                mc.player.stopGliding();
                pendingStartAge = -1;
                LOG.info("[VG] in the hole at ({}) - elytra closed, digging on foot from here", v(pos));
                return;
            }
        }
        if (!mineTarget.equals(prev)) {
            mineTicks = 0;
            lineupTicks = 0;
            LOG.info("[VG] digging {} ({}) from ({})", mineTarget, mc.world.getBlockState(mineTarget).getBlock(), v(mineFrom));
        }
        if (pos.distanceTo(mineFrom) > 0.3) { // get lined up first (onMove)
            // ...but if we can't get there (a diagonal step between two 1x1 holes, a block the server put back): dig
            // what's between us and that spot instead of hovering in front of it
            if (++lineupTicks > Tuning.i("mine.lineup.ticks", 40)) {
                BlockPos blk = blockerTowards(mineFrom);
                if (lineupTicks == Tuning.i("mine.lineup.ticks", 40) + 1) {
                    LOG.info("[VG] can't line up at ({}) to dig {} from ({}) - clearing {}", v(pos), mineTarget.toShortString(), v(mineFrom), blk == null ? "nothing (no diggable block in between)" : blk.toShortString());
                    snapshot("can't line up to dig");
                }
                if (blk != null && lineupTicks < 400) {
                    if (!dig(blk)) noMine.add(blk.asLong());
                }
                else if (blk == null && lineupTicks < Tuning.i("mine.lineup.giveup", 120)) { /* give the move a little longer */ }
                else {
                    m.warning("Can't get to %d %d %d to dig - looking for another way.", mineTarget.getX(), mineTarget.getY(), mineTarget.getZ());
                    noMine.add(mineTarget.asLong());
                    mineTarget = null;
                    mineTicks = 0;
                    lineupTicks = 0;
                    replanNow = true;
                    tunneling = false;
                }
            }
            return;
        }
        lineupTicks = 0;

        if (++mineTicks > 400) {
            m.warning("Couldn't dig through %d %d %d in 20 seconds - looking for another way.", mineTarget.getX(), mineTarget.getY(), mineTarget.getZ());
            noMine.add(mineTarget.asLong());
            mineTarget = null;
            mineTicks = 0;
            replanNow = true;
            return;
        }
        BlockPos target = mineTarget;
        mineTick(target);
    }

    private static String v(Vec3d a) {
        return String.format("%.2f %.2f %.2f", a.x, a.y, a.z);
    }

    /**
     * Onto the landing spot: over it first, then straight down, slowing near the ground. (It went down as soon as it was
     * within 0.9 blocks of the spot, beside it if it couldn't get over it, and kept going down past it: on the bench it slid
     * down a wall next to a spot it couldn't get into, 18 blocks to the lava sea, and hovered there for good.)
     */
    private Vec3d landingMove(Vec3d pos, double sV) {
        Vec3d spot = goalNode != null ? Vec3d.ofBottomCenter(goalNode) : (path.isEmpty() ? pos : path.getLast());
        double dx = MathHelper.clamp(spot.x - pos.x, -0.5, 0.5), dz = MathHelper.clamp(spot.z - pos.z, -0.5, 0.5);
        double ground = pos.y - spot.y;
        if (ground < -0.05) return new Vec3d(dx, Math.min(sV, -ground), dz); // below it: back up
        double down = Math.hypot(spot.x - pos.x, spot.z - pos.z) > Tuning.d("land.over", 0.25) ? 0 : MathHelper.clamp(ground * 0.4, 0.1, sV);
        return new Vec3d(dx, -Math.min(down, ground + 0.05), dz);
    }

    /**
     * Landing and not getting any closer to the spot (2 s), or not down after 20 s: give that spot up and fly to another
     * one; after 3, stop and hover where it is. False when it has given up (and the tick should end there).
     */
    private boolean landingStuck(Vec3d pos) {
        Vec3d spot = goalNode != null ? Vec3d.ofBottomCenter(goalNode) : (path.isEmpty() ? pos : path.getLast());
        double d = pos.distanceTo(spot);
        landTicks++;
        if (d < landBest - 0.05) {
            landBest = d;
            landStall = 0;
        }
        else landStall++;
        if (landStall < Tuning.i("land.stall.ticks", 40) && landTicks < Tuning.i("land.max.ticks", 400)) return true;
        LOG.info("[VG] can't get down onto the landing spot {} ({} ticks, {} blocks from it) - trying another", goalNode == null ? "?" : goalNode.toShortString(), landTicks, String.format("%.2f", d));
        if (goalNode != null) badSpots.add(goalNode.asLong());
        if (++landFails >= 3) {
            if (emergencyLanding) {
                logoutPaused("Elytra worn out, no spare and no way down to a landing spot near " + targetString() + " - logged out.");
                return false;
            }
            m.warning("Couldn't get down onto any landing spot near %s - stopped, hovering here.", targetString());
            m.toggle();
            return false;
        }
        phase = Phase.Flying;
        goalNode = null;
        landSpots = null;
        goalCheckAge = 0;
        search = null; // (a way to the spot just given up)
        path = new ArrayList<>();
        pathIdx = 0;
        pathReachesGoal = false;
        replanNow = true;
        return false;
    }

    /** The furthest point along the path we can fly to in a straight line from here. */
    private Vec3d pickCarrot(Vec3d pos) {
        if (path.isEmpty()) return null;
        pathIdx = nearestIndex(pos, Math.max(0, pathIdx - 16), Math.min(path.size(), pathIdx + 96));

        int last = path.size() - 1;
        int[] ahead = {80, 64, 48, 32, 24, 16, 12, 8, 6, 4, 3, 2, 1};

        // with room to spare: furthest point we can get to keeping a block's distance from everything
        double roomyPad = Math.max(hitboxPadding.get(), Math.min(1.0, blockDistance.get()));
        if (roomyPad > hitboxPadding.get() + 1e-3) {
            int t = -1;
            for (int a : ahead) {
                int j = Math.min(last, pathIdx + a);
                if (j == t) continue;
                t = j;
                if (a < 2) break; // right next to us: not worth a wide check, use the normal one below
                Vec3d p = path.get(j);
                if (p.distanceTo(pos) > 96) continue;
                if (j < last && p.distanceTo(pos) < 0.05) continue; // we're on it: not somewhere to go
                if (clearLine(pos, p, roomyPad)) {
                    noCarrotTicks = lostTicks = 0;
                    carrotIdx = j;
                    carrotTight = false;
                    return p;
                }
            }
        }

        int tried = -1;
        for (int a : ahead) {
            int j = Math.min(last, pathIdx + a);
            if (j == tried) continue;
            tried = j;
            Vec3d p = path.get(j);
            if (p.distanceTo(pos) > 96) continue;
            if (j < last && p.distanceTo(pos) < 0.05) continue; // we're on it: not somewhere to go
            boolean roomy = clearLine(pos, p, hitboxPadding.get());
            if (roomy || (a <= 4 && clearLine(pos, p, 0.05))) {
                noCarrotTicks = lostTicks = 0;
                carrotIdx = j;
                carrotTight = !roomy;
                return p;
            }
        }

        // nothing in sight: the world changed or we got knocked off the path
        noCarrotTicks++;
        lostTicks++;
        if (noCarrotTicks == 6) replanNow = true;
        return null;
    }

    private int nearestIndex(Vec3d pos, int from, int to) {
        int best = from;
        double bestD = Double.MAX_VALUE;
        for (int i = from; i < to; i++) {
            double d = path.get(i).squaredDistanceTo(pos);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        // the route runs into a dead end and comes back out past the same spot (a piece added at its end): take the LATER
        // pass, i.e. skip the trip into the dead end - otherwise "nearest" flips between the two and we go back and forth
        double lim = (Math.sqrt(bestD) + 0.3) * (Math.sqrt(bestD) + 0.3);
        for (int i = to - 1; i > best; i--) {
            if (path.get(i).squaredDistanceTo(pos) <= lim) {
                if (i - best > 3 && mc.player.age - loopLogAge > 100) {
                    loopLogAge = mc.player.age;
                    LOG.info("[VG] route passes here twice (nodes {} and {}) - skipping the loop", best, i);
                }
                return i;
            }
        }
        return best;
    }

    /** Can our gliding hitbox go straight from a to b without touching anything? */
    private boolean clearLine(Vec3d a, Vec3d b, double pad) {
        double below = Math.min(pad, Tuning.d("pad.below.max", 0.05));
        Box box = new Box(a.x - 0.3 - pad, a.y - below, a.z - 0.3 - pad, a.x + 0.3 + pad, a.y + 0.6 + pad, a.z + 0.3 + pad);
        Vec3d d = b.subtract(a);
        if (d.lengthSquared() < 1e-8) return true;
        int n = Math.max(1, (int) Math.ceil(d.length() / 0.3));
        // margin from lava for choosing where to fly; creeping / final-move checks (pad < 0) only avoid the lava itself
        double lm = lavaOkNow ? 0 : pad < 0 ? Tuning.d("lava.margin.creep", 0.0) : pad <= 0.051 ? Tuning.d("lava.margin.tight", 0.7) : Tuning.d("lava.margin", 1.2);
        Box lavaBox = new Box(a.x - 0.3 - lm, a.y - lm, a.z - 0.3 - lm, a.x + 0.3 + lm, a.y + 0.6 + lm, a.z + 0.3 + lm);
        for (int i = 1; i <= n; i++) {
            Vec3d off = d.multiply(i / (double) n);
            if (!clearBox(box.offset(off))) return false;
            if (lm > 0 && lavaIn(lavaBox.offset(off))) return false;
        }
        return true;
    }

    /** Any lava block the box overlaps (just the lava itself - no margins, no lava falls). */
    private boolean lavaTouches(Box b) {
        BlockPos.Mutable q = new BlockPos.Mutable();
        for (int x = MathHelper.floor(b.minX + 1e-3); x <= MathHelper.floor(b.maxX - 1e-3); x++) {
            for (int y = MathHelper.floor(b.minY + 1e-3); y <= MathHelper.floor(b.maxY - 1e-3); y++) {
                for (int z = MathHelper.floor(b.minZ + 1e-3); z <= MathHelper.floor(b.maxZ - 1e-3); z++) {
                    q.set(x, y, z);
                    if (mc.world.getBlockState(q).getFluidState().isIn(FluidTags.LAVA)) return true;
                }
            }
        }
        return false;
    }

    private boolean lavaIn(Box b) {
        BlockPos.Mutable q = new BlockPos.Mutable();
        for (int x = MathHelper.floor(b.minX); x <= MathHelper.ceil(b.maxX) - 1; x++) {
            for (int z = MathHelper.floor(b.minZ); z <= MathHelper.ceil(b.maxZ) - 1; z++) {
                for (int y = MathHelper.floor(b.minY); y <= MathHelper.ceil(b.maxY) - 1; y++) {
                    q.set(x, y, z);
                    if (mc.world.getBlockState(q).getFluidState().isIn(FluidTags.LAVA)) return true;
                }
                // a lava fall coming down onto this column?
                if (FlightPathfinder.lavaAbove(mc.world, x, MathHelper.ceil(b.maxY) - 1, z, Tuning.i("lava.fall.range", 24))) return true;
            }
        }
        return false;
    }

    private final BlockPos.Mutable cpos = new BlockPos.Mutable();

    private boolean clearBox(Box b) {
        int x1 = MathHelper.floor(b.minX), y1 = MathHelper.floor(b.minY), z1 = MathHelper.floor(b.minZ);
        int x2 = MathHelper.ceil(b.maxX) - 1, y2 = MathHelper.ceil(b.maxY) - 1, z2 = MathHelper.ceil(b.maxZ) - 1; // touching isn't overlapping
        for (int x = x1; x <= x2; x++) {
            for (int z = z1; z <= z2; z++) {
                if (waitForChunks.get() && (!mc.world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)
                    || FlightPathfinder.EMPTY_IS_UNLOADED && TerrainProvider.isPlaceholder(mc.world, x >> 4, z >> 4))) return false; // an empty placeholder is not air
                for (int y = y1; y <= y2; y++) {
                    cpos.set(x, y, z);
                    BlockState cs = mc.world.getBlockState(cpos);
                    if (lavaOkNow && cs.getFluidState().isIn(FluidTags.LAVA) && cs.getCollisionShape(mc.world, cpos).isEmpty()) continue;
                    if (FlightPathfinder.blocks(mc.world, cpos, cs)) return false;
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ render

    @Override
    public String routeLine() {
        if (planner == null) return null;
        return planner.describe() + (guideOffTicks > 0 ? " - set aside for " + guideOffTicks / 20 + " s: it got nowhere with it" : "");
    }

    /**
     * How far from the camera a line may be drawn. The game clips everything beyond its far plane, which is
     * max(render distance * 64, cloud range * 16) blocks: only 128 at render distance 2, so the far part of the path
     * vanished. Keep 10% inside it.
     */
    private double farReach() {
        float far = mc.gameRenderer.getFarPlaneDistance();
        return Math.max(16, far * 0.9);
    }

    /**
     * Draws a-b; any part farther than reach from the camera is pulled in along its line of sight to reach, which puts it
     * on the same pixels (a point and its pulled-in copy lie on the same ray from the eye), so it stays visible.
     */
    private void farLine(Render3DEvent event, Vec3d cam, double reach, Vec3d a, Vec3d b, Color color) {
        double da = a.distanceTo(cam), db = b.distanceTo(cam);
        if (da <= reach && db <= reach) {
            event.renderer.line(a.x, a.y, a.z, b.x, b.y, b.z, color);
            return;
        }
        if (da > reach && db > reach) {
            Vec3d pa = pullIn(cam, a, da, reach), pb = pullIn(cam, b, db, reach);
            event.renderer.line(pa.x, pa.y, pa.z, pb.x, pb.y, pb.z, color);
            return;
        }
        // one end inside: draw the inside part as it is, up to where the segment crosses the sphere, the rest pulled in
        Vec3d in = da <= reach ? a : b, out = da <= reach ? b : a;
        Vec3d d = out.subtract(in), f = in.subtract(cam);
        double qa = d.lengthSquared(), qb = 2 * f.dotProduct(d), qc = f.lengthSquared() - reach * reach;
        double t = (-qb + Math.sqrt(Math.max(0, qb * qb - 4 * qa * qc))) / (2 * qa);
        Vec3d mid = in.add(d.multiply(MathHelper.clamp(t, 0, 1)));
        event.renderer.line(in.x, in.y, in.z, mid.x, mid.y, mid.z, color);
        Vec3d po = pullIn(cam, out, out.distanceTo(cam), reach);
        event.renderer.line(mid.x, mid.y, mid.z, po.x, po.y, po.z, color);
    }

    private static Vec3d pullIn(Vec3d cam, Vec3d p, double dist, double reach) {
        return cam.add(p.subtract(cam).multiply(reach / dist));
    }

    @Override
    public void render(Render3DEvent event) {
        Vec3d cam = mc.gameRenderer.getCamera().getCameraPos();
        double reach = farReach();
        if (m.goalBeacon.get()) renderBeacon(event, cam, reach);
        if (m.renderAim.get() && mc.player != null) renderAim(event, cam, reach);
        if (!renderPath.get() || path.isEmpty()) return;
        int end = Math.min(path.size() - 1, pathIdx + 600);
        boolean predicting = TerrainProvider.current() != null;
        long lastKey = Long.MIN_VALUE;
        boolean lastPredicted = false;
        // fade-path: full for the first stretch ahead, then fading out (and nothing after that)
        boolean fade = m.fadePath.get();
        double fadeFrom = Tuning.d("fade.from", 24), fadeTo = Math.max(fadeFrom + 1, Tuning.d("fade.to", 64)), along = 0;
        for (int i = Math.max(0, pathIdx); i < end; i++) {
            Vec3d a = path.get(i), b = path.get(i + 1);
            boolean predicted = false;
            if (predicting) {
                // a segment in a chunk that isn't really loaded (not sent yet, or an empty placeholder) rests on prediction
                int cx = MathHelper.floor(b.x) >> 4, cz = MathHelper.floor(b.z) >> 4;
                long key = net.minecraft.util.math.ChunkPos.toLong(cx, cz);
                if (key != lastKey) {
                    lastKey = key;
                    lastPredicted = !mc.world.getChunkManager().isChunkLoaded(cx, cz) || TerrainProvider.isPlaceholder(mc.world, cx, cz);
                }
                predicted = lastPredicted;
            }
            Color c = predicted ? m.predictedPathColor.get() : pathColor.get();
            if (fade) {
                along += a.distanceTo(b);
                if (along >= fadeTo) break;
                if (along > fadeFrom) c = new Color(c.r, c.g, c.b, (int) (c.a * (fadeTo - along) / (fadeTo - fadeFrom)));
            }
            farLine(event, cam, reach, a.add(0, 0.2, 0), b.add(0, 0.2, 0), c);
        }
        if (guide != null && m.renderLongRoute.get() && !fade) {
            if (guideLineOf != guide || guideLineFrom != path) {
                guideLineOf = guide;
                guideLineFrom = path;
                BlockPos from = BlockPos.ofFloored(path.getLast());
                guideLine = new ArrayList<>();
                for (double[] p : guide.route(from.getX(), from.getY(), from.getZ(), 1000)) guideLine.add(new Vec3d(p[0], p[1], p[2]));
            }
            Vec3d a = path.getLast();
            for (Vec3d b : guideLine) {
                farLine(event, cam, reach, a, b, m.longRouteColor.get());
                a = b;
            }
        }
        if (goalNode != null) event.renderer.box(goalNode, goalColor.get(), goalColor.get(), ShapeMode.Lines, 0);
        if (mineTarget != null) event.renderer.box(mineTarget, pathColor.get(), pathColor.get(), ShapeMode.Lines, 0);
        if (digOutTarget != null) event.renderer.box(digOutTarget, pathColor.get(), pathColor.get(), ShapeMode.Lines, 0);
    }

    /**
     * goal-beacon: a column over the destination from the bottom of the world to the top. Close by it is a see-through box;
     * past the far plane its middle line is drawn pulled in (farLine), so it still shows where the goal is.
     */
    private void renderBeacon(Render3DEvent event, Vec3d cam, double reach) {
        if (mc.world == null) return;
        double x = goalNode != null ? goalNode.getX() : targetX.get(), z = goalNode != null ? goalNode.getZ() : targetZ.get();
        double bottom = mc.world.getBottomY(), top = mc.world.getTopYInclusive() + 1;
        Color line = goalColor.get();
        if (Math.hypot(x + 0.5 - cam.x, z + 0.5 - cam.z) < reach - 8) {
            Color side = new Color(line.r, line.g, line.b, Math.min(line.a, 50));
            event.renderer.box(x, bottom, z, x + 1, top, z + 1, side, line, ShapeMode.Both, 0);
        }
        else farLine(event, cam, reach, new Vec3d(x + 0.5, bottom, z + 0.5), new Vec3d(x + 0.5, top, z + 0.5), line);
    }

    /** render-aim: a line to the point the steering aims at, and the move it chose with the stop planned after it. */
    private void renderAim(Render3DEvent event, Vec3d cam, double reach) {
        Color c = m.aimColor.get();
        Vec3d at = mc.player.getEntityPos().add(0, 0.3, 0);
        if (dbgCarrot != null) farLine(event, cam, reach, at, dbgCarrot.add(0, 0.3, 0), c); // (just the line: no box at its end)
        if (roofStraight || path.isEmpty() || pilot.aim() == null) return;
        Vec3d last = at;
        Color plan = new Color(c.r, c.g, c.b, Math.max(40, c.a / 2));
        for (Vec3d p : pilot.plan()) {
            Vec3d q = p.add(0, 0.3, 0);
            event.renderer.line(last.x, last.y, last.z, q.x, q.y, q.z, plan);
            last = q;
        }
    }

    @Override
    public boolean holdingKey(KeyBinding key) {
        return holdingForward && key == mc.options.forwardKey;
    }

}

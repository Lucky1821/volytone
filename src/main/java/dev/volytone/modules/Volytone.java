package dev.volytone.modules;

import com.volytrafly.modules.movement.volytrafly.VolytraFly;
import dev.volytone.brain.BrainImpl;
import dev.volytone.api.Brain;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import meteordevelopment.meteorclient.events.entity.player.PlayerMoveEvent;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.game.ReceiveMessageEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.BlockUpdateEvent;
import meteordevelopment.meteorclient.events.world.ChunkDataEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.mixininterface.IVec3d;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.misc.AutoReconnect;
import meteordevelopment.meteorclient.utils.misc.input.Input;
import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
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
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Volytone: its settings and the event hooks (not a Meteor module, like Baritone). All the flying logic is the "brain" ({@link BrainImpl}).
 */
public class Volytone {
    public enum Arrive { Land, Hover }

    public enum Rotate { ServerOnly, Camera, None }

    public static Volytone INSTANCE;

    /** The one Volytone (null before the addon starts). */
    public static Volytone get() {
        return INSTANCE;
    }

    // Not a Meteor module (like Baritone): no entry on the Modules page, no keybind, not in the active-modules HUD. Started
    // with .vgoto or from the World Map; its settings are in the Volytone tab and saved in meteor-client/volytone.nbt.
    public final String name = "volytone";
    public final String title = "Volytone";
    public final Settings settings = new Settings();
    protected final MinecraftClient mc = MinecraftClient.getInstance();
    private boolean active;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("Volytone");

    public final SettingGroup sgArrival = settings.createGroup("Arrival");
    public final SettingGroup sgFlight = settings.createGroup("Flight");
    public final SettingGroup sgPathing = settings.createGroup("Pathing");
    public final SettingGroup sgRender = settings.createGroup("Render");
    public final SettingGroup sgPredict = settings.createGroup("Predict terrain");
    public final SettingGroup sgChat = settings.createGroup("Chat");

    // --- destination: set by .vgoto and the World Map, not a setting (not shown, not saved) ---
    public final Coord targetX = new Coord(0), targetZ = new Coord(0), targetY = new Coord(120);

    /** One coordinate of the destination. */
    public static final class Coord {
        private volatile int value;

        Coord(int value) {
            this.value = value;
        }

        public int get() {
            return value;
        }

        public void set(int value) {
            this.value = value;
        }
    }

    public final Setting<Arrive> arrive = sgArrival.add(new EnumSetting.Builder<Arrive>()
        .name("arrive")
        .description("")
        .defaultValue(Arrive.Land)
        .build()
    );

    // --- flight ---
    public final Setting<Integer> cruiseHeight = sgFlight.add(new IntSetting.Builder()
        .name("cruise-height")
        .description("Height to travel at in the Overworld and the End while the destination is still far away (climbs higher over anything taller). In the Nether it travels at y 95 (nether.cruise.y in TUNING.md), or above the roof when it starts up there.")
        .defaultValue(200)
        .range(-64, 320)
        .sliderRange(64, 320)
        .build()
    );

    public final Setting<Double> speed = sgFlight.add(new DoubleSetting.Builder()
        .name("speed")
        .description("0 = Volytrafly's horizontal speed.")
        .defaultValue(0)
        .min(0)
        .sliderRange(0, 200)
        .decimalPlaces(0)
        .build()
    );

    /** Top horizontal speed in blocks/tick: speed, or VolytraFly's own when it is 0 (never below VolytraFly's start speed). */
    public double topSpeed(double vfSpeed, double vfStart) {
        return dev.volytone.Speeds.top(speed.get(), vfSpeed, vfStart);
    }

    /** The lowest speed setting that counts (blocks/second): VolytraFly's start speed. NaN when VolytraFly isn't there. */
    public static double speedFloorBps() {
        VolytraFly vf = Modules.get() == null ? null : Modules.get().get(VolytraFly.class);
        return vf == null ? Double.NaN : dev.volytone.Speeds.floor(vf.startSpeed.get()) * 20;
    }

    public final Setting<Boolean> predictTerrain = sgPredict.add(new BoolSetting.Builder()
        .name("predict-terrain")
        .description("")
        .defaultValue(true)
        .build()
    );

    public final Setting<String> terrainSeed = sgPredict.add(new StringSetting.Builder()
        .name("terrain-seed")
        .description("default = 6b6t's seed")
        .defaultValue("-4172144997902289642")
        .visible(predictTerrain::get)
        .build()
    );

    public final Setting<Integer> predictionCacheMb = sgPredict.add(new IntSetting.Builder()
        .name("prediction-cache-mb")
        .description("Memory for predicted chunks (8 KB each). The oldest are dropped beyond this.")
        .defaultValue(128).range(16, 128).sliderRange(16, 128)
        .visible(predictTerrain::get)
        .build()
    );

    public final Setting<Boolean> endlessPrediction = sgPredict.add(new BoolSetting.Builder()
        .name("endless-prediction")
        .description("")
        .defaultValue(false)
        .visible(predictTerrain::get)
        .build()
    );

    public final Setting<Integer> predictionWarmup = sgPredict.add(new IntSetting.Builder()
        .name("prediction-warmup")
        .description("Seconds to wait on the ground at the start of a flight")
        .defaultValue(2)
        .visible(predictTerrain::get)
        .build()
    );

    public final Setting<Integer> predictionLookahead = sgPredict.add(new IntSetting.Builder()
        .name("prediction-lookahead")
        .description("how many chunks ahead of you, towards the goal, to predict first (9 chunks wide). with endless-prediction on, it goes further once these are done.")
        .defaultValue(48)
        .visible(predictTerrain::get)
        .build()
    );

    public final Setting<Integer> predictionTolerance = sgPredict.add(new IntSetting.Builder()
        .name("prediction-tolerance")
        .description("How much a predicted chunk may differ from the real one (percent of its solid / lava cells)")
        .defaultValue(80)
        .visible(predictTerrain::get)
        .build()
    );

    public final Setting<Boolean> nativePathfinder = sgPredict.add(new BoolSetting.Builder()
        .name("1.12-pathfinder")
        .description("(native A*, 1.12 terrain).")
        .defaultValue(false)
        .visible(() -> dev.volytone.brain.pathing.NativePathfinderBackend.ENABLED && predictTerrain.get())
        .build()
    );

    public final Setting<Boolean> waitForChunks = sgFlight.add(new BoolSetting.Builder()
        .name("wait-for-chunks")
        .description("Never fly into chunks that haven't loaded yet: waits at their edge until they do. Off: the path still goes round them as if they were walls, but the steering's straight-line checks (and the straight flight on the Nether roof) count them as empty air, so it can fly into terrain it can't see.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Rotate> rotate = sgFlight.add(new EnumSetting.Builder<Rotate>()
        .name("rotate")
        .description("ServerOnly: the server sees you facing the way you fly, your camera stays free (like Baritone's free look). Camera: turn your camera too. None: don't touch rotation.")
        .defaultValue(Rotate.ServerOnly)
        .build()
    );

    public final Setting<Integer> cruiseDistance = sgFlight.add(new IntSetting.Builder()
        .name("cruise-distance")
        .description("Only climb to cruise-height when the destination is at least this far away; shorter trips stay near the height you're at.")
        .defaultValue(500)
        .range(0, 100_000)
        .sliderRange(0, 2000)
        .build()
    );

    public final Setting<Double> hitboxPadding = sgFlight.add(new DoubleSetting.Builder()
        .name("hitbox-padding")
        .description("Extra room kept around you when flying straight between path points. Raise it (~1) if the server pulls you back near walls.")
        .defaultValue(1.5)
        .range(0, 1.5)
        .sliderRange(0, 1.5)
        .build()
    );

    public final Setting<Integer> setbackPause = sgFlight.add(new IntSetting.Builder()
        .name("setback-pause")
        .description("When the server pulls you back (rubberband), hover this many ticks before carrying on.")
        .defaultValue(2)
        .range(0, 100)
        .sliderRange(0, 40)
        .build()
    );

    public final Setting<Boolean> slowOnSetback = sgFlight.add(new BoolSetting.Builder()
        .name("slow-on-setback")
        .description("Each rubberband lowers the speed a bit (it creeps back up after a while with none).")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> allowNetherRoof = sgFlight.add(new BoolSetting.Builder()
        .name("allow-nether-roof")
        .description("")
        .defaultValue(true)
        .build()
    );

    /** allow-nether-roof is on and the player is up on the Nether's roof. */
    public boolean onNetherRoof() {
        return allowNetherRoof.get() && mc.world != null && mc.player != null && mc.world.getRegistryKey() == net.minecraft.world.World.NETHER
            && mc.player.getY() >= ROOF_TOP;
    }

    /** Feet height on top of the Nether's bedrock roof. */
    public static final double ROOF_TOP = 128;

    public final Setting<Boolean> enableVolytraFly = sgFlight.add(new BoolSetting.Builder()
        .name("enable-volytrafly")
        .description("Turn VolytraFly on when a goto starts (and off again after landing, if it was off before).")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> goalWaypoint = sgArrival.add(new BoolSetting.Builder()
        .name("goal-waypoint")
        .description("Show the goal as a green 'Volytone Goal' waypoint in Xaero's Minimap while flying (gone again when it stops).")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> logoutOnArrival = sgArrival.add(new BoolSetting.Builder()
        .name("logout-on-arrival")
        .description("Disconnect once it has landed at (or reached, in hover mode) the destination. Not after an emergency landing. Turns Auto Reconnect off so it stays logged out.")
        .defaultValue(false)
        .build()
    );

    // --- pause ---
    public final SettingGroup sgPause = settings.createGroup("Pause");

    public final Setting<Boolean> pauseOnLogout = sgPause.add(new BoolSetting.Builder()
        .name("pause-on-logout")
        .description("Pause the goto instead of stopping it when you log out or the server restarts (also when the server says it restarts in 15 s): the goal stays, .vgoto resume carries on.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> resumeOnLogin = sgPause.add(new BoolSetting.Builder()
        .name("resume-on-login")
        .description("Carry on by itself once you are back in the world where a log out or a restart paused it. Not after a .vgoto pause, nor after a log out to stay alive.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Integer> returnDistance = sgPause.add(new IntSetting.Builder()
        .name("return-distance")
        .description("Resuming within this many blocks of where it was paused: fly back there first and carry on from there. Further away: a new path straight to the goal.")
        .defaultValue(500)
        .range(0, 100_000)
        .sliderRange(0, 2000)
        .build()
    );

    // --- elytra ---
    public final SettingGroup sgElytra = settings.createGroup("Elytra");

    public final Setting<Integer> minDurability = sgElytra.add(new IntSetting.Builder()
        .name("min-durability")
        .description("Elytra durability to act at (gliding uses 1 per second).")
        .defaultValue(15)
        .range(2, 400)
        .sliderRange(2, 100)
        .build()
    );

    public final Setting<Boolean> swapElytra = sgElytra.add(new BoolSetting.Builder()
        .name("swap-elytra")
        .description("Put on a fresher elytra from your inventory when the worn one gets to min-durability.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Boolean> mendWithXp = sgElytra.add(new BoolSetting.Builder()
        .name("mend-with-xp")
        .description("Elytra has Mending and you carry XP bottles: at mend-at durability, stop a few blocks above the ground and throw bottles until it's repaired (tried before swapping elytras).")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> mendAt = sgElytra.add(new IntSetting.Builder()
        .name("mend-at")
        .description("Durability to start mending at. Leave room above min-durability: it may have to go down to the ground first.")
        .defaultValue(80)
        .range(2, 430)
        .sliderRange(20, 300)
        .visible(mendWithXp::get)
        .build()
    );

    public final Setting<Boolean> emergencyLand = sgElytra.add(new BoolSetting.Builder()
        .name("emergency-land")
        .description("No spare elytra: land where you are and log out (Auto Reconnect is turned off so it stays out), instead of flying on until it breaks mid-air.")
        .defaultValue(true)
        .build()
    );

    // --- pathing ---
    public final Setting<Integer> searchRadius = sgPathing.add(new IntSetting.Builder()
        .name("search-radius")
        .description("How far ahead each path is planned (also capped by your render distance).")
        .defaultValue(256)
        .range(32, 512)
        .sliderRange(32, 256)
        .build()
    );

    public final Setting<Integer> maxNodes = sgPathing.add(new IntSetting.Builder()
        .name("max-nodes")
        .description("Most blocks one search may look at before it settles for the closest it got.")
        .defaultValue(300_000)
        .range(10_000, 3_000_000)
        .sliderRange(50_000, 1_000_000)
        .build()
    );

    public final Setting<Integer> computeMs = sgPathing.add(new IntSetting.Builder()
        .name("ms-per-tick")
        .description("Only with search.thread = false in TUNING.md: milliseconds of each game tick spent path searching. Normally the search runs on its own thread and costs no frames.")
        .defaultValue(8)
        .range(1, 40)
        .sliderRange(1, 25)
        .build()
    );

    public final Setting<Boolean> allowLowGaps = sgPathing.add(new BoolSetting.Builder()
        .name("allow-1-high-gaps")
        .description("Let paths go through 1x1 holes and 1-high crawl gaps (an open elytra is only 0.6 tall). Only used when there's no roomier way. If the elytra closes in one you drop to the floor and have to crawl out - it can't take off there.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Double> wallAvoidance = sgPathing.add(new DoubleSetting.Builder()
        .name("wall-avoidance")
        .description("How hard paths try to keep a block away from walls, floors and ceilings.")
        .defaultValue(3.0)
        .range(0, 5)
        .sliderRange(0, 3)
        .build()
    );

    public final Setting<Boolean> mineThrough = sgPathing.add(new BoolSetting.Builder()
        .name("mine-through-walls")
        .description("When there's no way around (no route found, or stuck), dig 1x1 holes through walls. Never next to water/lava, under sand/gravel, or obsidian-hard blocks. Mining while flying is 5x slower than on the ground.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> digWhenStuck = sgPathing.add(new BoolSetting.Builder()
        .name("dig-when-stuck")
        .description("Walled in with no way out: dig out, even with mine-through-walls off. Not through obsidian or bedrock.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Integer> mineCost = sgPathing.add(new IntSetting.Builder()
        .name("mine-cost")
        .description("While digging is allowed: how many blocks of detour digging one block is worth (higher = only dig when going around is really long).")
        .defaultValue(40)
        .range(1, 1000)
        .sliderRange(5, 200)
        .visible(() -> mineThrough.get() || digWhenStuck.get())
        .build()
    );

    public final Setting<Double> braking = sgFlight.add(new DoubleSetting.Builder()
        .name("braking")
        .description("Only while landing, and for the old steering (pilot.enable = false in TUNING.md): speed allowed per block of clear way ahead (blocks/tick per block). Otherwise it always plans to be able to stop in time.")
        .defaultValue(0.05)
        .range(0.02, 2)
        .sliderRange(0.05, 1)
        .build()
    );

    public final Setting<Boolean> keepVfSink = sgFlight.add(new BoolSetting.Builder()
        .name("keep-volytrafly-sink")
        .description("VolytraFly always sinks a tiny bit while gliding (its fall-multiplier). Keep that while flying level or hovering instead of holding perfectly still - an elytra that never drops looks like flying to the server.")
        .defaultValue(true)
        .build()
    );

    // (was wall-distance, 1 by default: another name, so that a 1 saved long ago doesn't stay)
    public final Setting<Double> blockDistance = sgFlight.add(new DoubleSetting.Builder()
        .name("block-distance")
        .description("Distance to keep from blocks at full speed, where there is room for it; less the slower it flies, so that tight spots can still be passed. It slows down where a passage is too narrow for that.")
        .defaultValue(3.0)
        .range(0.5, 3)
        .sliderRange(0.5, 3)
        .build()
    );

    public final Setting<Boolean> followVfRamp = sgFlight.add(new BoolSetting.Builder()
        .name("follow-volytrafly-ramp")
        .description("Only while landing, and for the old steering (pilot.enable = false in TUNING.md): never go faster than VolytraFly itself would right now. The normal steering works VolytraFly's ramp out itself: any speed up to 3 blocks/tick at once, above that as fast as VolytraFly's acceleration settings allow.")
        .defaultValue(true)
        .build()
    );

    public final Setting<Double> acceleration = sgFlight.add(new DoubleSetting.Builder()
        .name("acceleration")
        .description("")
        .defaultValue(2.0)
        .range(0.01, 5)
        .sliderRange(0.05, 2)
        .build()
    );

    // --- render ---
    public final Setting<Boolean> renderPath = sgRender.add(new BoolSetting.Builder()
        .name("render-path")
        .description("Draw the path.")
        .defaultValue(true)
        .build()
    );

    public final Setting<SettingColor> pathColor = sgRender.add(new ColorSetting.Builder()
        .name("path-color")
        .defaultValue(new SettingColor(255, 128, 0, 255))
        .visible(renderPath::get)
        .build()
    );

    public final Setting<SettingColor> predictedPathColor = sgRender.add(new ColorSetting.Builder()
        .name("predicted-path-color")
        .description("Colour of the parts of the path that run through predicted terrain.")
        .defaultValue(new SettingColor(170, 70, 255, 255))
        .visible(renderPath::get)
        .build()
    );

    public final Setting<Boolean> renderLongRoute = sgRender.add(new BoolSetting.Builder()
        .name("render-long-route")
        .description("")
        .defaultValue(true)
        .visible(renderPath::get)
        .build()
    );

    public final Setting<SettingColor> longRouteColor = sgRender.add(new ColorSetting.Builder()
        .name("long-route-color")
        .defaultValue(new SettingColor(70, 160, 255, 130))
        .visible(() -> renderPath.get() && renderLongRoute.get())
        .build()
    );

    public final Setting<Boolean> fadePath = sgRender.add(new BoolSetting.Builder()
        .name("fade-path")
        .description("Draw only the path just ahead.")
        .defaultValue(false)
        .visible(renderPath::get)
        .build()
    );

    public final Setting<Boolean> goalBeacon = sgRender.add(new BoolSetting.Builder()
        .name("goal-beacon")
        .description("A column like a beacon beam at the goal.")
        .defaultValue(false)
        .build()
    );

    public final Setting<SettingColor> goalColor = sgRender.add(new ColorSetting.Builder()
        .name("goal-color")
        .defaultValue(new SettingColor(0, 255, 70, 255))
        .visible(() -> renderPath.get() || goalBeacon.get())
        .build()
    );

    public final Setting<Boolean> renderAim = sgRender.add(new BoolSetting.Builder()
        .name("render-aim")
        .description("")
        .defaultValue(false)
        .build()
    );

    public final Setting<SettingColor> aimColor = sgRender.add(new ColorSetting.Builder()
        .name("aim-color")
        .defaultValue(new SettingColor(255, 255, 255, 200))
        .visible(renderAim::get)
        .build()
    );

    // --- chat ---
    public final Setting<Boolean> chatSpam = sgChat.add(new BoolSetting.Builder()
        .name("chat-spam")
        .description("Every message (modules turned on, landing spot, waiting for chunks...). Off: only the ones that matter - where it flies, arrival, landing, elytra, warnings and errors.")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> logAsToast = sgChat.add(new BoolSetting.Builder()
        .name("log-as-toast")
        .description("")
        .defaultValue(false)
        .build()
    );

    public final Setting<Boolean> censorCoordinates = sgChat.add(new BoolSetting.Builder()
        .name("censor-coordinates")
        .description("Write <censored> instead of coordinates in the messages")
        .defaultValue(false)
        .build()
    );

    // --- debug ---
    public final SettingGroup sgDebug = settings.createGroup("Debug");

    public final Setting<Boolean> debugLog = sgDebug.add(new BoolSetting.Builder()
        .name("debug-log")
        .description("")
        .defaultValue(false)
        .build()
    );

    /** We turned VolytraFly on (turn it off again after landing). */
    public boolean weEnabledVf;

    private Brain brain;
    private int brainErrors;
    private long brainErrorMsgAt;

    public Volytone() {
        INSTANCE = this;
    }

    public boolean isActive() {
        return active;
    }

    /** On / off, the way a Meteor module turns: hooked to the event bus only while on (and in a world). */
    public void toggle() {
        boolean inWorld = mc.world != null && mc.player != null;
        if (!active) {
            active = true;
            settings.onActivated();
            if (inWorld) {
                MeteorClient.EVENT_BUS.subscribe(this);
                onActivate();
            }
        }
        else {
            active = false;
            if (inWorld) {
                MeteorClient.EVENT_BUS.unsubscribe(this);
                onDeactivate();
            }
        }
    }

    public void info(String message, Object... args) {
        send(0, message, args);
    }

    /** A message only shown with chat-spam on. */
    public void chatter(String message, Object... args) {
        if (chatSpam.get()) send(0, message, args);
    }

    public void warning(String message, Object... args) {
        send(1, message, args);
    }

    public void error(String message, Object... args) {
        send(2, message, args);
    }

    /** The last message shown as a toast (game thread). */
    private net.minecraft.client.toast.SystemToast lastToast;

    /** Info (0), warning (1) or error (2): coordinates censored if asked, in the chat or as a toast. */
    private void send(int kind, String message, Object... args) {
        String text = censor(args.length == 0 ? message : String.format(message, args));
        if (logAsToast.get()) {
            Text head = Text.literal(kind == 0 ? title : kind == 1 ? title + ": warning" : title + ": error"), body = Text.literal(text);
            mc.execute(() -> {
                // (SystemToast.show makes the toast as wide as its first text on one line and keeps that width for the texts
                // after it: a long one ran off the screen, a longer next one out of its frame. So a new toast each time, its text
                // in lines of 200 pixels, and the one before it goes away.)
                if (lastToast != null) lastToast.hide();
                lastToast = net.minecraft.client.toast.SystemToast.create(mc, net.minecraft.client.toast.SystemToast.Type.PERIODIC_NOTIFICATION, head, body);
                mc.getToastManager().add(lastToast);
            });
            return;
        }
        ChatUtils.forceNextPrefixClass(getClass());
        if (kind == 0) ChatUtils.infoPrefix(title, "%s", text);
        else if (kind == 1) ChatUtils.warningPrefix(title, "%s", text);
        else ChatUtils.errorPrefix(title, "%s", text);
    }

    /** The text with its coordinates replaced, when censor-coordinates is on. */
    public String censor(String text) {
        return censorCoordinates.get() ? dev.volytone.Censor.coordinates(text) : text;
    }

    private Brain brain() {
        if (brain == null) brain = new BrainImpl(this);
        return brain;
    }

    private boolean safe(String what, Runnable r) {
        long t0 = System.nanoTime();
        try {
            r.run();
            return true;
        }
        catch (Throwable t) {
            LOG.error("[VG] error in " + what, t);
            long now = System.currentTimeMillis();
            if (now - brainErrorMsgAt > 5000) {
                brainErrorMsgAt = now;
                error("Error in %s: %s (details in latest.log)", what, t.toString());
            }
            if (++brainErrors > 40 && isActive()) {
                brainErrors = 0;
                error("Too many errors - stopping.");
                toggle();
            }
            return false;
        }
        finally {
            dev.volytone.brain.FpsLog.spent(what, System.nanoTime() - t0);
        }
    }

    /** VolytraFlyMixin: should VolytraFly treat this key as held by the player? */
    public static boolean isHoldingKey(KeyBinding key) {
        Volytone g = INSTANCE;
        if (g == null || !g.isActive() || g.brain == null) return false;
        try {
            return g.brain.holdingKey(key);
        }
        catch (Throwable t) {
            return false;
        }
    }

    /** Start (or redirect) a goto. y == null: land at x z. A paused goto is forgotten, unless this one is refused. */
    public void go(int x, Integer y, int z) {
        if (goTo(x, y, z, x, y, z)) dev.volytone.Pause.forget();
    }

    /** Fly to x y z, with the goal waypoint at wx wy wz (on the way back to a pause spot: the real goal). False when it was refused. */
    public boolean goTo(int x, Integer y, int z, int wx, Integer wy, int wz) {
        safe("go", () -> brain().go(x, y, z));
        // (not when the goto was refused, e.g. outside the world border: it is still flying to the old goal then)
        boolean taken = isActive() && targetX.get() == x && targetZ.get() == z;
        if (taken) {
            if (goalWaypoint.get()) dev.volytone.follow.GoalWaypoint.show(wx, wy, wz);
            else dev.volytone.follow.GoalWaypoint.clear();
        }
        return taken;
    }

    public String statusLine() {
        try {
            return brain().statusLine();
        }
        catch (Throwable t) {
            return "error: " + t;
        }
    }

    /** The long route through the Nether, in one line (null: there is none). */
    public String routeLine() {
        try {
            return isActive() ? brain().routeLine() : null;
        }
        catch (Throwable t) {
            return "error: " + t;
        }
    }

    private void onActivate() {
        brainErrors = 0;
        if (!safe("activate", () -> brain().activate()) && isActive()) toggle();
    }

    private void onDeactivate() {
        safe("deactivate", () -> brain().deactivate());
        dev.volytone.Pause.stopped();
        // (a paused goto keeps its waypoint: it was just paused, or a new goto was refused)
        if (dev.volytone.Pause.paused() == null) dev.volytone.follow.GoalWaypoint.clear();
        KeyBinding fwd = mc.options.forwardKey; // never leave forward stuck down
        fwd.setPressed(Input.isPressed(fwd));
    }

    /** A short state, for status lines. */
    public String getInfoString() {
        try {
            return brain().infoString();
        }
        catch (Throwable t) {
            return null;
        }
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        safe("tick", () -> dev.volytone.Pause.tickFlying(this));
        if (!isActive()) return;
        if (safe("tick", () -> brain().tick(event)) && brainErrors > 0 && mc.player != null && mc.player.age % 20 == 0) brainErrors--;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    private void onMove(PlayerMoveEvent event) {
        safe("move", () -> brain().move(event));
    }

    @EventHandler
    private void onPacket(PacketEvent.Receive event) {
        safe("packet", () -> brain().packet(event));
    }

    @EventHandler
    private void onChunk(ChunkDataEvent event) {
        if (event.chunk() != null) safe("chunk", () -> brain().chunk(event.chunk().getPos().x, event.chunk().getPos().z));
    }

    @EventHandler
    private void onBlock(BlockUpdateEvent event) {
        safe("block", () -> brain().block(event.pos.getX(), event.pos.getY(), event.pos.getZ()));
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        safe("render", () -> brain().render(event));
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        if (!isActive()) return;
        if (pauseOnLogout.get() && dev.volytone.Pause.pause(this, true)) {
            LOG.info("[VG] left the server - goto paused");
            return;
        }
        toggle();
    }

    /** 6b6t's restart warnings (from the server, not a player): "Server restarts in 15s", "Server shutting down". */
    private static final java.util.regex.Pattern RESTART = java.util.regex.Pattern.compile("^(?:<\\d{1,2}:\\d{2}(?::\\d{2})?> )?(?:Server restarts in (\\d+)s|Server shutting down)$");

    @EventHandler
    private void onChat(ReceiveMessageEvent event) {
        if (!isActive() || !pauseOnLogout.get() || event.getMessage() == null) return;
        java.util.regex.Matcher r = RESTART.matcher(event.getMessage().getString().trim());
        if (!r.matches()) return;
        if (r.group(1) != null && Integer.parseInt(r.group(1)) > 15) return;
        if (dev.volytone.Pause.pause(this, true)) dev.volytone.Pause.sayNextTick(resumeOnLogin.get() ? "The server is restarting - paused, it carries on by itself afterwards." : "The server is restarting - paused: .vgoto resume to carry on afterwards.");
    }
}

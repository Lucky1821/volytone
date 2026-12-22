package dev.volytone.commands;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.volytone.Pause;
import dev.volytone.brain.terrain.TerrainProvider;
import dev.volytone.follow.XaeroBridge;
import dev.volytone.modules.Volytone;
import meteordevelopment.meteorclient.commands.Command;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.command.CommandSource;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.List;

/** .vgoto x z | .vgoto x y z | .vgoto wp <name> | .vgoto speed [blocks/second] | .vgoto pause | .vgoto resume | .vgoto stop | .vgoto (status) */
public class VGotoCommand extends Command {
    public VGotoCommand() {
        super("vgoto", "Fly somewhere with VolytraFly, Baritone-style: .vgoto x z (land), .vgoto x y z (hover), .vgoto stop.", "vg");
    }

    @Override
    public void build(LiteralArgumentBuilder<CommandSource> builder) {
        builder.executes(ctx -> {
            Volytone g = Volytone.get();
            Pause.State p = Pause.paused();
            if (g.isActive()) info("%s", g.censor(String.format("Flying to %d %d: %s.", g.targetX.get(), g.targetZ.get(), g.statusLine())));
            else if (p != null) info("%s", g.censor(String.format("Paused: flying to %d %d, paused at %d %d %d. .vgoto resume to carry on, .vgoto stop to forget it.",
                p.x(), p.z(), (int) Math.floor(p.at().x), (int) Math.floor(p.at().y), (int) Math.floor(p.at().z))));
            else info("Not flying anywhere. Usage: .vgoto x z | .vgoto x y z | .vgoto ow x z | .vgoto speed <blocks/second> | .vgoto pause | .vgoto resume | .vgoto stop");
            return SINGLE_SUCCESS;
        });

        builder.then(literal("stop").executes(ctx -> {
            Volytone g = Volytone.get();
            boolean wasPaused = Pause.paused() != null;
            Pause.clear();
            if (g.isActive()) {
                g.toggle();
                info("Stopped.");
            }
            else if (wasPaused) info("The paused flight is forgotten.");
            else info("Not flying anywhere.");
            return SINGLE_SUCCESS;
        }));

        // .vgoto pause: stop flying but keep the goal (and its waypoint) - nothing searched or drawn until .vgoto resume
        builder.then(literal("pause").executes(ctx -> {
            Volytone g = Volytone.get();
            if (Pause.pause(g, false)) info("Paused - .vgoto resume to carry on.");
            else if (Pause.paused() != null) info("Already paused - .vgoto resume to carry on.");
            else info("Not flying anywhere.");
            return SINGLE_SUCCESS;
        }));

        builder.then(literal("resume").executes(ctx -> {
            Volytone g = Volytone.get();
            if (g.isActive()) info("Already flying.");
            else Pause.resume(g);
            return SINGLE_SUCCESS;
        }));

        // .vgoto speed: the top speed now; .vgoto speed <blocks/second>: change it (0 = VolytraFly's own), also while flying
        builder.then(literal("speed")
            .executes(ctx -> {
                double s = Volytone.get().speed.get(), floor = Volytone.speedFloorBps();
                if (s > 0 && s < floor) info("Top speed: set to %.0f blocks/second, but it never goes below VolytraFly's start speed, %.0f. Change it with .vgoto speed <blocks/second> (0 = VolytraFly's).", s, floor);
                else if (s > 0) info("Top speed: %.0f blocks/second. Change it with .vgoto speed <blocks/second> (0 = VolytraFly's).", s);
                else info("Top speed: VolytraFly's horizontal speed. Set one with .vgoto speed <blocks/second>.");
                return SINGLE_SUCCESS;
            })
            .then(argument("bps", DoubleArgumentType.doubleArg(0)).executes(ctx -> {
                double s = DoubleArgumentType.getDouble(ctx, "bps"), floor = Volytone.speedFloorBps();
                Volytone.get().speed.set(s);
                if (s > 0 && s < floor) info("Top speed set to %.0f blocks/second - it never goes below VolytraFly's start speed, so %.0f.", s, floor);
                else if (s > 0) info("Top speed set to %.0f blocks/second.", s);
                else info("Top speed: VolytraFly's horizontal speed.");
                return SINGLE_SUCCESS;
            })));

        // .vgoto predict: how the terrain predictor is doing; .vgoto predict test: check the generator against the real chunks around you
        builder.then(literal("predict")
            .executes(ctx -> {
                TerrainProvider p = TerrainProvider.current();
                if (p == null) info("Predict terrain isn't running: turn predict-terrain on, set terrain-seed and be in the Nether (brain/terrain/README.md).");
                else for (String line : p.describe()) info("%s", line);
                String route = Volytone.get().routeLine();
                if (route != null) info("long route: %s", route);
                return SINGLE_SUCCESS;
            })
            .then(literal("12").executes(ctx -> {
                for (String line : dev.volytone.brain.pathing.NativePathfinderBackend.describeAll()) info("%s", line);
                return SINGLE_SUCCESS;
            }))
            .then(literal("test").executes(ctx -> {
                TerrainProvider p = TerrainProvider.current();
                if (p == null || mc.world == null || mc.player == null) {
                    info("Predict terrain isn't running (see .vgoto predict).");
                    return SINGLE_SUCCESS;
                }
                p.startSelfTest(mc.world, mc.player, 6);
                info("Generating the chunks around you to compare them with the real ones. Run .vgoto predict in a few seconds: 'mean difference' is how well the generator matches this server (a few per cent is normal).");
                return SINGLE_SUCCESS;
            })));

        // A Xaero's Minimap waypoint of the current dimension, by name (tab completes the names)
        builder.then(literal("wp").then(argument("name", StringArgumentType.greedyString())
            .suggests((ctx, b) -> {
                try {
                    List<String> names = new ArrayList<>();
                    for (XaeroBridge.Wp w : XaeroBridge.waypoints()) if (w.name() != null) names.add(w.name());
                    return CommandSource.suggestMatching(names, b);
                }
                catch (Throwable t) {
                    return b.buildFuture();
                }
            })
            .executes(ctx -> {
                String want = StringArgumentType.getString(ctx, "name").trim();
                List<XaeroBridge.Wp> all;
                try {
                    all = XaeroBridge.waypoints();
                }
                catch (Throwable t) {
                    error("Couldn't read the Xaero waypoints (is Xaero's Minimap loaded?): %s", t.toString());
                    return SINGLE_SUCCESS;
                }
                XaeroBridge.Wp hit = null;
                List<String> close = new ArrayList<>();
                for (XaeroBridge.Wp w : all) {
                    if (w.name() == null) continue;
                    if (w.name().equalsIgnoreCase(want)) {
                        hit = w;
                        close.clear();
                        break;
                    }
                    if (w.name().toLowerCase().startsWith(want.toLowerCase())) close.add(w.name());
                }
                if (hit == null && close.size() == 1) {
                    for (XaeroBridge.Wp w : all) if (close.get(0).equals(w.name())) hit = w;
                }
                if (hit == null) {
                    if (close.isEmpty()) error("No waypoint called '%s' in this dimension.", want);
                    else error("'%s' matches several waypoints: %s", want, String.join(", ", close));
                    return SINGLE_SUCCESS;
                }
                info("%s", Volytone.get().censor(String.format("Going to waypoint %s at %d %d.", hit.name(), hit.x(), hit.z())));
                Volytone.get().go(hit.x(), null, hit.z());
                return SINGLE_SUCCESS;
            })));

        // Overworld coords: in the Nether, fly to x/8 z/8
        builder.then(literal("ow").then(argument("x", IntegerArgumentType.integer()).then(argument("z", IntegerArgumentType.integer())
            .executes(ctx -> {
                int x = IntegerArgumentType.getInteger(ctx, "x"), z = IntegerArgumentType.getInteger(ctx, "z");
                if (mc.world != null && mc.world.getRegistryKey() == World.NETHER) {
                    info("%s", Volytone.get().censor(String.format("Overworld %d %d = Nether %d %d.", x, z, Math.floorDiv(x, 8), Math.floorDiv(z, 8))));
                    x = Math.floorDiv(x, 8);
                    z = Math.floorDiv(z, 8);
                }
                Volytone.get().go(x, null, z);
                return SINGLE_SUCCESS;
            }))));

        builder.then(argument("x", IntegerArgumentType.integer())
            .then(argument("a", IntegerArgumentType.integer())
                .executes(ctx -> {
                    Volytone.get().go(IntegerArgumentType.getInteger(ctx, "x"), null, IntegerArgumentType.getInteger(ctx, "a"));
                    return SINGLE_SUCCESS;
                })
                .then(argument("b", IntegerArgumentType.integer())
                    .executes(ctx -> {
                        Volytone.get().go(IntegerArgumentType.getInteger(ctx, "x"), IntegerArgumentType.getInteger(ctx, "a"), IntegerArgumentType.getInteger(ctx, "b"));
                        return SINGLE_SUCCESS;
                    })
                )
            )
        );
    }
}

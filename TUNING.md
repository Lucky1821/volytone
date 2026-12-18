# Tuning values

Numbers used by the flight logic that have no setting in the Meteor menu, with their defaults. The defaults
are what worked in testing on 6b6t (Minecraft 1.21.11); other servers may want other values.

To change one without rebuilding, create `.minecraft/config/volytone.properties` with lines like
`lava.margin = 1.5`. The file is read again whenever it changes, also in the middle of a flight.

The ones that decide how close to blocks a flight in the Nether's caves gets: `pilot.cave.speed` (top speed there, in
blocks per tick, 10 by default: lower keeps further away), `path.tight.cost` (how
far round to go rather than through a narrow hole), and the settings `block-distance` and `wall-avoidance` in the menu.

How fast speed may change from one tick to the next follows what 6b6t accepts: braking and turning as hard as it likes
(`decel.max` and `dv.max` are 0, which means no limit; set them for a server that rubberbands on that), any speed up to
`accel.free.speed` at once, and above that VolytraFly's own ramp, from its `horizontal-acceleration-step` and
`horizontal-acceleration-plateau` settings.

What each one does is explained in the source where it is used: search `brain/BrainImpl.java` for the key.

| key | type | default |
| --- | --- | --- |
| `accel.floor` | number | `0.2` |
| `accel.free.speed` | number | `2.95` |
| `accel.horizontal` | true/false | `true` |
| `air.drift.max` | number | `0.05` |
| `air.drop.velocity` | true/false | `true` |
| `collide.resolve` | true/false | `true` |
| `creep.speed` | number | `0.6` |
| `creep.ticks` | whole number | `60` |
| `decel.max` | number | `0` |
| `decel.plan` | number | `0.15` |
| `dig.ahead.steps` | whole number | `5` |
| `dig.confirm.ticks` | whole number | `8` |
| `dig.gap.ticks` | whole number | `1` |
| `dig.ground.truth` | true/false | `true` |
| `dig.instant` | true/false | `true` |
| `dig.instant.fails` | whole number | `4` |
| `dig.instant.retry` | whole number | `8` |
| `dig.min.ticks` | whole number | `4` |
| `dig.mode.ticks` | whole number | `600` |
| `dig.on.foot` | true/false | `true` |
| `dig.packet.above` | number | `0.5` |
| `dig.pending.ticks` | whole number | `16` |
| `dig.rotate.gliding` | true/false | `false` |
| `dig.truth.hold` | whole number | `60` |
| `dv.free.below` | number | `0.25` |
| `dv.max` | number | `0` |
| `fade.from` | number | `24` |
| `fade.to` | number | `64` |
| `fireres.lava.paths` | true/false | `false` |
| `fireres.path.ticks` | whole number | `1500` |
| `floor.gap` | number | `0.12` |
| `foot.setbacks.max` | whole number | `5` |
| `fps.keep.minimized` | true/false | `true` |
| `frontier.replan.distance` | number | `24` |
| `frontier.replan.ticks` | whole number | `5` |
| `glide.confirm.ticks` | whole number | `20` |
| `glide.desync.fix` | true/false | `true` |
| `glide.wait.confirm` | true/false | `true` |
| `glide.wait.sink` | number | `0.0` |
| `helpers.enable` | true/false | `true` |
| `hover.lava.clear` | number | `1.5` |
| `hover.lava.rise` | number | `0.15` |
| `land.max.ticks` | whole number | `400` |
| `land.over` | number | `0.25` |
| `land.stall.ticks` | whole number | `40` |
| `lava.escape.speed` | number | `0.8` |
| `lava.exit.air.penalty` | number | `40` |
| `lava.fall.range` | whole number | `24` |
| `lava.hop.ticks` | whole number | `8` |
| `lava.margin` | number | `1.2` |
| `lava.margin.creep` | number | `0.0` |
| `lava.margin.tight` | number | `0.7` |
| `lava.still.ticks` | whole number | `20` |
| `log.takeoff` | true/false | `false` |
| `logout.hp` | number | `8` |
| `mine.lineup.giveup` | whole number | `120` |
| `mine.lineup.ticks` | whole number | `40` |
| `mine.planned.only` | true/false | `true` |
| `native.guide` | true/false | `true` |
| `native.guide.look` | number | `1.5` |
| `nether.cruise.weight` | number | `0.3` |
| `nether.empty.unloaded` | true/false | `true` |
| `nether.roof.stay` | true/false | `true` |
| `nether.cruise.y` | whole number | `95` |
| `pad.below.max` | number | `0.05` |
| `paired.adapt` | true/false | `true` |
| `paired.speed.cap` | number | `1.5` |
| `path.ceiling.weight` | number | `0.3` |
| `path.floor.clearance` | whole number | `10` |
| `path.floor.touch` | number | `15` |
| `path.floor.weight` | number | `0.5` |
| `path.lava.cost` | number | `20` |
| `path.lavaok.cost` | number | `6` |
| `path.mob.cost` | number | `12` |
| `path.mob.max` | whole number | `40` |
| `path.mob.radius` | number | `5` |
| `path.tight.cost` | number | `40` |
| `pilot.cave.speed` | number | `10` |
| `pilot.end.brake` | number | `0.15` |
| `pilot.creep.ticks` | whole number | `10` |
| `pilot.enable` | true/false | `true` |
| `pilot.full.speed` | number | `2` |
| `pilot.min.distance` | number | `0.15` |
| `pilot.near.cost` | number | `1` |
| `pilot.tries` | whole number | `60` |
| `predict.coarse` | true/false | `false` |
| `predict.coarse.length` | whole number | `80` |
| `predict.coarse.threads` | whole number | `2` |
| `predict.coarse.width` | whole number | `33` |
| `predict.extend.radius` | true/false | `true` |
| `predict.features` | true/false | `true` |
| `predict.length` | whole number | `125` |
| `predict.replan.ticks` | whole number | `20` |
| `predict.low` | whole number | `32` |
| `predict.structures` | true/false | `true` |
| `predict.surface.fast` | true/false | `true` |
| `predict.surface.check` | true/false | `false` |
| `predict.width` | whole number | `9` |
| `replan.ticks` | whole number | `100` |
| `roof.edge.margin` | number | `0.3` |
| `roof.height` | number | `1` |
| `roof.look` | number | `32` |
| `roof.look.ticks` | number | `20` |
| `roof.near` | number | `64` |
| `roof.near.ticks` | number | `10` |
| `roof.start.pad` | number | `0.5` |
| `route.change.dist` | number | `4` |
| `route.circle.ticks` | whole number | `3600` |
| `route.cut` | number | `30` |
| `route.cut.back` | number | `20` |
| `route.early` | number | `150` |
| `route.every.ticks` | whole number | `60` |
| `route.explore.ticks` | whole number | `5` |
| `route.deadend` | true/false | `true` |
| `route.deadend.back` | number | `100` |
| `route.deadend.cost` | number | `80` |
| `route.deadend.near` | number | `200` |
| `route.deadend.radius` | number | `32` |
| `route.far` | true/false | `true` |
| `route.far.length` | number | `3000` |
| `route.far.width` | number | `1200` |
| `route.far.adapt` | number | `10` |
| `route.far.adapt.margin` | number | `0.01` |
| `route.far.adapt.check` | true/false | `false` |
| `route.guide.near` | whole number | `2` |
| `route.guide.rough` | true/false | `true` |
| `route.hold.ticks` | whole number | `14` |
| `route.keep` | true/false | `true` |
| `route.leave` | number | `10` |
| `route.loop.gain` | number | `30` |
| `route.loop.near` | number | `10` |
| `route.most` | whole number | `6000` |
| `route.near` | number | `300` |
| `route.long` | true/false | `true` |
| `route.off.ticks` | whole number | `600` |
| `route.unknown` | number | `1` |
| `route.wait.ticks` | whole number | `30` |
| `route.weight` | number | `2` |
| `search.cubes` | true/false | `true` |
| `search.cubes.check` | true/false | `false` |
| `search.cubes.keep` | true/false | `false` |
| `search.extend` | true/false | `true` |
| `search.min.gain` | number | `16` |
| `search.ms.idle` | whole number | `20` |
| `search.quick.gain` | number | `150` |
| `search.quick.ticks` | whole number | `8` |
| `search.thread.wait.ms` | number | `2` |
| `search.thread` | true/false | `true` |
| `search.ticks.goal` | whole number | `100` |
| `search.ticks.max` | whole number | `160` |
| `search.ticks.partial` | whole number | `30` |
| `setback.cut` | number | `0.8` |
| `setback.keep.camera` | true/false | `true` |
| `setback.recover` | number | `1.15` |
| `setback.recover.ticks` | whole number | `100` |
| `setback.slow.speed` | number | `1.5` |
| `setback.slow.ticks` | whole number | `0` |
| `sim.pitch` | number | `90` |
| `sink.max` | number | `0.5` |
| `sink.min` | number | `0` |
| `snapshot.interval` | whole number | `40` |
| `speed.cap` | number | `0` |
| `speed.turn.min` | number | `0.8` |
| `stall.ticks` | whole number | `4` |
| `still.creep.ticks` | whole number | `20` |
| `still.dig.ticks` | whole number | `60` |
| `takeoff.airstuck.ticks` | whole number | `10` |
| `takeoff.block.only` | true/false | `true` |
| `takeoff.block.ticks` | whole number | `5` |
| `takeoff.fire.range` | whole number | `8` |
| `takeoff.fire.walk` | number | `0.2` |
| `takeoff.force.ticks` | whole number | `100` |
| `takeoff.lava.below` | number | `0` |
| `takeoff.low` | true/false | `false` |
| `takeoff.low.air` | number | `0.7` |
| `takeoff.min.air` | number | `0.7` |
| `takeoff.space` | number | `1.85` |
| `takeoff.stuck.radius` | number | `1.5` |
| `takeoff.stuck.ticks` | whole number | `60` |
| `takeoff.two.step` | true/false | `true` |
| `tick.catchup.min` | number | `0.0` |
| `tick.catchup.ms` | number | `30` |
| `tick.catchup.scale` | true/false | `false` |
| `tps.sync` | true/false | `false` |
| `tps.sync.below` | number | `19.0` |
| `tps.sync.min` | number | `0.5` |
| `trapped.gain` | number | `8` |
| `trapped.searches` | whole number | `2` |
| `tunnel.crawl.speed` | number | `0.1` |
| `tunnel.end.gain` | number | `16` |
| `tunnel.end.window` | whole number | `200` |
| `tunnel.max` | whole number | `40` |
| `tunnel.stand` | true/false | `false` |
| `tunnel.walk.max` | number | `0.4` |
| `tunnel.walk.speed` | number | `0.2` |
| `walk.noroom.ticks` | whole number | `20` |
| `walk.rock.ahead` | true/false | `false` |
| `walk.rock.nodes` | whole number | `4` |
| `walk.settle.ticks` | whole number | `5` |
| `walk.use.speed` | true/false | `true` |
| `watchdog.exempt.ticks` | whole number | `500` |
| `watchdog.ticks` | whole number | `200` |

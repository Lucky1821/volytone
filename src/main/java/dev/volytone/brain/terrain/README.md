# Predict terrain

`predict-terrain` lets the pathfinder plan through chunks the server hasn't sent yet, in the Nether, from the world seed.
Order of trust, always: REAL (loaded chunk) > PREDICTED (cache) > UNKNOWN (the route stops there; never taken for air).

## Pieces

| class | job |
| --- | --- |
| `TerrainProvider` | what the pathfinder asks; a worker thread and a helper; generates a corridor ahead; compares predicted and real chunks; never asks again for chunks the generator declined |
| `Corridor` | which chunks that corridor is made of, nearest first |
| `../route/RoutePlanner` | the long route: remembers the chunks seen, adds the predicted ones, works out the cheapest way through all of it every 3 seconds on its own thread |
| `../route/RouteMap`, `RouteChunk`, `RouteField` | its map, one chunk of it in 4x4x4 cells, and what comes out: the cost to go from every open place |
| `NetherTerrainGenerator` | the interface the generator is plugged in through |
| `NetherGeneratorFactory` | creates the generator (`gen/JavaNetherGenerator`) |
| `gen/JavaNetherGenerator` | adapter: the interface on one side, `VanillaNetherGenerator` on the other |
| `gen/VanillaNetherGenerator` | the stages: noise, surface, carvers, structures and features, lava falls, read-out |
| `gen/HellTerrain` | the noise stage: vanilla `ChunkNoiseSampler` + the built-in `minecraft:nether` noise settings |
| `gen/NetherStructures` | which structure starts where (fortress, bastion, ruined portal, fossil), and what fossils add to the noise |
| `gen/WorldgenData` | template pools and structure templates, read from the game's own jar |
| `gen/FeatureRegion` | vanilla's decoration step over a 3x3-chunk neighbourhood |
| `gen/StandInWorld` | the world structures and features are handed while they decorate |
| `gen/LavaFlow` | where the lava of a spring runs |
| `gen/NetherBiomes` | the seed's biomes, remembered per column |
| `PredictedChunk` | one chunk, two bits per block (solid, lava), 8 KB, plus the "uncertain" flag |
| `TerrainCache`, `TerrainValidator`, `TerrainTicker` | unchanged in purpose |

## What the generator does and doesn't do (Minecraft 1.21.11)

| stage | status |
| --- | --- |
| noise terrain, seed, legacy random source, lava sea (y < 32) | done, vanilla classes |
| carvers | done: vanilla `nether_cave`, the 17x17 chunks around, as `ChunkGenerator.carve` does. Assumes all Nether biomes carry only that carver (true in vanilla). Its block list (the tag `#nether_carver_replaceables`) is rebuilt by hand: tags aren't in the built-in registries, so before this fix the carver carved nothing and every cave was predicted solid (in a saved world: 91 459 cave cells over 117 chunks, all wrong; after: 0) |
| surfaces | done: vanilla's surface step, between the noise and the carvers. If it ever fails, only the bedrock is laid (by hand) and `.vgoto predict` says so |
| structures | done: fortresses, bastion remnants, ruined portals and nether fossils, with the game's own code, templates and random (`gen/NetherStructures`). Fossils have `terrain_adaptation: beard_thin`: they also shape the rock up to 12 blocks around them, at the noise stage. Tuning `predict.structures = false` leaves every chunk with a structure unknown |
| features | done, in every biome: glowstone, springs, magma, ores, basalt columns and pillars, delta pools, huge fungi... Tuning `predict.features = false` skips them (faster, less exact) |
| lava falls | done: the lava of a spring is followed to where it stops, with the game's rules. In a chunk nobody has stayed near it may not have run yet |

"UNKNOWN" = `PredictedChunk.markUncertain()`: not cached, the pathfinder waits for the real chunk. Only a structure that could
not be built does that now (none did in the measurements below); `.vgoto predict` names it.

## How well it matches

Measured outside the game against saved worlds (solid / lava / open per block, y 5-122, bedrock left out):

| saved world | chunks | unknown | mean difference | median |
| --- | --- | --- | --- | --- |
| singleplayer, every full chunk | 14 937 | 0 | 0.59 % | 0.00 % |
| - nether wastes | 4 679 | 0 | 0.10 % | 0.00 % |
| - soul sand valley | 2 943 | 0 | 0.04 % | 0.00 % |
| - basalt deltas | 2 641 | 0 | 0.98 % | 0.33 % |
| - crimson forest | 4 042 | 0 | 1.23 % | 0.32 % |
| - warped forest | 632 | 0 | 0.96 % | 0.19 % |
| - chunks with a bastion | 195 | 0 | 0.18 % | 0.00 % |
| - chunks with a fortress | 1 469 | 0 | 0.76 % | 0.05 % |
| 6b6t, chunks that belong to its published seed | 1 148 | 0 | 2.1 % | 0.5 % |

No singleplayer chunk differs by more than 12.1 %. Of the 1 743 chunks saved on 6b6t, 365 more were generated on this
machine with seed 0 when that save was opened, 229 are one base (dug out, a layer of white concrete in every chunk) and 1 is unexplained.

One thread makes a chunk in about 20 ms (a corridor 5 chunks wide, desktop machine). The first one after starting the game takes
6-9 s, so the generator gets ready as soon as you are in the Nether with `predict-terrain` on, not at take-off.

What stays different is almost all order: where the features of two neighbouring chunks overlap, the game's result depends on
which of them was generated first, which the seed doesn't tell (a huge fungus also counts another one's cap as a floor, a
basalt column another column). Trying four orders and keeping the best one per chunk takes the difference from 0.65 % to
0.24 %. On a flight into new land the server generates the chunks nearest to the player first, so the predictor decorates them
in the direction of the flight (`FeatureRegion.heading`).

## The seed

In singleplayer the world's own seed is used. On a server it is `terrain-seed`; left empty on 6b6t, the seed the server
publishes (blog.6b6t.org) is used, and another value there gives a warning. A wrong seed shows at once: about half of every
chunk differs. When 7 of the last 10 chunks differ by more than `prediction-tolerance`, prediction switches itself off - unless
30 chunks have matched before: then the seed is right, and the flight is over a place players dug out or built over.

## Native pathfinder

**Set aside:** off in this build (`NativePathfinderBackend.ENABLED = false`, library not bundled in `build.gradle`). Nothing
below runs until both are put back.

`pathing/NativePathfinderBackend` (+ `NativeChunkEncoder`, `NativeRouteAdapter`, `NativeGeometry`). Setting `12-pathfinder`,
command `.vgoto predict 12`.

- measured, not assumed: on a throw-away context the backend works out that `true` means solid, that inserting replaces and copies, and
  which of six axis orders the `boolean[]` uses. If the answers fit nothing, the backend turns itself off and says why.
- bound by reflection with exact signatures. If something doesn't match, the message lists what the jar really has.
- chunks: REAL over PREDICTED over solid fill (a chunk nobody knows is solid for the native side). Prediction dropped -> solid.
- routes: decoded, then walked cell by cell against REAL > PREDICTED > UNKNOWN and cut at the first blocked / unknown cell.
  `BrainImpl` uses the far end of the checked route as the target of the Java search while the goal is not loaded
  (`native.guide`, `native.guide.look` in TUNING.md). `FlightPathfinder` is unchanged.

**Signature:** `Signatures.PATHFIND_DESCRIPTOR` is `(JIIIIIIZZIZD)Ldev/babbaj/pathfinder/PathSegment;`, checked with `javap` against
`nether-pathfinder-1.6.jar` (the only `pathFind` overload; the result `PathSegment` has `boolean finished` and `long[] packed`).
What the five trailing arguments in `PATHFIND_TAIL` mean is not documented in the jar.

Measured outside the game against the 1.6 natives (Windows x86_64):
- `insertChunkData` only takes 16 x 16 x 256 (or 384) booleans, also for a context of max height 128: the arrays are 256 high,
  the Nether uses y 0..127 and the rows above are filled solid (`NativeGeometry.SIZE_Y`, `WORLD_Y`).
- the calibration then finds layout `Y_Z_X` (index `y * 256 + z * 16 + x`).
- route points use Minecraft 1.12's `BlockPos.toLong` packing (x 38-63, y 26-37, z 0-25), not 1.21's `asLong`.
- chunks that were never inserted are NOT solid for the library: a test route left the inserted area through them. The backend
  inserts solid fill around the corridor, and every route is checked against REAL > PREDICTED > UNKNOWN anyway.
- with a solid ring around a test world, the route went through a 4x4 hole in a wall, as it should.
A route whose points don't decode to plausible Nether positions starting at the player is still rejected.

## How far the Java search plans

Without prediction the search stops at the render distance (`search-radius` is capped by it). While prediction is running
(and hasn't switched itself off) the cap is raised by the length of the predicted corridor (minus one chunk), so the search actually reaches
it; `search-radius` stays the upper limit (raise it to use a long corridor). `predict.extend.radius = false`
in `volytone.properties` turns this off. Steering never enters an unloaded chunk, so a longer plan never means flying blind.

## Structures and features

They run as in `ChunkGenerator.generateFeatures`: population seed from the chunk's corner, then per step the structures that
reach into the chunk and the features of every biome in the 3x3 chunks, in the generator's own order
(`ChunkGeneratorAccessor`), each with its decorator seed. A chunk's decoration writes into its 8 neighbours, so one final chunk
needs 3x3 decorated chunks and 5x5 chunks of terrain; up to 400 chunks are kept (about 20-40 MB, outside the cache budget) so a
corridor generates each one about once. A feature that fails is left out and counted; a structure that fails leaves the chunks
it reaches unknown. Tags are not in the built-in registries, so the carver's block list and the structures' biomes are written
out in the code (without the first the carver carved nothing).

## The corridor (endless prediction)

Chunks are predicted in a corridor 9 chunks wide towards the goal (`predict.width`), nearest first, every chunk of it: points 16
blocks apart, as it once was, left holes on a diagonal course. It is 125 chunks (2000 blocks, `predict.length`) long; with
`endless-prediction` (default on) it then grows by 5 chunks at a time, up to 80 % of the cache. Its middle line goes forward with
the player but follows sideways only after 3 chunks: each chunk of that takes a whole new row. Chunks more than 2 behind the
player or 10 to the side are dropped every 5 seconds, and when the cache is full the ones farthest behind go first. A sharp turn
(new goal) starts it again from near. `.vgoto predict` shows how far it reaches (`corridor:`). Off: the corridor stops at
`prediction-lookahead`.

Before all that come the chunks the long route asks for: where it leaves the known terrain, up to 25 unknown chunks around that
place are predicted first, and the route is worked out again as soon as they are there. Without this it counted on a way out
where there was none, and one of 32 simulated flights got stuck in a dead end.

The worker does the generating, at low priority, while a helper thread gets the raw terrain of the next chunks ready (43 chunks a
second without it, 51 with it, the same blocks). In flight that is not enough to fill the whole corridor: 10 to 40 chunks ahead
are known, plus the places the long route goes through.

## The roof

Above the bedrock roof (y 128 and up) every cell of an unloaded chunk is AIR, whatever the seed, structure zone or biome, as in
vanilla. Flying on the roof therefore plans past the render distance even with a wrong seed. Player builds up there are seen
once their chunk loads.

y 127 (the roof's top layer) and y 0 (the floor's bottom layer) are SOLID in every unloaded chunk: bedrock in every column
(checked on 9234 saved chunks). Together with the rule above, the roof is fully known past the render distance. A flight
that starts above the roof keeps its height (`nether.roof.stay`) instead of aiming for the cave cruise height.

## Empty chunks from the server (6b6t)

6b6t sends empty placeholder chunks before the real ones. A Nether chunk can't be empty (bedrock at y 0 and 127), so a loaded
but empty chunk is treated as not loaded: it is predicted, never compared with a prediction (it made every comparison "100 %
different" and switched prediction off), and neither the pathfinder nor the steering takes it for air
(`nether.empty.unloaded`). `.vgoto predict` counts them. "Empty" means nothing at y 16-31 (lava sea or rock in every real
Nether chunk): 6b6t also sends chunks holding only their bedrock. A chunk with no block at all between y 5 and 122 is never
judged either.

## Warm-up

At the start of a Nether flight from the ground, `prediction-warmup` (default 5 s) keeps the player on the ground while the
corridor is generated; the first path is searched after it, so it already runs through the predicted terrain.

## Is it used?

`.vgoto predict` ends with a `flight:` line: how many path searches used predicted cells (roof included), and for the last one
the number of predicted cells, the search radius and the path length. With `debug-log` on, every `[VG] search` line in
`latest.log` has `predicted=` and `radius=`.

## Memory

Only the cache is bounded by a setting (default and maximum 128 MB); the generator's buffers, the native context and the
pathfinder's nodes (`max-nodes`) come on top.

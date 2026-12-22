## Features

- **Terrain prediction:** generates the Nether ahead from the world seed and creates a path through it
- **Multithreaded:** predicts and plans in the background, outside the game thread
- **Nether roof:** flies straight to the goal above the bedrock
- **Elytra care:** swaps or mends worn elytras, lands before the last one breaks
- **Safety logout:** disconnects on low health, a lost elytra, or after an emergency landing
- **Xaero's maps:** fly to a waypoint, or right-click the World Map

## Installation

1. Install Fabric for Minecraft 1.21.11, with Java 21 or newer.
2. Put Meteor Client, VolytraFly and [Volytone](https://github.com/Lucky1821/volytone/releases) in your `mods` folder.
3. Open the **Volytone** tab in Meteor to change the settings.

Xaero's Minimap and World Map are optional.

## Commands

- `.vgoto <x> <z>`
- `.vgoto <x> <y> <z>`
- `.vgoto ow <x> <z>`
- `.vgoto wp <name>`
- `.vgoto speed <b/s>`
- `.vgoto stop`
- `.vgoto pause`
- `.vgoto resume`

### Terrain prediction

From the world seed, Volytone generates the Nether chunks ahead with Minecraft's own code: noise, surface, caves, structures, features and lava falls.
Real chunks always replace predicted ones. Each prediction is compared with the real chunk when it loads, and prediction turns itself off if too many are wrong.
By default, the flight never enters a chunk that hasn't loaded.                                          

### Pathfinding

1. **Far map:** a rough map of the next 3000 blocks, made from the terrain noises alone, to choose a side around big walls.
2. **Long route:** the cheapest way through all known and predicted chunks. It remembers dead ends.

Every tick, the steering then simulates the next few seconds and keeps the best move that still lets it stop in time.

### Threads

Volytone runs 5 background tasks at low priority, so the game doesn't freeze :

- **Terrain worker:** finishes the predicted chunks
- **Terrain helper:** prepares the next ones
- **Far map:** draws the rough map
- **Route planner:** works out the long route
- **Path search:** finds the exact path

## Building

With JDK 25, run `./gradlew build`. The jar is in `build/libs/`.

## Credits

- **[Volytra Goto](https://github.com/NOSLEEPSMOKE/volytra-goto)** based on Volytra Goto by NOSLEEPSMOKE
- **[VolytraFly](https://github.com/Volizray/VolytraFly-Addon)**
- **[Baritone](https://github.com/cabaletta/baritone)**
- **[Nether Pathfinder](https://github.com/babbaj/nether-pathfinder)**
- **[Meteor Client](https://meteorclient.com)**

Licensed under [GPL-3.0](LICENSE).

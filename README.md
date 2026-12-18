# Authority: Domain

A single-player Fabric mod that brings Aldebaran's **Domain** Authority from *Re:Zero* to Minecraft as a
time-loop. Speak a word to anchor a checkpoint, die inside the Domain, and the world rewinds.

> **Unofficial fan mod.** Not affiliated with or endorsed by the creators or publishers of *Re:Zero*.

> [!WARNING]
> **Back up your worlds.** This mod rewrites large parts of your world on every loop. It has been tested
> heavily, but a bug in a mod like this can damage a save. In Hardcore, a death the Domain does *not* catch
> is permanent. Keep backups, especially of Hardcore worlds.

## How it works

1. **Anchor the Matrix.** Run `/matrix set` (or press **K**). This saves a checkpoint of you and the world
   around you. The **Domain** is a cube around that spot (48 blocks in every direction by default).
2. **Die inside the Domain.** Instead of dying, time rewinds to the moment you set the Matrix.
3. **Loop as often as you need.** There is no limit on loops. The price is a mental **burden** that builds
   with every return (see [The toll](#the-toll)).

### What rewinds

- **You:** position, health, hunger, XP, inventory, armor, ender chest, effects, fall distance, game mode,
  the mount you were riding, spawn point, item cooldowns.
- **Blocks:** every block that changed, in every dimension, including explosion craters.
- **Containers:** chest, barrel and furnace contents inside the Domain.
- **Creatures:** every mob inside the Domain returns to where it was. Creatures you killed elsewhere come
  back; mobs that spawned after the checkpoint are removed.
- **The world:** time of day, weather, raids, the Ender Dragon fight, and advancements.

### What ends the protection

The Matrix only stops protecting you when you choose an action that ends it, and the game always tells you:

- `/matrix clear`
- **Leaving the Domain.** Walking out of the cube collapses the Matrix. Particles and a warning appear as
  you get close to the edge.
- **Changing dimension** (by default). Set `dimtravel` to `true` to keep the Matrix across portals.

A death **outside** the Domain is a normal death.

## Requirements

| | Version |
|---|---|
| Minecraft | 26.1.2 |
| Fabric Loader | 0.19.2 or newer |
| Fabric API | any recent build for 26.1.2 |
| Java | 25 |

## Installation

1. Install [Fabric Loader](https://fabricmc.net/use/) for Minecraft 26.1.2.
2. Put [Fabric API](https://modrinth.com/mod/fabric-api) and `authority-domain-<version>.jar` in your
   `.minecraft/mods` folder.
3. Launch the game and open a **single-player** world.

## Commands

| Command | What it does |
|---|---|
| `/matrix set` | Anchor a new Matrix where you stand. |
| `/matrix redefine` | Move the checkpoint to your current spot inside the same Domain, with no unprotected moment. Keeps your loop count and burden. |
| `/matrix clear` | Release the Matrix. |
| `/matrix status` | Show your Matrix and loop count. |
| `/matrix show` | Outline the Domain's edges for a few seconds. |
| `/matrix history` | List your recent loops and what killed you. |
| `/matrix diagnose` | Check whether you are protected right now, and what each rewind layer covers. |
| `/matrix radius <8-256>` | Set the Domain size for the next Matrix. |
| `/matrix preset <easy\|lore\|hardcore>` | Apply a difficulty preset. |
| `/matrix config [<key> <value>]` | Show all settings, or change one. |

The commands work in single-player without cheats enabled. They are turned off when a world is opened to LAN.

### Keybinds

| Action | Default |
|---|---|
| Set Matrix | **K** |
| Redefine Matrix | unbound |
| Clear Matrix | unbound |
| Show Domain | unbound |

Change them in **Options → Controls → Key Binds**.

## The toll

Every loop adds 1 point of **burden**. Burden fades slowly over real time. As it builds up, each return
costs more:

- **Disorientation** (Nausea) once burden reaches 10,000.
- **Dread** (Darkness) from 15,000, getting stronger as burden keeps climbing.
- **The Aggressor side** at 20,000. Your resolve breaks, and the toll turns onto the mind of the creature
  that keeps killing you. Repeated returns fracture its mind until it becomes an empty husk.

These numbers are scaled to the story, where the Domain endures an enormous number of returns. For a faster
or slower toll, use a preset or change the values with `/matrix config`.

### Presets

| Preset | Feel |
|---|---|
| `easy` | No toll. Learn the loop in peace. |
| `lore` | The intended experience (the default settings). |
| `hardcore` | The toll comes sooner, burden barely fades, and each loop burns 2 XP levels. |

## Configuration

Settings are saved to `config/authority_domain.json` and can be changed in-game with
`/matrix config <key> <value>`. Run `/matrix config` with no arguments to see every key and its current
value. Every feature can be turned off on its own, for example:

| Key | Default | Effect |
|---|---|---|
| `toll` | `true` | Apply the burden toll. |
| `accessibletoll` | `false` | Replace the screen-darkening and screen-warping effects with Slowness and Weakness (for photosensitive or low-vision players). |
| `aggressor` | `true` | Enable the Aggressor side. |
| `dimtravel` | `false` | Keep the Matrix when you change dimension. |
| `boundary` | `true` | Show particles near the Domain's edge. |
| `loopcue` | `true` | Play a sound and effect on each loop. |
| `flavortext` | `true` | Use story-flavored messages instead of plain ones. |
| `rewindblocks`, `rewindentities`, `rewindcontainers`, `rewindtime`, `rewindweather` | `true` | Turn individual rewind layers on or off. |

### Custom rewind sound

The loop plays the sound event `authority_domain:rewind`. A resource pack can replace it with any `.ogg`
file without rebuilding the mod.

## Limitations

- **Single-player only.** One player's loop would rewind the world for everyone, so the mod does not
  support servers or LAN play.
- **Other mods' data is not rewound.** Data that other mods store outside blocks, entities and items (for
  example custom player stats or scoreboards) keeps its new value after a loop.

## Building from source

Requires JDK 25.

```sh
./gradlew build
```

The mod jar is written to `build/libs/authority-domain-<version>.jar`. Use `./gradlew runClient` to start a
development client.

## License

[MIT](LICENSE)

# Hardcore survival mod reference — Authority + Performance profile

**🔒 LOCKED 2026-06-13 — current active set: 20 jars (lean purist build).** Exact versions + SHA-512 of every active jar are frozen in [modpack.lock.json](modpack.lock.json). The player pared the big pack down to:
- **Core:** Authority: Domain (time-loop) + Fabric API + Sodium, Sodium Extra, Lithium, FerriteCore, EntityCulling, ImmediatelyFast, EMF, ETF (performance) + Iris (shaders, running the light **Miniature** pack) + Mod Menu (+ placeholder-api).
- **QoL — info/UI only (no gameplay change, no new items):** AppleSkin, LambDynamicLights, Mouse Tweaks, Shulker Box Tooltip.
- **Sound:** Sound Physics Remastered, Presence Footsteps, Chat Heads.

**Player's rule going forward: NO gameplay-automation mods (veinminer/autotool/auto-harvest), NO new-item mods, and add ONLY what's explicitly named.** The other ~100 jars from the full pack sit in `.minecraft/mods-disabled/` — restore any by moving the jar back to `mods/`. Loader note: 0.19.2 is active; the 0.19.3 update is installed but only applies after a full launcher restart, so new mods must accept 0.19.2.

---
*Everything below documents the original full 99-jar pack (now archived) for reference and cherry-picking.*

Research: **2026-06-12/13** · Target: **MC 26.1.2 / Fabric Loader 0.19.2 / Java 25** · Verified via Modrinth API + bytecode scans + full-source audits. Pack: **99 jars** (3 install waves, then trimmed by play-testing). Stashed-not-deleted mods live in `.minecraft/mods-disabled/`.

**Rewind-compat verdicts:** **SAFE** = no interaction (client-side, worldgen-only, or all state in entity/item/block-entity NBT — captured by the snapshots). **CAVEAT** = some state outside the rewind. **RISKY** = plausible loop conflict. The rewind restores blocks (`setBlock` journal) → container NBT → entities (full NBT incl. persistent entity attachments, original UUIDs) → time/weather → player (pos, vitals, XP, vanilla inventory/armor/ender chest, effects). It does **not** capture: modded player attachments, scoreboards, other mods' `SavedData`, command storage.

## Pack policy — FULL REWIND ONLY (user decision, 2026-06-12)

**Only mods whose entire state rewinds on a loop get installed.** Any surviving server-side state disqualifies, however minor. Exemptions: client-side knowledge (maps/waypoints = the player's loop memory); vanilla-managed state (advancement progress, idempotent gamerules/teams). Blocked mods become installable if Authority: Domain ever learns to capture modded player attachments / scoreboards / mod SavedData.

## How everything was verified

1. **Modrinth API** — real Fabric 26.1.x build + SHA-512 on every download.
2. **Dependency graph** — every jar's `fabric.mod.json` incl. nested jar-in-jar: no missing deps, no range conflicts. Catches Modrinth metadata omissions (3 so far: Serene Seasons→GlitchCore, BOP→TerraBlender, Sounds→mru) and load-blocking pins (Nyf's Spiders declares exact `minecraft 26.1` → would refuse to launch on 26.1.2 — pulled).
3. **Bytecode policy scan** — every class of every candidate (incl. nested) string-scanned for: `SavedData`/`DimensionDataStorage`, scoreboard API, `CommandStorage`, Fabric `AttachmentType`, Cardinal Components (`org/ladysnake` — the string `cardinal` false-positives on compass-direction code), persistent-NBT shims, death/respawn hooks, time writes; every `.mcfunction` scanned for scoreboard/storage/bossbar.
4. **Source audits** — research agents read actual release sources for all non-trivial candidates; all bytecode verdicts confirmed.

Known benign scan hits: Sentry crash-reporter SDK (in tr7zw's bundled lib) matches `Attachment*` — it's HTTP envelope code; `PlayerTeam` references = vanilla team-membership reads any mob makes; Resourceful Lib ships a *dormant* `CodecSavedData` utility — verified unused by all installed consumers.

---

## Installed

### Threat & combat (4)
[Mutant Monsters](https://modrinth.com/mod/mutant-monsters) 26.1.1 · [Ender Zoology](https://modrinth.com/mod/ender-zoology) 26.1.0 · [Naturally Charged Creepers](https://modrinth.com/mod/naturally-charged-creepers) 3.6 · [ReArm](https://modrinth.com/mod/rearm) 2.5.0 (source-read: only seconds-lived in-memory combat flags)

### Creatures & vanilla+ content (7) — wave 3, all bytecode-verified NBT-only
[Friends & Foes](https://modrinth.com/mod/friends-and-foes) 4.0.26 (mob-vote mobs; Wildfire's scoreboard hit = vanilla team read) · [Variants & Ventures](https://modrinth.com/mod/variants-and-ventures) 1.0.26 · [Ecologics](https://modrinth.com/mod/ecologics) 2.5.1 · [Lovely Snails](https://modrinth.com/mod/lovely_snails) 1.3.0 (snail inventory = entity NBT) · [Villager Names](https://modrinth.com/mod/villager-names-serilum) 8.5 · [Animal Feeding Trough](https://modrinth.com/mod/animal_feeding_trough) 1.2.1 (BE NBT) · [Double Doors](https://modrinth.com/mod/double-doors) 7.2 (setBlock = journaled)

### Loop content & progression (5)
[Dungeons and Taverns](https://modrinth.com/mod/dungeons-and-taverns) 5.2.0 · [D&T Ancient City Overhaul](https://modrinth.com/mod/dungeons-and-taverns-ancient-city-overhaul) 3.3 · [D&T Stronghold Overhaul](https://modrinth.com/mod/dungeons-and-taverns-stronghold-overhaul) 2.4.0 (417-room strongholds) · [Deadly Deadly Dungeon](https://modrinth.com/mod/deadly-deadly-dungeon) 1.0.6 (vanilla vault/trial-spawner BE NBT) · [End Remastered](https://modrinth.com/mod/endrem) 6.2.0 (eyes = items; frames = journaled blocks + BE NBT)

### Structure packs (15) — wave 3, all vanilla-mechanics, zero scoreboard/storage functions
[Structory](https://modrinth.com/mod/structory) 1.3.16 · [Structory: Towers](https://modrinth.com/mod/structory-towers) 1.0.16 · [Trek](https://modrinth.com/mod/trek) B0.6.1.1 (beta-tagged) · [Explorify](https://modrinth.com/mod/explorify) 1.6.5 · [AdoraBuild](https://modrinth.com/mod/adorabuild-structures) 2.11 · [Towns & Towers](https://modrinth.com/mod/towns-and-towers) 1.13.11 · [Repurposed Structures](https://modrinth.com/mod/repurposed-structures-fabric) 7.7.4 · [Moog's End Structures](https://modrinth.com/mod/mes-moogs-end-structures) 2.0.3 · [Moog's Nether Structures](https://modrinth.com/mod/mns-moogs-nether-structures) 2.1.0 (stable picked over 3.0-alpha) · [Moog's Voyager Structures](https://modrinth.com/mod/moogs-voyager-structures) 5.0.11 · [Moog's Soaring Structures](https://modrinth.com/mod/mss-moogs-soaring-structures) 2.1.2 · [Hopo Better Underwater Ruins](https://modrinth.com/mod/hopo-better-underwater-ruins) 1.2.7 · [Hopo Better Mineshaft](https://modrinth.com/mod/hopo-better-mineshaft) 1.3.6 · [Hopo Better Ruined Portals](https://modrinth.com/mod/hopo-better-ruined-portals) 1.5.0 · [Sparse Structures](https://modrinth.com/mod/sparsestructures) 3.1.2 (the density knob — tune if the world feels cluttered)

### Worldgen (6)
[Terralith](https://modrinth.com/mod/terralith) 2.6.2 · [Tectonic](https://modrinth.com/mod/tectonic) 3.0.22 · [Amplified Nether](https://modrinth.com/mod/amplified-nether) 1.2.14 · [Nullscape](https://modrinth.com/mod/nullscape) 1.2.19 · [Biomes O' Plenty](https://modrinth.com/mod/biomes-o-plenty) 26.1.2.0.20 (custom blocks — see note 2)

### Survival & food (5)
[Survivalist Essentials](https://modrinth.com/mod/survivalist-essentials) 6.3.2.6 · [Farmer's Delight Refabricated](https://modrinth.com/mod/farmers-delight-refabricated) 26.1-3.6.5 · [More Delight](https://modrinth.com/mod/more-delight) · [Ube's Delight](https://modrinth.com/mod/ubes-delight) 0.4.13 · [Rustic Delight](https://modrinth.com/mod/rustic-delight) 1.6.0 (all three: items/crops/blocks only)

### QoL (17)
[AppleSkin](https://modrinth.com/mod/appleskin) 3.0.9 · [Jade](https://modrinth.com/mod/jade) 26.1.0 · [Mod Menu](https://modrinth.com/mod/modmenu) 18.0.0-beta.1 · [Iris](https://modrinth.com/mod/iris) 1.10.9 (Complementary Reimagined pre-enabled) · [Mouse Tweaks](https://modrinth.com/mod/mouse-tweaks) 2.31 · [Shulker Box Tooltip](https://modrinth.com/mod/shulkerboxtooltip) 5.2.18 · [Nature's Compass](https://modrinth.com/mod/natures-compass) 2.5.0 · [Xaero's Minimap](https://modrinth.com/mod/xaeros-minimap) 26.1.0 + [World Map](https://modrinth.com/mod/xaeros-world-map) 1.41.0 (client files = loop memory; disable entity radar) · [Controlling](https://modrinth.com/mod/controlling) 26.1.2.4 (keybind search) · [BetterF3](https://modrinth.com/mod/betterf3) 18.0.2 · [Boat Item View](https://modrinth.com/mod/boat-item-view) 0.0.9 · [Held Item Info](https://modrinth.com/mod/held-item-info) 1.9.1 · [Tooltip Scroll](https://modrinth.com/mod/tooltip-scroll) 1.5.1 · [Dark Loading Screen](https://modrinth.com/mod/dark-loading-screen) 1.6.18 · [Dynamic FPS](https://modrinth.com/mod/dynamic-fps) 3.11.7 · [Reese's Sodium Options](https://modrinth.com/mod/reeses-sodium-options) 2.0.5

### Atmosphere & visuals (12) — all client-side
[Sound Physics Remastered](https://modrinth.com/mod/sound-physics-remastered) 1.5.1 · [Presence Footsteps](https://modrinth.com/mod/presence-footsteps) 1.13.0 · [AmbientSounds](https://modrinth.com/mod/ambientsounds) 6.3.6 · [Sounds](https://modrinth.com/mod/sound) 2.5.0 · [LambDynamicLights](https://modrinth.com/mod/lambdynamiclights) 4.10.2 · [Visuality](https://modrinth.com/mod/visuality) 0.7.13 · [Falling Leaves](https://modrinth.com/mod/fallingleaves) 2.0.7 · [Particle Rain](https://modrinth.com/mod/particle-rain) 4.0-beta.10 · [Subtle Effects](https://modrinth.com/mod/subtle-effects) 1.14.3 · [Camera Overhaul](https://modrinth.com/mod/cameraoverhaul) 2.1.1 · [Continuity](https://modrinth.com/mod/continuity) 3.0.1-beta.2 (connected textures — enables the CTM resource packs skipped earlier) · [Cave Dust](https://modrinth.com/mod/cave-dust) 3.1.0

### Libraries (19)
forge-config-api-port, puzzles-lib, lithostitched, placeholder-api, creativecore, cloth-config, fzzy-config, fabric-language-kotlin, glitchcore (BOP), terrablender (BOP — undeclared on Modrinth), collective (Serilum mods), searchables (Controlling), mru (Sounds — undeclared), cristel-lib (Towns & Towers), midnightlib (Repurposed Structures), moogs-structure-lib (Moog's ×4), resourceful-lib (F&F, V&V — `CodecSavedData` verified dormant), delight-lib (More Delight), yacl (Sounds/V&V).

> **Glitchfiend gotcha:** their versioning is `<MC-version>.<lib-version>` — for 26.1.2 use the `26.1.2.x` line, not newest-by-date.

### Removed / rejected under the policy
| Mod | Stage | Evidence |
|---|---|---|
| Frostiful 3.0.0-beta.4 | wave 1, removed same day | Thermoo/Cardinal temperature bar = modded player data |
| Serene Seasons 26.1.2.0.3 | wave 1, removed same day | Season clock = own world `SavedData` |
| Wilder Wild 4.2.9 + FrozenLib 2.4.4 | rejected wave 2 | Source-confirmed: FrozenLib `WindManager`/`ScreenShakeManager` per-level SavedData ticked unconditionally + ServerPlayer cooldown mixin; WW adds `wilderwild:clouds` SavedData. Ambience-grade — would pass under a cosmetic exemption |
| MT Inventory Weight 2.0.2 | rejected wave 2 | `PlayerWeightComponent` via bundled Cardinal Components |
| Fish of Thieves 26.1.2.0 | rejected wave 3 | `BaitPreserveSavedData` — own world data |
| Nyf's Spiders 3.0.0 | rejected wave 3 (technical, not policy) | `fabric.mod.json` pins exact `minecraft 26.1` → Fabric refuses to launch on 26.1.2. Policy-clean otherwise — re-check when the author ships a 26.1.2-compatible build |
| Brutal Nightmare 6.1 (+reactify, fokusapi) | stashed 2026-06-13 (player choice) | Too random-punishing for the loop's learnable-difficulty design (Lethal Lightning sky-smites below ~3.5 hearts); was still on rewind probation; config needed cheats. In `mods-disabled/` if ever wanted back |
| First-Person Model 2.7.1 | stashed 2026-06-13 (player choice) | Visual taste — the "3D body when looking down" view. In `mods-disabled/` |
| Not Enough Animations, 3D Skin Layers, Zoomify, Cubes Without Borders, Continents | stashed 2026-06-13 (play-style trim) | Third-person/multiplayer eye candy with near-zero solo value (NEA, 3DSL); free zoom is anti-hardcore (Zoomify); redundant with exclusive fullscreen (CWB); Continents would mean huge oceans on top of Terralith+Tectonic = travel tedium. All in `mods-disabled/` |

Removed libraries: thermoo, cardinal-components-api (wave 1; yacl later returned as Zoomify/Sounds dep). Leftover configs in `config/` are harmless.

---

## Backlog — BLOCKED by the full-rewind policy

| Mod | Version | What survives the loop | Unblocked by |
|---|---|---|---|
| Scorchful | 0.18.1 | Thermoo heat bar | Player-attachment capture |
| Homeostatic | 2.12.0 | Temp + thirst bars; thirst = death-loop softlock | Player-attachment capture |
| Wilder Wild | 4.2.9 | FrozenLib wind/shake SavedData + own clouds (cosmetic-grade) | Mod-SavedData capture or ambience exemption |
| MT Inventory Weight | 2.0.2 | CCA player weight component | Player-attachment capture |
| Fish of Thieves | 26.1.2.0 | `BaitPreserveSavedData` world data | Mod-SavedData capture |
| True Ending | 1.1.4d | DragonFight level data; dragon leaves the cube | End-fight capture |
| Hostile Mobs Improve Over Time | V2.1 | Difficulty scoreboard | Scoreboard capture |
| Warband | 1.3.2 | Faction world data | Mod-SavedData capture |
| Illager Invasion | 26.1.0 | Raid wave bookkeeping | Raid-state capture |
| Incendium | 5.4.12 | Datapack boss scoreboards/storage | Scoreboard + storage capture |
| Spoiled | 12.1.0 | Spoil timers vs monotonic game time | Game-time rebase |
| Stellarity | 5.4.3 | Scoreboard boss phases + roaming dragon | Scoreboard + End-fight capture |
| Waystones | 26.1.2.5 | Per-player activation list (mechanical teleport access) | Mod-SavedData capture |

## Watchlist — no Fabric 26.1.x build (checked 2026-06-12/13; re-verify before any future install)

**Combat:** Epic Fight, Better Combat, Bosses of Mass Destruction, Majrusz's Progressive Difficulty, Improved Mobs, Enderman Overhaul, L_Ender's Cataclysm · **Structures/mobs:** When Dungeons Arise (+Seven Seas), The Graveyard, AdventureZ, YUNG's suite, Born in Chaos, Deeper and Darker, Creeper Overhaul, CTOV, Better Village, Dungeons Plus, Naturalist, Alex's Mobs, Better Animals Plus · **Survival:** Dehydration, Tough As Nails, Fabric Seasons, Enhanced Celestials, the Let's Do series, Expanded Delight, Crate Delight (26.1/26.1.1 only — re-check) · **Worldgen:** BetterEnd, BetterNether, Regions Unexplored, Biome Makeover, William Wythers, Terratonic · **QoL/visual:** EMI, REI, True Darkness, Effective, Charmonium, Dynamic Sound Filters, Auditory, Wakes, Eating Animation, Polytone, ExtraSounds

```powershell
# port re-check
$v = Invoke-RestMethod "https://api.modrinth.com/v2/project/<slug>/version" -Headers @{'User-Agent'='modpack-check/1.0'}
$v | Where-Object { $_.loaders -contains 'fabric' -and ($_.game_versions | Where-Object { $_ -in @('26.1','26.1.2','26.1.3') }) } |
  Select-Object version_number, version_type, @{n='gv';e={$_.game_versions -join ','}} -First 5
```
Drop-tagging rule: 26.1/26.1.1 builds usually run on 26.1.2 — but check the jar's own `fabric.mod.json` `depends.minecraft` (Nyf's Spiders pins exactly; Glitchfiend/Xaero pin per-hotfix).

---

## Running notes

1. Worldgen affects **new chunks only** — seams at the explored frontier.
2. **BOP is a keeper (decided 2026-06-13):** treat it as permanent — its custom blocks end up in new chunks, so removing it later would leave holes. (Terralith/Tectonic/Nullscape/Amplified Nether are vanilla-block, removable anytime.)
3. With 20+ structure mods, tune density via Sparse Structures' config if the world feels crowded.
5. `strongerMobs`/`denserSpawns` (Authority: Domain) stack on top of everything — tune via `/matrix config`.
6. **Xaero's:** disable entity radar for honesty; the map keeping post-death exploration is loop memory, lore-correct. Domain deaths create no deathpoints.
7. **Keybinds:** Iris "Toggle Shaders" was unbound off K (Matrix Set). Wave 3 adds more keys (Xaero, BetterF3…) — **Controlling adds a search bar to the keybind screen**; search "K" after first launch to catch any new conflict instantly.
8. First launch with 108 jars takes notably longer. Success line: `[Authority: Domain] Client keybinds registered`. If it crashes, `latest.log` names the offender.
9. **Join-message spam (fixed 2026-06-13):** Terralith's intro toast → off via `config/terralith.json` `intro_message: false` (official overlay). Nullscape has no such switch → its jar is **locally patched** (`data/nullscape/function/toast.mcfunction` emptied) — **re-apply after any Nullscape update** (hash will no longer match Modrinth). Brutal Nightmare's welcome block left with the mod (stashed).
10. **Bilingual resource pack (added 2026-07-05, German-learning aid):** `resourcepacks/Bilingual German-English.zip` — a generated lang pack that overrides both `de_de.json` and `en_us.json` so every string renders `Deutsch (English)` (8201 keys, ~7600 dual-labeled). Purely client display, zero gameplay/rewind interaction. Load it at the **top** of the resource-pack list, keep game language on Deutsch. Regenerate with `python tools/merge_lang.py [<mc-version>]` (pulls `en_us.json` from the version jar + `de_de.json` from the hashed asset store, auto-resolving the asset index per version, and writes the `.zip` directly); bump `PACK_FORMAT` in the script if the format leaves 84.

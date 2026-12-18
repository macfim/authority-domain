# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

**Authority: Domain** — a single-player Fabric mod that implements Aldebaran's "Domain" Authority from
Re:Zero as a Minecraft time-loop. Speak a word (`/matrix set`) to anchor a **Matrix** checkpoint; die
inside the **Domain** (a cube of `radius` blocks around the anchor) and the world rewinds to that
moment — player state, blocks, containers, entities, time, and weather. Each forced redo exacts a
growing mental toll.

- **Target:** Minecraft **26.1.2**, Java **25**, Fabric Loader **0.19.2**, Fabric API, Loom 1.16.
- Mappings are **Mojang official (Mojmap)** — Loom 1.16 uses these by default (no `mappings` line;
  deps are plain `implementation`, not `modImplementation`).

## Build & run

The build **requires JDK 25 as `JAVA_HOME`**. A bare `gradlew` invocation picks up an older JVM and
fails Loom resolution with *"Dependency requires at least JVM runtime version 21"*. Always set it first:

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-25.0.3.9-hotspot"
.\gradlew.bat build        # remapped artifact → build/libs/authority-domain-0.1.0.jar
.\gradlew.bat runClient    # dev client; holds a project lock — close the game before rebuilding
```

- The remapped jar to ship is `build/libs/authority-domain-0.1.0.jar` — **not** the `-dev.jar`.
- The dev save lives under `run/saves/`. The dev client is pinned to username `Dev` via
  `loom.runs.client.programArgs` (see below for why).
- There are **no unit tests**. Verification is in-game: launch `runClient` and watch `run/logs/latest.log`
  for `[Authority: Domain] Client keybinds registered` (success) or a mixin/crash trace. `required: true`
  in the mixins JSON means a failed mixin target **crashes on load**, so reaching the main menu cleanly
  proves the `Level.setBlock` mixin still applies against the current MC version.

### Verifying a 26.1 API signature without genSources

26.1 renamed several normally-stable symbols, so do **not** trust pre-26.1 tutorials or memory. Confirm a
signature directly against the deobf jar before writing code (this is how build-fail cycles are avoided):

```powershell
& "C:\Program Files\Eclipse Adoptium\jdk-25.0.3.9-hotspot\bin\javap.exe" `
  -cp "C:\Users\bough\.gradle\caches\fabric-loom\minecraftMaven\net\minecraft\minecraft-merged-deobf\26.1.2\minecraft-merged-deobf-26.1.2.jar" `
  net.minecraft.<Class>
```

`javap` lists only a class's **own** declared methods — check superclasses too. See the
`mc-26-1-modding-notes` memory for the full catalogue of confirmed 26.1 renames and round-trip recipes
(ClockManager replacing `getDayTime`/`setDayTime`, `Identifier` replacing `ResourceLocation`, the
`TagValueInput`/`TagValueOutput` NBT API in `net.minecraft.world.level.storage`, etc.).

## Architecture

Everything is wired in [AuthorityDomain.java](src/main/java/com/authority/domain/AuthorityDomain.java)
(`onInitialize`) around a single static `SnapshotManager SNAPSHOTS` shared by the command, the death
hook, and the tick loop.

### The loop lifecycle (the central flow)

1. **`/matrix set`** → `SnapshotManager.capture()` takes layered snapshots and **arms the journals**.
2. **Death inside the Domain** → the `ServerLivingEntityEvents.ALLOW_DEATH` hook **vetoes** the death
   (tops health, returns `false`) and only *schedules* the loop (`markPendingLoop`). The actual restore
   is **deferred to end-of-tick** (`ServerTickEvents.END_SERVER_TICK` → `consumePendingLoop` → `restore`).
   This deferral is load-bearing: a creeper digs its crater *after* dealing lethal damage, so restoring
   immediately would miss block changes still pending in the same tick.
3. **`restore()`** replays the snapshots in a **strict, non-negotiable order**:
   `blocks → containers → raids → entities (cube + revive journal) → time/weather → player`. Containers
   must come after blocks (the host block must exist first); the raid must be re-seated before the
   entities (each rebuilt `Raider` rejoins its raid by saved `RaidId` during NBT load); the order is
   documented in the 26.1 notes as a hard requirement of the NBT round-trip.
4. Every tick a Matrix is armed, `tickBoundary()` enforces the **leash** (stray outside the cube →
   `clear()` collapses the Matrix), renders boundary/aura particles, and drives `/matrix show`.

A death **outside** the Domain (or in another dimension when `allowDimensionTravel` is off) is *not*
looped: `onRealDeath()` collapses the Matrix. Loops are **unlimited** by design (lore-faithful — the toll
is mental, not a cap).

### Hard invariant — NEVER auto-collapse the Matrix on a heuristic (world-loss risk)

**Do not add any feature that automatically drops a player's protection based on a guess about their
intent.** This is single-player Hardcore: the moment a Matrix collapses, the *next* death is permanent —
the whole world is gone. A "rapid-loop guard" once did exactly this (collapse after N fast deaths, on the
theory "no real player does this deliberately"). It was wrong: a player deliberately death-looping (e.g.
off a respawn anchor) is **indistinguishable** from the trap it was meant to detect, and it silently
stripped protection right before a real death — nearly costing a world. It was **removed entirely**
(2026-07-05, this file's history) and must not come back in any form.

Rules for anything that touches whether a death is caught:
- **Never** collapse the Matrix from timing/streak/count heuristics or any "the player probably means X"
  inference. A guess that's wrong here = a deleted world, which is unrecoverable and unforgivable.
- The **only** acceptable reasons a Matrix stops protecting are ones the player took a *deliberate,
  legible* action to cause: `/matrix clear`, walking out of the cube (the leash), or crossing dimensions
  with `allowDimensionTravel` off. Each announces itself. There is no silent "armed but useless" state.
- An *unlivable anchor churning forever* is the **safe** failure — the player stays alive and can always
  escape with relog → `/matrix clear`. Prefer infinite-but-survivable over clever-but-fatal, always.
- If you think a new guard is genuinely needed, **stop and ask the user first** — do not add
  protection-removing behavior on your own judgement.

### The two-tier capture model

Per-Matrix state is split across layers, each its own class with a matching `capture` / `restore` /
`toTag` / `fromTag` (the `SnapshotManager` holds one `Map<UUID, …>` per layer):

| Layer | Class | What it captures | Scope |
|-------|-------|------------------|-------|
| Player | [PlayerSnapshot](src/main/java/com/authority/domain/snapshot/PlayerSnapshot.java) | pos, vitals, XP, inventory+armor+ender chest, effects, fall distance | the player |
| Entities | [EntitySnapshot](src/main/java/com/authority/domain/snapshot/EntitySnapshot.java) | every non-player entity (incl. vehicle/rider stacks) | Domain **cube** |
| Containers | [ContainerSnapshot](src/main/java/com/authority/domain/snapshot/ContainerSnapshot.java) | full block-entity NBT (chest/furnace contents) | Domain **cube** |
| World | [WorldStateSnapshot](src/main/java/com/authority/domain/world/WorldStateSnapshot.java) | day-time (ClockManager) + weather | anchor dimension |

Two **journals** (in [journal/](src/main/java/com/authority/domain/journal/)) are armed alongside the
snapshots and cover what a point-in-time cube snapshot can't:

- **`BlockJournal`** — a change-log, not a snapshot. The `Level.setBlock` mixin records each position's
  *original* state the first time it changes (first-change-wins), **keyed per dimension**, so a loop
  reverts exactly the blocks that changed across *every* dimension. World generation routes through
  `WorldGenRegion`/`ProtoChunk` (never `Level.setBlock`), so it's structurally excluded.
- **`EntityReviveJournal`** — records any non-player creature that *dies anywhere* while armed, so kills
  the cube snapshot misses (a mob lured far away, or in another dimension) are revived. In-memory only.

`ContainerSnapshot` exists because the `BlockJournal` only sees a position when the *block* changes —
looting a chest or smelting changes block-entity NBT *without* a `setBlock`, so the journal never catches
it. On restore, `ContainerSnapshot` uses a **per-position type-id guard** so it never pours a chest's NBT
into a different block-entity the journal restored at that spot.

### The mixin

[LevelSetBlockMixin](src/main/java/com/authority/domain/mixin/LevelSetBlockMixin.java) is the *only*
mixin — a `@Inject` at `HEAD` of the 4-arg `Level.setBlock(BlockPos, BlockState, int, int)` (the 3-arg
form delegates to it, and `ServerLevel` doesn't override it, so this one hook catches every server-side
gameplay write). It reads the pre-change state and hands it to `BlockJournal.recordOriginal`. Guard order
is cheapest-first: `BlockJournal.isActive() || isRestoring()` (static volatiles) → `instanceof ServerLevel`
→ `!isClientSide()`.

### Persistence & the UUID-churn trap

[MatrixStore](src/main/java/com/authority/domain/persist/MatrixStore.java) is a `SavedData` in the
overworld's data storage (`data/authority_domain/matrix.dat`). It holds one `MatrixData` record per
player — the four snapshot tags, the block journal tag, loop count, container tag, and burden.

- **Lifecycle:** loaded on `SERVER_STARTED` (`bindStore`), flushed on `SERVER_STOPPING` (`flush`), plus a
  periodic flush (~30 s) in `tickPersistence` for crash safety.
- **New fields MUST use `optionalFieldOf`** in the codec so older saves still load (`containers` and
  `burden` were added this way; the loop counter too).
- **The dev-UUID trap:** the Fabric dev client logs in as a random `Player###` each cold launch → a
  different offline UUID every run, which would orphan the UUID-keyed Matrix. Two defenses: (1) the dev
  username is pinned to `Dev` in `build.gradle`; (2) `onPlayerJoin` (single-player only) **adopts an
  orphaned saved Matrix** by re-keying it to the current UUID. Don't remove either without understanding
  this — "persists on Save&Quit but vanishes on full restart" is the fingerprint of this bug.

### Config gating — a hard convention

**Every behaviour the mod gained is gated by a field in
[DomainConfig](src/main/java/com/authority/domain/config/DomainConfig.java)** (persisted to
`config/authority_domain.json`) so any single feature can be switched off without recompiling. When you
add a feature, add a config field, check it at the relevant call site, **and** add a `/matrix config`
key for it in [MatrixCommand](src/main/java/com/authority/domain/command/MatrixCommand.java)
(`applyConfig` switch + `printConfig` line). Config is editable live in-game.

### Commands & keybinds

`/matrix set | redefine | clear | status | show | history | diagnose | radius <8-256> |
preset <easy|lore|hardcore> | config [<key> <value>]` — registered in `MatrixCommand`. The Matrix is set
by a *spoken command*, not an item (matching Aldebaran's activation). `set` and `redefine` mirror the two
halves of the canon activation — open the Domain, then move the checkpoint inside it: `redefine` re-anchors
in place (same cube, same radius, keeping the loop tally / history / burden) with **no unprotected window**,
and refuses from outside the cube, where anchoring is a fresh `set`. Both route through the private
`SnapshotManager.arm(player, radius, existingMatrixOrNull)`, which captures every layer into locals and
swaps them in only once they have all returned, so a throwing layer can never leave a half-moved checkpoint.
The client ([AuthorityDomainClient](src/main/java/com/authority/domain/client/AuthorityDomainClient.java))
binds keys that just run the matching `/matrix` command via `connection.sendCommand(...)`: **Set = K**,
Clear and Show unbound by default. Lang keys for keybinds live in `assets/authority_domain/lang/en_us.json`.

## Scope — what this mod is NOT

The mod covers **only** the Domain time-loop: anchor a Matrix, die inside the Domain, the world rewinds
(plus the canon mental toll and Aggressor side that ride on the loop). Removed 2026-12-18 as out of scope —
do **not** re-add without the user asking: world-difficulty tweaks (denser spawns, stronger/empowered mobs),
the *Enemy Read* combat-buff system (and its `aggressorAmnesia` hook), the German lang-pack tool, and the
personal modpack docs (now in `Documents/authority-modpack-notes/`).

## The mental burden (toll model)

The rewind toll scales off an **accumulating `burden` double**, *not* the raw loop count. Each loop adds
`+1.0`; `decayBurden()` (in `tickPersistence`) eases it back toward zero at `burdenRecoverPerMinute` units/min.
`tollDarknessAfterLoops` is the *burden level* at which Darkness begins.

**The scale is canon-sized, not session-sized** (set 2026-07-19): disorientation at **10,000** burden, dread at
15,000, the Aggressor flip at 20,000 — Al endures hundreds of millions of returns and the recoil accrues over
all of them. That only works because `burdenRecoverPerMinute` dropped to **0.05** (3/hour): at the old 1.0/min
a 10k threshold would be *mathematically unreachable*, since a loop only adds 1.0. Burden is now effectively a
slowly-forgetting **lifetime death tally** that fades over days, not a per-session meter. If you ever raise the
thresholds again, **re-check the decay rate in the same breath** — the two are a pair, and a mismatch turns the
whole toll (and with it the Aggressor side) into dead code with no error to notice.
`tollIntensifyEvery` is scaled to match (5,000/tier).
This is lore-deliberate (the `rezero-lore-accuracy` memory): the Domain's price is a mental weight that
accumulates, **not** Subaru's Witch-miasma, and there is **no loop cap**.

Past `aggressorBurdenThreshold` the **Aggressor side** inverts the toll onto the foe (see `DomainConfig`).
`SnapshotManager.resolveBroken(player)` reports whether the inversion holds; it is derived purely from live
config + current burden (no state of its own), so it cannot desync from what `restore()` decides or drift
across a relog. Surfaced in `/matrix diagnose`.

Two more canon behaviours ride on that side. `aggressorGroup` spreads the inversion from the killer to the
other **hostiles** (`Enemy` only — never a villager, pet or cow) standing around you, bounded by
`aggressorGroupRadius`/`aggressorGroupMax`; late-Arc-9 Al takes several minds at once. And
`aggressorBurdenEasePerLoop` is now non-zero (canon: he loops *deliberately to rest*), so an inverted redo
eases the weight. At 0.5 against a normal loop's +1.0 that makes burden **teeter** at the threshold —
inverted loop dips under, next loop is paid and puts you back over. That oscillation is intended: you hover at
your breaking point.

## Deployment

The built jar is copied into the user's real install at
`C:\Users\bough\AppData\Roaming\.minecraft\mods\` under a dedicated **"Authority + Performance"** Fabric
launcher profile (shares existing worlds). Updating in-game = `gradlew build` then `.\tools\deploy.ps1`
(run with `powershell -ExecutionPolicy Bypass -File tools\deploy.ps1` if scripts are blocked). The script
**deletes every older `authority-domain-*.jar` first** — two jars with the same mod id make Fabric crash —
so the version string is free to change; it fails loudly if the game still holds the jar open. See the
`domain-mod-deployment` memory for the mod/resource-pack set and the detail that downloading *external* mod
jars into the real `.minecraft` is permission-gated (ask first).

## Releases

Public releases go out from GitHub Actions (`.github/workflows/release.yml`) when a `v<version>` tag is
pushed. Checklist: bump `mod_version` in `gradle.properties`, add a `## [<version>]` section to
`CHANGELOG.md`, commit, push, then `git tag v<version> && git push origin v<version>`. The workflow fails if
the tag and `mod_version` differ or the changelog section is missing. Versions `0.x` publish as beta /
pre-release. Modrinth upload runs only once the repo has the `MODRINTH_ID` variable and `MODRINTH_TOKEN`
secret. `build.yml` builds every push to `main` and every PR.

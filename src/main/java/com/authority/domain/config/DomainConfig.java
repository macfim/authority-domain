package com.authority.domain.config;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import com.authority.domain.AuthorityDomain;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.fabricmc.loader.api.FabricLoader;

/**
 * User-tunable settings, persisted to {@code config/authority_domain.json}.
 *
 * <p>Every new behaviour the mod gained is gated by a field here, so any single feature can be
 * switched off without recompiling — a safety valve if something misbehaves in your world. Values
 * are also editable live with {@code /matrix config <key> <value>}.
 */
public final class DomainConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static DomainConfig instance = new DomainConfig();

	// --- The Domain ---
	/** Default leash half-extent for a new Matrix (8..256). Overridable per-set with /matrix radius. */
	public int defaultRadius = 48;
	/**
	 * Default OFF: changing dimension (Overworld→Nether→End) is a change of location, so the Matrix
	 * collapses and you're told the moment you cross — no silent "armed but can't save you" state.
	 * Turn ON only if you want the (advanced) cross-dimension rewind, where a death in another dimension
	 * loops you back to the anchor instead of collapsing the Matrix.
	 *
	 * <p><b>Known limitation:</b> only the BLOCK journal is multi-dimension. Container CONTENTS and the
	 * entity snapshot are captured in the ANCHOR dimension's cube only (the other dimensions are unloaded
	 * at set-time, so there is nothing to snapshot). With this ON, a chest you loot or a mob you change in
	 * a NON-anchor dimension (e.g. the Nether) is NOT rewound by a loop — blocks you place/break there are,
	 * but contents/entities are not. Leave OFF for a fully coherent rewind.
	 */
	public boolean allowDimensionTravel = false;

	// --- What a loop rewinds ---
	public boolean rewindBlocks = true;
	/**
	 * Hard cap on distinct block positions the change-journal tracks across all dimensions (first-change-wins).
	 * Past it, further changes stop being journaled and a loop reverts only what fit — see
	 * {@link #collapseMatrixOnJournalFull}. Raise for heavy terraforming; each entry costs ~tens of bytes.
	 */
	public int blockJournalCap = 200_000;
	/**
	 * What to do when the block journal fills: OFF (default) keeps looping with degraded (partial) block
	 * rewind and warns you to re-anchor; ON fails CLOSED — the Matrix collapses the moment the cap is hit
	 * so a death is unambiguously unprotected rather than half-protected. Pick ON for hardcore-style runs.
	 */
	public boolean collapseMatrixOnJournalFull = false;
	public boolean rewindEntities = true;
	/** Rewind block-entity CONTENTS in the Domain (looted chests, used furnaces, …) refill on a loop. */
	public boolean rewindContainers = true;
	public boolean rewindTime = true;
	public boolean rewindWeather = true;
	/**
	 * On a loop, clear the scheduled block-tick / fluid-tick queues over the reverted region, so a
	 * fluid/redstone/crop tick queued by the undone timeline can't fire after the rewind and re-mutate a
	 * block we just rolled back (flowing water re-spreading, a repeater re-pulsing). Part of rewindBlocks.
	 */
	public boolean rewindBlockTicks = true;
	/**
	 * After reverting a container's / block-entity's contents on a loop, re-evaluate adjacent comparators so
	 * redstone driven by fill level matches the rewound contents instead of the looted-era signal. Part of
	 * the rewindBlocks / rewindContainers restore.
	 */
	public boolean rewindComparatorUpdates = true;

	// --- The price of the redo (an accumulating MENTAL burden) ---
	/** Apply the rewind toll: disorientation once the burden mounts, dread later still as it climbs. */
	public boolean rewindToll = true;
	/**
	 * Burden at which the FIRST toll (disorientation / Nausea) begins.
	 *
	 * <p>Scaled to canon, not to convenience: Aldebaran endures hundreds of millions of returns, and the
	 * recoil is what accumulates across all of them — so the toll is a milestone of a world's lifetime, not
	 * something you meet in an afternoon. With {@link #burdenRecoverPerMinute} at its matching default, burden
	 * behaves like a slowly-forgetting lifetime death tally rather than a per-session meter.
	 */
	public int tollNauseaAfterLoops = 10_000;
	/** Burden at which the Darkness (dread) begins; it then starts brief and lengthens as it climbs. */
	public int tollDarknessAfterLoops = 15_000;
	/**
	 * How fast the mental burden eases in real time (burden units recovered per minute of play). Deliberately
	 * tiny — at the 10k-scale thresholds a per-minute recovery anywhere near the +1.0 a loop adds would make
	 * the toll mathematically unreachable, and the accumulating weight would be a meter that never fills.
	 * 0.05/min = 3/hour: the weight fades over days of play, not minutes.
	 */
	public double burdenRecoverPerMinute = 0.05;
	/** Experience levels burned per loop (0 = off). */
	public int xpTollLevels = 0;
	/**
	 * Accessibility: replace the screen-darkening Darkness/camera-warping Nausea toll with non-visual
	 * equivalents (Slowness + Weakness) for photosensitive or low-vision play. The mental weight is still
	 * exacted — it is simply communicated through a felt frailty rather than a visual effect.
	 */
	public boolean accessibleToll = false;
	/**
	 * Let the disorientation/dread deepen in STRENGTH, not only in duration, as the burden climbs:
	 * every this-many burden units past a toll's threshold raises that effect's amplifier by one
	 * (0 = off — the toll only lengthens, the original behaviour). Faithful to a mental weight that
	 * presses harder the more you lean on the Domain; clamped by {@link #tollMaxAmplifier} so it can
	 * never become unsurvivable.
	 */
	public int tollIntensifyEvery = 5_000;
	/** Hard ceiling on the toll effect amplifier produced by {@link #tollIntensifyEvery} (0..4). */
	public int tollMaxAmplifier = 2;

	// --- The Aggressor side: when your resolve breaks, the Domain turns on your tormentor ---
	/**
	 * Master switch for the canon "Aggressor" side of the Authority (Re:Zero Arc 9): when your mental burden
	 * climbs past {@link #aggressorBurdenThreshold} — broken resolve — the loop's toll INVERTS onto the foe that
	 * keeps forcing it. That creature accrues mind-fracture each loop instead of you taking the toll, until its
	 * mind shatters and it is left a vacant, permanently-incapacitated husk. The dark mirror of Enemy Read.
	 *
	 * <p>Requires {@link #rewindToll}: the accumulating burden is this side's fuel (burden only accrues while
	 * the mental toll is on), so with the toll off resolve never breaks and the side never arms. Switching this
	 * OFF stands the side down for real: fracture freezes, and shattered husks near you are actively RELEASED
	 * (their no-AI husk state is persistent entity NBT, so mere non-enforcement could never free them) — while
	 * the shatter record is kept, so re-enabling the side re-asserts their ruin. A released husk keeps its
	 * never-despawn flag (vanilla has no un-setter); it behaves normally otherwise.
	 */
	public boolean aggressorSide = true;
	/**
	 * Burden at which the side flips to Aggressor — the "broken resolve" point. Sits past the dread threshold by
	 * default (the very top of the burden curve): you endure disorientation, then dread, and only when the weight
	 * is crushing does the Authority bug out and turn on your tormentor.
	 */
	public int aggressorBurdenThreshold = 20_000;
	/** Mind-fracture a foe accrues each loop while the Aggressor side is active. */
	public double aggressorFracturePerLoop = 1.0;
	/** Fracture at which a foe's mind shatters for good (it becomes a permanent, incapacitated husk). */
	public double aggressorFractureToShatter = 8.0;
	/** How fast a foe's fracture eases in real time (units/min) when you stop looping on it; a shattered mind never recovers. */
	public double aggressorFractureDecayPerMinute = 2.0;
	/**
	 * While the Aggressor side is active, your mind rests: the burden stops climbing and NO toll lands on you —
	 * neither the mental one nor the XP toll — as the foe pays every price of the redo instead (the canon
	 * inversion). Off = the harsher "you still pay too" mode: you take the normal toll (XP toll included) AND
	 * the foe accrues fracture. (The side only arms while {@link #rewindToll} is on — see
	 * {@link #aggressorSide} — so an XP-only-toll setup never reaches this respite.)
	 */
	public boolean aggressorReliefWhileActive = true;
	/**
	 * Extra burden eased per Aggressor loop while you have respite (0 = just stop climbing; >0 = the mind
	 * actively heals). Non-zero by default because canon has Al <b>looping deliberately to rest</b> — replaying
	 * a fixed window as often as he needs to smooth his own head out, so a redo is genuinely restorative while
	 * the inversion is carrying it.
	 *
	 * <p>At the default 0.5 against the +1.0 a normal loop adds, a burden sitting right at
	 * {@link #aggressorBurdenThreshold} will TEETER: an inverted loop eases you just under the line, the next
	 * loop is paid normally and puts you back over it. That oscillation is intended, not a bug — you hover at
	 * your breaking point, and (with {@link #aggressorAmnesia} on) you only learn the foe on the loops you
	 * actually pay for.
	 */
	public double aggressorBurdenEasePerLoop = 0.5;
	/**
	 * The canon price of the inversion (Re:Zero Arc 9): the side that holds the initiative is the side that
	 * does <b>not</b> remember the loops. While your resolve is broken and the foe is paying for the redo,
	 * your mind rests — and a resting mind learns nothing: {@link #enemyRead} stops ACCRUING. Without this,
	 * the Aggressor side is pure upside (no toll, no burden, and the edge still compounds), which inverts the
	 * trade it is supposed to be.
	 *
	 * <p>Only accrual stops. Read you already earned stays, keeps working, and then fades at the normal decay
	 * rate — deliberately NOT a mid-fight power cliff, which in a hardcore world could get you killed the
	 * instant your burden crossed a threshold. Requires {@link #aggressorReliefWhileActive}: in the harsher
	 * "you still pay too" mode you already take the full toll, so taking your memory as well would be a
	 * third punishment with nothing bought for it.
	 */
	public boolean aggressorAmnesia = true;
	/**
	 * Canon (late Arc 9): a practised Aggressor turns the inversion on <b>several minds at once</b>, in a very
	 * short span — Rom and the others around him all dropped. So once the killer has taken this loop's toll,
	 * the same fracture spreads to the other hostiles standing in the fight with it.
	 *
	 * <p>Only hostiles ({@code Enemy}) are touched — never a villager, a pet or livestock caught in the blast —
	 * and every rule the killer answers to still applies to each of them: boss immunity, the shatter threshold,
	 * the real-time fracture decay. Bounded by {@link #aggressorGroupRadius} and {@link #aggressorGroupMax} so a
	 * single return can never flatten a whole biome into husks.
	 */
	public boolean aggressorGroup = true;
	/** How far from you (blocks) the inversion spreads to the rest of the fight (0 = killer only). */
	public int aggressorGroupRadius = 12;
	/** Most ADDITIONAL foes one return can fracture beyond the killer itself (0 = killer only). */
	public int aggressorGroupMax = 4;
	/** Canon "ineffective against the already-insane": exempt bosses (Ender Dragon, Wither, Warden, Elder Guardian). */
	public boolean aggressorImmuneBosses = true;
	/** Particle/glow/sound feedback as a foe's mind frays and shatters. */
	public boolean aggressorCues = true;

	// --- A harder world: more mobs to fight (the loop refights whatever you anchor on) ---
	/** Spawn extra hostiles near you in dark spots as you explore, so dangerous groups actually form. */
	public boolean denserSpawns = true;
	/** Stop adding hostiles once this many are already near you. */
	public int denserSpawnsMax = 12;
	/** Include creepers among the extra spawns — off by default so they can't surprise-crater your base. */
	public boolean denserSpawnsCreepers = false;

	// --- The Domain sharpens the fight you anchor on ---
	/** Empower hostiles inside an armed Domain (Strength + Speed + extra health). */
	public boolean strongerMobs = true;
	/** Strength of that empowerment as a tier (1 = I … 5); 0 disables it. */
	public int mobStrength = 1;

	// --- Enemy Read: the loop hands you the edge to crack an unwinnable fight ---
	/**
	 * Master switch for "Enemy Read" — knowledge of an INDIVIDUAL foe (keyed by UUID) that grows as you
	 * fight (and especially as you DIE to) that specific creature, climbing a tier ladder that unlocks
	 * telegraphs, then damage/resistance, then weak-point bursts + interrupts. The faithful translation of
	 * Aldebaran memorising his enemies — the edge applies only against that foe and SURVIVES its death (a
	 * death you then undo by looping revives that same foe with its read intact); it fades only by real-time
	 * decay once you stop engaging it.
	 */
	public boolean enemyRead = true;
	/** Read gained each time you strike a studied foe (small — striking is cheap study). */
	public double enemyReadGainHit = 0.4;
	/** Read gained each time you weather a blow from a foe ("you saw it coming"). */
	public double enemyReadGainSurvive = 1.0;
	/** Read gained when a foe kills you and the Domain loops you back — the biggest teacher (0 = off). */
	public double enemyReadGainDeath = 5.0;
	/** Diminishing-returns softness: gains shrink as current read approaches this (0 = no taper). */
	public double enemyReadSoftCap = 16.0;
	/** How fast a foe's read fades in real time (units/min) when you stop engaging that individual. */
	public double enemyReadDecayPerMinute = 6.0;
	/** Effective read at which a foe becomes Observed (attack telegraphs unlock). */
	public double enemyReadObservedAt = 4.0;
	/** Effective read at which a foe becomes Studied (damage bonus + resistance + threat priority). */
	public double enemyReadStudiedAt = 12.0;
	/** Effective read at which a foe becomes Mastered (weak-point bursts + interrupts). */
	public double enemyReadMasteredAt = 28.0;
	/** Max bonus damage you deal to a fully-read foe, as a fraction (0.0 = off; 1.0 = up to +100%). */
	public double enemyReadDamageBonusMax = 1.0;
	/** Max damage reduction you take from a fully-read foe, as a fraction (0.0 = off; capped at 0.95). */
	public double enemyReadResistMax = 0.5;
	/** Extra damage fraction when you strike a Mastered foe mid-windup (weak point; 0.0 = off). */
	public double enemyReadWeakPointBonus = 1.0;
	/** At Mastered, your hit interrupts a foe's attack (stops its drink/draw/use). */
	public boolean enemyReadInterrupt = true;
	/** Glow a read foe a beat before it attacks (the telegraph), from Observed up. */
	public boolean enemyReadTelegraph = true;
	/** In a mixed group, glow + mark the single most dangerous studied foe (the priority threat). */
	public boolean enemyReadThreatGlow = true;
	/** How far (blocks) to scan for foes to telegraph / read (also the /matrix read range). */
	public int enemyReadScanRange = 24;

	// --- The revive journal (creatures killed away from the cube still return on a loop) ---
	/** Only revive creatures whose death YOU caused — keeps lure-and-kill, ignores passive mob farms. */
	public boolean reviveOnlyPlayerKills = true;
	/** Cap on creatures the revive journal tracks per loop (memory + mass-revive guard). */
	public int reviveJournalCap = 256;
	/**
	 * Capture (and rewind) entities this many blocks BEYOND the Domain cube, so a pet / animal / villager
	 * sitting just outside the edge — tamed, named, bred or traded after the anchor — is still restored to
	 * its set-time state. 0 = cube only.
	 */
	public int entityMargin = 16;

	/**
	 * On a loop, clear the target/anger/navigation (and restore full health) of any mob still hunting
	 * you — even the foe that lured you to the Domain's edge and killed you from just outside the cube
	 * (which the cube snapshot can't reset). The rewind makes your foes forget the life that ended.
	 */
	public boolean pacifyHuntersOnLoop = true;
	/** How far beyond the Domain edge to also pacify hunters, so a border straggler is caught. */
	public int pacifyHuntersMargin = 32;
	/**
	 * Keep pacifyHunters from touching foes the loop already restored to their exact set-time state — the
	 * cube snapshot's mobs and the revive journal's resurrected kills. A neutral mob (iron golem, wolf,
	 * zombified piglin) rebuilt from set-time NBT re-locks onto its angry-at target <em>during load</em>,
	 * so without this it would be pacified the instant after restore and forget the fight you anchored on.
	 * On (default) = a foe you set the Matrix against keeps hunting you on every loop, at its set-time
	 * anger and health. Off = old behaviour (pacify everything in range, clearing restored anger too).
	 */
	public boolean pacifySparesRestoredFoes = true;

	// --- Completeness: more of "you" and the world that the loop now rewinds ---
	/** Clear item-use cooldowns (ender pearl / chorus / shield / goat horn) on a loop. */
	public boolean resetItemCooldowns = true;
	/** Restore game mode + flight/build abilities to their set-time values on a loop. */
	public boolean rewindGameMode = true;
	/** Re-mount the vehicle (horse/boat/minecart) you anchored on, after the loop. */
	public boolean rewindMount = true;
	/**
	 * Restore air supply, fire ticks, freeze ticks and the hidden food-tick timer to their set-time
	 * values on a loop, instead of resetting them to a clean slate. Faithful to "the exact moment" —
	 * anchoring while drowning / on fire / freezing loops back into that state (like fall distance).
	 */
	public boolean rewindPlayerExtras = true;
	/** Rewind the Warden spawn-warning meter (sculk-shrieker level), so a loop can't carry it forward. */
	public boolean rewindWardenWarning = true;
	/** Rewind the enchanting-table RNG seed, so post-loop table offers match the anchored timeline. */
	public boolean rewindEnchantmentSeed = true;
	/** Rewind the respawn point (bed / charged anchor) to its set-time value, undoing a post-anchor sleep. */
	public boolean rewindSpawnPoint = true;
	/**
	 * Rewind the raid near the anchor to its set-time state on a loop: anchoring mid-raid means every
	 * redo refights it from that wave (bar, omen level and wave progress restored with the raiders),
	 * while a raid that only began after the anchor is stopped — the undone timeline takes it along
	 * (your restored Raid Omen lets you trigger it afresh).
	 */
	public boolean rewindRaids = true;
	/**
	 * Rewind the End's boss fight to its set-time state on a loop: anchoring mid-fight means every redo
	 * refights the dragon from that moment (its health, the surviving crystals, the kill/respawn state
	 * restored), and the fight stops spawning DUPLICATE dragons — the {@link net.minecraft.world.level.dimension.end.EnderDragonFight}
	 * is a SavedData no other layer touched, so a rewound-then-discarded dragon made the fight respawn a
	 * replacement each loop until they piled up. Off = the dragon fight runs forward, unrewound (the
	 * dragon then also isn't de-duplicated). Latched at {@code /matrix set}; only bites an End anchor.
	 */
	public boolean rewindDragonFight = true;
	/**
	 * On a loop, remove entities that came into being while armed — loot/XP dropped outside the cube
	 * and mobs that spawned outside it — so kills far from the anchor can't dupe loot and a spawner farm
	 * by your Matrix doesn't pile up across redos. Tags entities on spawn, sweeps the tagged ones.
	 */
	public boolean pruneSpawnedEntities = true;
	/**
	 * Trust the spawn-path tag over the protected-entity shield: an entity PROVABLY spawned while armed
	 * (stamped by the {@code ServerLevel.addFreshEntity} mixin — the path only genuine spawns take, never
	 * chunk reloads) is removed on a loop even if it has since picked up dropped gear (which makes a mob
	 * persistence-required), been named, or been tamed. This is what stops a mid-fight spawn from squatting
	 * in the Domain across every redo. Off = the old conservative behaviour (such entities are spared and
	 * accumulate). Latched at {@code /matrix set}.
	 */
	public boolean pruneProtectedSpawns = true;

	// --- Feedback / immersion ---
	public boolean rememberDeathCause = true;
	public boolean boundaryParticles = true;
	/** Show the boundary wall + warning within this many blocks of the edge. */
	public int boundaryWarnDistance = 8;
	/** Sound + particle burst on a loop. */
	public boolean loopCue = true;
	/** Let the loop cue's pitch descend as the burden climbs, so each return feels heavier. */
	public boolean loopCueHeartbeat = true;
	/** Loop cue plays the mod's own rewind sound event (resource-pack overridable) instead of the enderman whoosh. */
	public boolean loopCueCustom = true;
	/** Immersive "spoken word" flavour text on /matrix set and the loop whisper. */
	public boolean flavorText = true;
	/**
	 * When a death is NOT looped (you strayed outside the cube, or crossed into another world) — which
	 * in Minecraft Hardcore is the death that ends the run — show a final spoken-word title recapping
	 * how many times the Authority returned you before it could no longer reach you.
	 */
	public boolean finalReturnText = true;

	// --- Reliability ---
	/**
	 * Persist the Matrix the instant a loop completes AND the instant a death schedules one (not only on
	 * the ~30s timer), so a crash right after a rewind can't roll back the loop count + burden you just
	 * paid — and a crash BETWEEN a death and its end-of-tick rewind can't drop the loop entirely (leaving
	 * you alive, un-rewound, for free). The scheduled-loop marker is persisted on the death veto and
	 * cleared on the completed rewind, so it survives a crash and replays on relog. Turn off only if the
	 * extra saves ever cause a hitch — doing so re-exposes that crash window.
	 */
	public boolean flushOnLoop = true;

	// --- Achievements ---
	/** On a loop, revoke any advancement earned since the Matrix was set (the redo rewinds them too). */
	public boolean rewindAdvancements = true;

	// --- HUD ---
	/** Briefly show the loop count above the hotbar after each loop. Short and unobtrusive. */
	public boolean showLoopCount = true;

	// --- Loop memory ---
	/** Remember recent loops (death cause + burden) for /matrix history. In-memory; resets on relog. */
	public boolean loopHistory = true;
	/** How many recent loops to remember. */
	public int loopHistoryMax = 30;

	public static DomainConfig get() {
		return instance;
	}

	private static Path path() {
		return FabricLoader.getInstance().getConfigDir().resolve("authority_domain.json");
	}

	/** Load from disk (creating defaults if absent), then re-save to backfill any new keys. */
	public static void load() {
		Path p = path();
		try {
			if (Files.exists(p)) {
				try (Reader r = Files.newBufferedReader(p)) {
					DomainConfig c = GSON.fromJson(r, DomainConfig.class);
					if (c != null) {
						instance = c;
					}
				}
			}
		} catch (Exception e) {
			// An unreadable config must not be silently shrugged off: defaults would quietly take over
			// for the session (dropping e.g. a hand-set fail-closed journal collapse) and reproduce that
			// on EVERY launch — and the first in-game /matrix config save would then OVERWRITE the
			// user's hand-edited file with pure defaults. Set their file aside for manual recovery and
			// rebuild a clean default file (via the save() below) so disk and reality agree again.
			AuthorityDomain.LOGGER.error(
					"[Authority: Domain] Config file is unreadable; moving it to authority_domain.json.corrupt and rebuilding defaults.",
					e);
			try {
				Files.move(p, p.resolveSibling("authority_domain.json.corrupt"),
						StandardCopyOption.REPLACE_EXISTING);
			} catch (Exception moveEx) {
				AuthorityDomain.LOGGER.error(
						"[Authority: Domain] Could not set the corrupt config aside; the rebuilt defaults will overwrite it.",
						moveEx);
			}
		}
		save(); // backfill any new keys — and rebuild the file after a corrupt read
	}

	public static void save() {
		try {
			Path p = path();
			Files.createDirectories(p.getParent());
			try (Writer w = Files.newBufferedWriter(p)) {
				GSON.toJson(instance, w);
			}
		} catch (Exception e) {
			AuthorityDomain.LOGGER.error("[Authority: Domain] Could not write config.", e);
		}
	}
}

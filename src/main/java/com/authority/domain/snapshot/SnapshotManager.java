package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;
import com.authority.domain.journal.BlockJournal;
import com.authority.domain.journal.EntityReviveJournal;
import com.authority.domain.journal.SpawnJournal;
import com.authority.domain.persist.MatrixStore;
import com.authority.domain.world.DragonFightSnapshot;
import com.authority.domain.world.RaidSnapshot;
import com.authority.domain.world.WorldStateSnapshot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetExperiencePacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

/**
 * Stores each player's active Matrix and performs the loop-back on death — restoring the player,
 * the world's blocks/containers (every dimension), the entities, and time/weather to the anchored
 * moment, with a configurable toll for each forced redo.
 *
 * <p>All per-Matrix state lives in one {@link Matrix} object per player (a single {@code Map<UUID,
 * Matrix>}). The accumulating {@code burden} is the one exception, kept in its own map because it
 * outlives the Matrix (only real time eases it). Boundary visuals and mob difficulty are stateless,
 * delegated to {@link DomainRenderer} / {@link WorldDifficulty}.
 */
public final class SnapshotManager {
	/** Built-in default Domain radius (the leash half-extent); overridden by config + /matrix radius. */
	public static final int DEFAULT_RADIUS = 48;

	/** Current configurable Domain radius; applies to the next /matrix set. */
	private int radius = DEFAULT_RADIUS;

	/** Every player's active Matrix and all of its per-Matrix state. */
	private final Map<UUID, Matrix> matrices = new HashMap<>();
	/**
	 * Accumulating MENTAL burden per player — rises with each loop and slowly recovers in real time
	 * (see {@link #decayBurden}). The rewind toll scales off this, NOT the raw loop count: a panicked
	 * flurry of deaths stacks the burden high (heavy toll), while spacing them out lets it ease. Kept
	 * separate from {@link Matrix} on purpose: the weight survives a {@code clear()} / re-anchor.
	 */
	private final Map<UUID, Double> burden = new HashMap<>();

	/** Disk-backed persistence, bound on server start; null until then. Server-thread access only. */
	private MatrixStore store;
	private int flushTicks;
	/**
	 * In-memory monotonic floor for per-Matrix spawn-prune nonces (see {@code SpawnJournal}). Each
	 * {@code /matrix set} takes {@link #nextArmId()} — wall-clock based and strictly increasing — so a fresh
	 * anchor always gets a nonce distinct from every prior one, EVEN across a relog where a cleared Matrix
	 * left nothing on disk to seed from. (A plain reset-to-0 counter would reuse armId=1 after a clear+relog
	 * and re-enable the stale-tag data loss the nonce exists to prevent.)
	 */
	private long lastArmId;

	/** Apply the configured default radius (called once after the config loads). */
	public void initRadiusFromConfig() {
		setRadius(DomainConfig.get().defaultRadius);
	}

	/**
	 * The next per-Matrix spawn-prune nonce: wall-clock based and strictly increasing, so it is never
	 * reused even across a {@code /matrix clear} + relog — where the in-memory floor resets to 0 but the
	 * wall clock has advanced past every previously issued nonce. This is what makes a leaked spawn tag
	 * from a prior Matrix inert under a later one.
	 */
	private long nextArmId() {
		long now = System.currentTimeMillis();
		long next = now > lastArmId ? now : lastArmId + 1;
		lastArmId = next;
		return next;
	}

	/** Anchor the Matrix: snapshot the player + (optionally) entities + time/weather, and ARM the journals. */
	public void capture(ServerPlayer player) {
		arm(player, radius, null);
	}

	/** Outcome of {@link #redefine} — the checkpoint only moves from INSIDE the Domain that holds it. */
	public enum RedefineResult {
		/** The checkpoint moved to where you stand; the Domain, its radius and its tally carried over. */
		OK,
		/** Nothing to move — no Matrix is armed. */
		NO_MATRIX,
		/** You are outside the armed Domain (or in another world): anchoring HERE is a fresh /matrix set. */
		OUTSIDE
	}

	/**
	 * Move the Matrix — the checkpoint — to where the player stands, WITHOUT collapsing the Domain that
	 * holds it. This is the second half of Aldebaran's two-part activation ("expand the Domain" / "redefine
	 * the Matrix"): the Domain is opened once, and the checkpoint inside it is re-set as he advances.
	 *
	 * <p>The practical difference from {@code /matrix clear} + {@code /matrix set} is that there is never a
	 * moment where the player is unprotected — the new snapshots are taken and swapped in within this one
	 * call, so a death cannot land in a gap. The loop tally, the remembered history and the accumulated
	 * burden all carry over; only the anchored moment changes.
	 *
	 * <p>Deliberately refuses from outside the cube: re-anchoring somewhere the current Domain cannot reach
	 * is a different Domain, which is exactly what {@code /matrix set} is for. Keeping this verb "the same
	 * Domain, later moment" is what makes it safe to bind to a key and press mid-fight.
	 */
	public RedefineResult redefine(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m == null) {
			return RedefineResult.NO_MATRIX;
		}
		if (!isInsideDomain(player, m.player)) {
			return RedefineResult.OUTSIDE;
		}
		// Re-arm at the Domain's OWN radius, not the live default: redefining moves the checkpoint, it does
		// not re-negotiate the shape of the cube you anchored (a /matrix radius since then applies to the
		// next fresh set, as it always has).
		arm(player, m.player.radius, m);
		return RedefineResult.OK;
	}

	/**
	 * Take the layered snapshots and arm the journals at the player's current position.
	 *
	 * @param useRadius the Domain half-extent to capture at.
	 * @param existing  the Matrix to re-anchor IN PLACE (a {@code /matrix redefine}), or null to begin a
	 *                  fresh one. Re-anchoring in place is what carries the loop tally, the history and the
	 *                  last-killer over — they are properties of the Domain, not of the moment it points at.
	 */
	private void arm(ServerPlayer player, int useRadius, Matrix existing) {
		UUID id = player.getUUID();
		ServerLevel level = player.level();
		MinecraftServer server = level.getServer();
		DomainConfig cfg = DomainConfig.get();

		// Strip the spawn tags first: at THIS instant nothing has been born after the anchor, so a tag left
		// by the window that just ended (a re-set, or a redefine) is meaningless. It was already inert — the
		// sweep matches the current nonce only — but clearing it keeps the durable entity NBT honest, exactly
		// as /matrix clear does. Must run BEFORE markKnownLoaded, which is what classifies them going forward.
		SpawnJournal.untagAllLoaded(server);
		// Durably mark every loaded entity as PRE-DATING this Matrix BEFORE the cube capture, so the
		// snapshot NBT itself carries the KNOWN tag — a loop-restored entity is then recognized as
		// pre-existing from the moment it's re-added, with no window in which a chunk cycle could
		// misclassify it.
		SpawnJournal.markKnownLoaded(server);

		// Capture every layer into LOCALS first and only swap them into the Matrix once they have all
		// returned. This is what keeps a /matrix redefine all-or-nothing: a layer that throws mid-capture
		// aborts with the previous checkpoint still whole, instead of leaving a Matrix whose anchor has
		// moved but whose layers still describe the moment it replaced. A local also starts at null, so a
		// layer whose config was switched off since the last anchor goes AWAY on the swap rather than
		// lingering and rewinding to a checkpoint that no longer exists.
		PlayerSnapshot snapshot = PlayerSnapshot.capture(player, useRadius, cfg.entityMargin);
		EntitySnapshot entities = null;
		ContainerSnapshot containers = null;
		WorldStateSnapshot world = null;
		AdvancementSnapshot advancements = null;
		if (cfg.rewindEntities) {
			// Capture a MARGIN beyond the cube too, so a pet/villager/animal that sits just outside the
			// Domain (tamed, named, bred, traded after the anchor) is still rewound — the leash keeps the
			// PLAYER inside, but mobs roam freely across the edge.
			entities = EntitySnapshot.capture(level,
					domainCube(player.blockPosition(), useRadius).inflate(Math.max(0, cfg.entityMargin)));
		}
		if (cfg.rewindContainers) {
			// Same margin as entities, so a container straddling the cube edge (a base-edge hopper line /
			// sorter) is rewound symmetrically with the in-cube source — otherwise a transfer OUT to it
			// dupes (source refills, destination keeps the moved items).
			containers = ContainerSnapshot.capture(level, player.blockPosition(),
					useRadius + Math.max(0, cfg.entityMargin));
		}
		if (cfg.rewindTime || cfg.rewindWeather) {
			world = WorldStateSnapshot.capture(level);
		}
		if (cfg.rewindAdvancements) {
			advancements = AdvancementSnapshot.capture(player);
		}
		// Capture the raid raging near the anchor (or that there is none), so a loop restores the raid
		// to this moment — anchoring mid-raid means every redo refights it from this wave. Captured
		// even when rewindRaids is off: the snapshot then just LATCHES "off" (restore no-ops), so a
		// mid-window config toggle can't stop a pre-anchor raid this anchor never promised to rewind.
		RaidSnapshot raids = RaidSnapshot.capture(level, player.blockPosition(), useRadius, cfg.rewindRaids);
		// The End boss fight, latching its own config gate + "is this even the End" — so a mid-fight anchor
		// refights the dragon from that moment and, above all, the fight stops piling up duplicate dragons.
		DragonFightSnapshot dragonFight = DragonFightSnapshot.capture(level, cfg.rewindDragonFight);
		if (dragonFight.degraded()) {
			// The fight resisted encoding (same class of failure RaidSnapshot warns about): a loop will
			// leave it untouched rather than rewind it. Say so now, in chat, for the same reason.
			player.sendSystemMessage(Component.translatable("authority_domain.dragonfight.capture_degraded"));
		}
		if (raids.degraded()) {
			// The raging raid resisted capture (encode failure): a loop will STOP it instead of rewinding
			// it. Say so NOW — the player anchoring mid-raid is betting the fight on this snapshot, and a
			// server-log warning alone would let them find out on their first death. CHAT, not actionbar:
			// /matrix set sends its own actionbar confirmation right after capture() returns, which would
			// replace an actionbar warning before a single frame rendered it.
			player.sendSystemMessage(Component.translatable("authority_domain.raid.capture_degraded"));
		}
		// Every layer captured cleanly — commit them. A redefine mutates the EXISTING Matrix, so everything
		// that isn't a snapshot layer (the loop tally, the remembered history, the last killer feeding the
		// Aggressor side) carries over untouched: those belong to the Domain, not to the moment it points at.
		Matrix m = existing != null ? existing : new Matrix(snapshot);
		m.player = snapshot;
		m.entities = entities;
		m.containers = containers;
		m.world = world;
		m.advancements = advancements;
		m.raids = raids;
		m.dragonFight = dragonFight;
		if (existing == null) {
			m.loops = 0; // a fresh anchor starts a fresh loop count
		}
		m.armId = nextArmId(); // a fresh, never-reused spawn-prune nonce so a prior Matrix's leaked tags are inert
		burden.putIfAbsent(id, 0.0); // …but the mental burden carries over — only real time eases it

		matrices.put(id, m);

		// Single-player has one Matrix; drop any stale entries left by old (different-UUID) sessions.
		if (server != null && server.isSingleplayer() && !server.isPublished()) {
			retainOnly(id);
		}

		// Begin journaling block changes (every dimension), entity deaths, and entity spawns until the
		// loop or clear. The block journal is armed only when rewindBlocks is on — otherwise it would record
		// (and could hit its cap / collapse the Matrix) with nothing ever consuming it.
		if (cfg.rewindBlocks) {
			BlockJournal.arm();
		} else {
			BlockJournal.disarm();
		}
		EntityReviveJournal.arm();
		SpawnJournal.arm(m.armId); // markKnownLoaded already ran (top of capture, before the cube snapshot)
		flush(level.registryAccess());
	}

	/** Single-player: collapse the per-player state down to just this one Matrix. */
	private void retainOnly(UUID keep) {
		Set<UUID> only = Set.of(keep);
		matrices.keySet().retainAll(only);
		burden.keySet().retainAll(only);
	}

	public void clear(ServerPlayer player) {
		UUID id = player.getUUID();
		matrices.remove(id);
		// burden is NOT cleared — the mental weight outlives the Matrix and only eases with real time
		// (see decayBurden). Collapsing or re-anchoring your Domain doesn't wipe the toll you've built up.
		BlockJournal.disarm();
		EntityReviveJournal.disarm();
		SpawnJournal.disarm();
		// Strip the spawn tag from currently-loaded entities so a later, unrelated Matrix can't sweep them
		// as "spawned since" — the tag persists in entity NBT and would otherwise leak across Matrices.
		SpawnJournal.untagAllLoaded(player.level().getServer());
		flush(player.level().registryAccess());
	}

	/** Mark that this player's loop is scheduled to run at end-of-tick (the death was vetoed). */
	public void markPendingLoop(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m != null) {
			m.pendingLoop = true;
			// Persist the marker NOW (gated by flushOnLoop), so a crash/quit between this vetoed death and
			// the end-of-tick rewind can't drop the loop — on relog the persisted marker replays restore()
			// instead of leaving the player alive at full health, un-rewound, for free. The completed
			// rewind clears it (and re-flushes), so a normal loop never replays.
			if (DomainConfig.get().flushOnLoop) {
				flush(player.level().registryAccess());
			}
		}
	}

	/**
	 * Returns true (and clears the flag) if a loop restore is scheduled for this player. Safe to call
	 * for every player every tick: it is single-threaded with the death hook that sets the flag (both
	 * run on the server thread — the death vetoes in-tick, the restore runs at END_SERVER_TICK), so the
	 * set→consume handoff needs no extra synchronization.
	 */
	public boolean consumePendingLoop(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m != null && m.pendingLoop) {
			m.pendingLoop = false;
			return true;
		}
		return false;
	}

	/**
	 * Remember what killed the player — both the death message (to whisper back next loop) and WHO dealt it
	 * (the canon "Aggressor"), so a high-burden return can invert the toll onto that foe's mind. The killer is
	 * captured regardless of the {@code rememberDeathCause} flavour toggle: the two are independent.
	 */
	public void rememberDeath(ServerPlayer player, DamageSource source) {
		Matrix m = matrices.get(player.getUUID());
		if (m == null) {
			return;
		}
		if (DomainConfig.get().rememberDeathCause) {
			m.lastDeath = source.getLocalizedDeathMessage(player);
		}
		// Only a living, non-player killer can be made the Aggressor (the projectile's shooter, not the arrow).
		Entity killer = source.getEntity();
		m.lastKillerUuid = (killer instanceof LivingEntity living && !(killer instanceof Player))
				? living.getUUID()
				: null;
	}

	public int getRadius() {
		return radius;
	}

	/** Set the Domain radius (clamped 8..256), used for the next /matrix set. */
	public void setRadius(int blocks) {
		this.radius = Math.max(8, Math.min(256, blocks));
	}

	/**
	 * The Domain cube as an AABB, expanded by 1 on the max corner so it spans the full inclusive
	 * (2*radius+1)^3 block volume. Derived from the Matrix anchor so capture and restore match.
	 */
	private static AABB domainCube(BlockPos center, int radius) {
		return new AABB(
				center.getX() - radius, center.getY() - radius, center.getZ() - radius,
				center.getX() + radius + 1, center.getY() + radius + 1, center.getZ() + radius + 1);
	}

	public boolean hasMatrix(ServerPlayer player) {
		return matrices.containsKey(player.getUUID());
	}

	/**
	 * True while this player's resolve is BROKEN — the mental burden has climbed past the Aggressor threshold
	 * with that side armed — so the Domain's initiative has inverted and the next return breaks the foe's mind
	 * instead of exacting the toll on yours. The state {@code /matrix diagnose} reports, and the state
	 * {@code aggressorAmnesia} reads to stop Enemy Read accruing while the inversion holds.
	 *
	 * <p>Derived purely from live config + the current burden, with NO tracking of its own: it cannot desync
	 * from what {@code restore()} decides, drift across a relog, or get stuck on. Requires an armed Matrix —
	 * with no Domain there is no initiative to invert, and residual burden is then just weight you carry.
	 */
	public boolean resolveBroken(ServerPlayer player) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.aggressorSide || !cfg.rewindToll) {
			return false;
		}
		UUID id = player.getUUID();
		if (!matrices.containsKey(id)) {
			return false;
		}
		return burden.getOrDefault(id, 0.0) >= Math.max(1, cfg.aggressorBurdenThreshold);
	}

	/**
	 * True when the player has a Matrix AND the Domain can reach them (loops are unlimited). In the
	 * anchor dimension that means inside the cube; in ANOTHER dimension it means {@code allowDimensionTravel}
	 * is on — the config's promised cross-dimension rewind, so dying in the Nether/End returns you to the
	 * overworld anchor instead of being a permanent death. (When dimension travel is off, the leash has
	 * already collapsed the Matrix on crossing, so this only fires in the anchor dimension.)
	 */
	public boolean shouldLoop(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m == null) {
			return false;
		}
		boolean sameDim = player.level().dimension().equals(m.player.dimension);
		if (sameDim) {
			return isInsideDomain(player, m.player);
		}
		return DomainConfig.get().allowDimensionTravel;
	}

	/** Whether the player is physically within the Domain cube of this snapshot, same dimension. */
	private boolean isInsideDomain(ServerPlayer player, PlayerSnapshot snap) {
		if (!player.level().dimension().equals(snap.dimension)) {
			return false;
		}
		return Math.abs(player.getX() - snap.x) <= snap.radius
				&& Math.abs(player.getY() - snap.y) <= snap.radius
				&& Math.abs(player.getZ() - snap.z) <= snap.radius;
	}

	/**
	 * Every tick: enforce the leash (stray too far in the anchor dimension → collapse), render the
	 * boundary as you near the edge, drive /matrix show, empower the foes you anchored on, and surface a
	 * full-journal warning.
	 */
	public void tickBoundary(ServerPlayer player) {
		UUID id = player.getUUID();
		Matrix m = matrices.get(id);
		if (m == null) {
			return;
		}
		PlayerSnapshot snap = m.player;
		DomainConfig cfg = DomainConfig.get();
		boolean sameDim = player.level().dimension().equals(snap.dimension);

		if (sameDim) {
			double worst = Math.max(Math.abs(player.getX() - snap.x),
					Math.max(Math.abs(player.getY() - snap.y), Math.abs(player.getZ() - snap.z)));
			if (worst > snap.radius) {
				clear(player);
				player.sendSystemMessage(Component.translatable("authority_domain.boundary.strayed"), true);
				return;
			}
			if (cfg.boundaryParticles && (snap.radius - worst) <= cfg.boundaryWarnDistance
					&& player.tickCount % 4 == 0) {
				DomainRenderer.boundaryCurtain(player.level(), snap, player);
				player.sendSystemMessage(Component.translatable("authority_domain.boundary.strain"), true);
			}
		} else if (!cfg.allowDimensionTravel) {
			clear(player);
			player.sendSystemMessage(Component.translatable("authority_domain.boundary.left_dimension"), true);
			return;
		}

		// /matrix show: trace the full Domain outline for a few seconds so you can see its bounds.
		if (m.showTicks > 0) {
			if (sameDim && m.showTicks % 3 == 0) {
				DomainRenderer.wireframe(player.level(), snap, player);
			}
			m.showTicks--;
		}

		// Inside an armed Domain, the foes you anchored on are empowered — the Domain sharpens your fight.
		if (sameDim) {
			WorldDifficulty.empowerDomainMobs(player, domainCube(
					BlockPos.containing(snap.x, snap.y, snap.z), snap.radius), cfg);
		}

		// The change-log is full. Fail CLOSED if configured — collapse the Matrix so a death is unambiguously
		// unprotected rather than silently HALF-protected (only the first cap-many changes would rewind);
		// otherwise just warn in-game (and keep looping with degraded block rewind).
		if (BlockJournal.isCapReached()) {
			if (cfg.collapseMatrixOnJournalFull) {
				clear(player);
				player.sendSystemMessage(Component.translatable("authority_domain.journal_full_collapsed"), true);
				return;
			}
			if (player.tickCount % 40 == 0) {
				player.sendSystemMessage(Component.translatable("authority_domain.journal_full"), true);
			}
		}
	}

	/** Delegate the harder-world spawns; runs with or without a Matrix. */
	public void tickDenserSpawns(ServerPlayer player) {
		WorldDifficulty.tickDenserSpawns(player);
	}

	/** Begin a ~5s render of the full Domain outline. Returns false if there's no Matrix to reveal. */
	public boolean showBoundary(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m == null) {
			return false;
		}
		m.showTicks = 100;
		return true;
	}

	/**
	 * A death that was not looped — the player died beyond the Domain's reach. Tell them WHY (strayed
	 * outside the cube, or crossed into another world the Authority can't reach), so the boundary rule
	 * teaches itself, then collapse the Matrix.
	 */
	public void onRealDeath(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m == null) {
			return;
		}
		boolean otherDimension = !player.level().dimension().equals(m.player.dimension);
		String reason = otherDimension
				? "authority_domain.death.other_dimension"
				: "authority_domain.death.strayed";
		// The death the Authority could NOT catch — in Hardcore, the end of the run. Recap the returns
		// it bought (using the Matrix's own tally, BEFORE clear() drops it) as a final spoken-word beat.
		if (DomainConfig.get().finalReturnText) {
			finalReturn(player, m);
		}
		clear(player);
		player.sendSystemMessage(Component.translatable(reason), true);
	}

	/**
	 * A stark titled farewell on a death the Domain couldn't reach, recapping how many times it
	 * returned you. The title shows in the moments around the death; the chat line is the durable
	 * record (readable from the spectator chat log even after the death screen closes).
	 */
	private void finalReturn(ServerPlayer player, Matrix m) {
		double load = burden.getOrDefault(player.getUUID(), 0.0);
		Component recap = Component.translatable(
				"authority_domain.death.final.recap", m.loops, String.format("%.1f", load));
		try {
			player.connection.send(new ClientboundSetTitleTextPacket(
					Component.translatable("authority_domain.death.final.title")));
			player.connection.send(new ClientboundSetSubtitleTextPacket(recap));
		} catch (Exception ignored) {
			// A title is a nicety; never let a packet hiccup interfere with the death itself.
		}
		player.sendSystemMessage(recap);
	}

	/**
	 * Loop back to the Matrix in strict order — world blocks/containers (every dimension), then the
	 * raid (re-seated before the raiders that rejoin it by id), then entities (cube + revive any
	 * creatures killed elsewhere), then time/weather, then the player. Finally exact the price: the
	 * rewind toll, an optional XP toll, and a sensory cue.
	 *
	 * <p>Each world-state phase is isolated: if one layer throws (corrupt NBT, an unloaded dimension),
	 * it is logged and the rest of the sequence still runs, so the player is ALWAYS returned to a
	 * playable state and the toll is ALWAYS exacted rather than the whole loop aborting half-done.
	 */
	public void restore(ServerPlayer player) {
		UUID id = player.getUUID();
		Matrix m = matrices.get(id);
		if (m == null) {
			return;
		}
		PlayerSnapshot snap = m.player;
		ServerLevel level = player.level();
		MinecraftServer server = level.getServer();
		DomainConfig cfg = DomainConfig.get();
		ServerLevel anchorLevel = server != null ? server.getLevel(snap.dimension) : level;
		if (anchorLevel == null) {
			anchorLevel = level;
		}

		if (cfg.rewindBlocks && server != null) {
			try {
				BlockJournal.restoreAll(server);
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Block restore failed; continuing the loop.", ex);
			}
		}
		if (cfg.rewindContainers && m.containers != null) {
			try {
				m.containers.restore(anchorLevel); // after blocks: the host containers exist again
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Container restore failed; continuing the loop.", ex);
			}
		}
		// Rewind the raid BEFORE the entity layer: the set-time raid must sit in the live raid table
		// under its original id when the raiders are re-added, because each rebuilt Raider rejoins its
		// raid by saved RaidId during NBT load. A raid that only began inside the undone timeline is
		// stopped instead. The gate is LATCHED inside the snapshot at /matrix set (a live rewindraids
		// toggle mid-window changes nothing); only a Matrix saved before this layer existed (m.raids
		// == null) falls back to the legacy stop-only rule, still under the live config.
		try {
			BlockPos anchorPos = BlockPos.containing(snap.x, snap.y, snap.z);
			if (m.raids != null) {
				m.raids.restore(anchorLevel, anchorPos, snap.radius);
			} else if (cfg.rewindRaids) {
				RaidSnapshot.stopNearbyRaid(anchorLevel, anchorPos, snap.radius);
			}
		} catch (Exception ex) {
			AuthorityDomain.LOGGER.error("[Authority: Domain] Raid restore failed; continuing the loop.", ex);
		}
		// Close any open menu (and void the cursor stack) BEFORE the spawn sweep, not in the player
		// phase: closing returns the menu's input slots (crafting grid, anvil, enchant lapis, trade
		// slots) to the still-pre-rewind inventory, and when that inventory is FULL the returns
		// overflow onto the ground as item entities. Dropped here they are spawn-tagged and the sweep
		// below removes them in the same tick; dropped after the sweep (the old player-phase close)
		// they survived the loop as duplicates of stacks the rewind also restores.
		try {
			player.containerMenu.setCarried(ItemStack.EMPTY);
			player.inventoryMenu.setCarried(ItemStack.EMPTY);
			if (player.hasContainerOpen()) {
				player.closeContainer();
			}
		} catch (Exception ex) {
			AuthorityDomain.LOGGER.error("[Authority: Domain] Pre-sweep menu close failed; continuing the loop.", ex);
		}
		// Sweep entities that came into being while armed (loot/XP/mobs spawned outside the cube) BEFORE
		// re-adding the snapshot's entities, so the freshly-restored mobs (added below, untagged) are
		// never caught. Runs even if rewindEntities is off — the dupe leak is independent of the cube.
		if (server != null) {
			try {
				SpawnJournal.sweep(server);
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Spawn-journal sweep failed; continuing the loop.", ex);
			}
		}
		if (cfg.rewindEntities) {
			try {
				if (m.entities != null) {
					// Restore over the SAME inflated region the capture used — using the margin STORED on the
					// snapshot, not the live config, so a /matrix config entitymargin edit between set and loop
					// can't widen the intruder-scan past what was captured (which would delete pre-existing
					// entities in the new outer ring) or shrink it (leaving foreign mobs un-reverted).
					m.entities.restore(anchorLevel,
							domainCube(BlockPos.containing(snap.x, snap.y, snap.z), snap.radius)
									.inflate(snap.entityMargin));
				}
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Entity restore failed; continuing the loop.", ex);
			}
		}
		// Revive journaled kills regardless of rewindEntities — like the spawn sweep above, it's the safety
		// net for kills the cube snapshot MISSES (lured far away / another dimension), independent of cube
		// position rewind. Runs AFTER the cube restore so its dedup against restored mobs still holds.
		Set<UUID> revivedUuids = Set.of();
		if (server != null) {
			try {
				revivedUuids = EntityReviveJournal.reviveAll(server);
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Entity revive failed; continuing the loop.", ex);
			}
		}
		// Rewind the End boss fight (fight SavedData + dragon/crystal entities) while the spawn-journal
		// restore guard is still up, so the re-added dragon/crystals aren't tagged as spawned-this-arm and
		// swept. Latched at set: a null layer (pre-layer save) or a non-End / disabled one no-ops. This is
		// what both refights the dragon from the anchor AND wipes the duplicate dragons the fight had
		// spawned while it couldn't see the one the loop kept discarding.
		if (m.dragonFight != null) {
			try {
				m.dragonFight.restore(anchorLevel);
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Dragon-fight restore failed; continuing the loop.", ex);
			}
		}
		// The set-time entities are back in place; stop guarding so future spawns are tagged again.
		SpawnJournal.endRestore();
		// Make the foes forget: clear the mind of any mob still hunting you, including a border
		// straggler the cube snapshot can't cover (it sat outside the Domain when the Matrix was set).
		// Independent of rewindEntities — it's a mind reset, not a position rewind.
		if (cfg.pacifyHuntersOnLoop) {
			try {
				AABB region = domainCube(BlockPos.containing(snap.x, snap.y, snap.z), snap.radius)
						.inflate(Math.max(0, cfg.pacifyHuntersMargin));
				// Spare every foe the loop already restored to its exact set-time state — the cube
				// snapshot's mobs and the revive journal's resurrected kills. A neutral mob (golem,
				// wolf, piglin) re-locks onto its angry-at target during NBT load, so without this it
				// would be pacified the instant after we restore it, forgetting the fight you anchored on.
				Set<UUID> spared = new HashSet<>();
				if (cfg.pacifySparesRestoredFoes) {
					if (cfg.rewindEntities && m.entities != null) {
						spared.addAll(m.entities.savedUuids());
					}
					spared.addAll(revivedUuids);
				}
				EntitySnapshot.pacifyHunters(anchorLevel, region, player, spared);
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Pacifying hunters failed; continuing the loop.", ex);
			}
		}
		// Re-break any shattered husk the rewind just rebuilt whole. The cube snapshot / revive journal
		// restore a mid-window-shattered foe from its SET-TIME NBT — mind intact — and the Aggressor's
		// per-tick re-assert only reaches husks near the player, so a restored husk across the Domain
		// would fight on until approached. This is the one moment every rebuilt foe is loaded; runs after
		// pacify so the husk state (no AI, no target) is what the loop finally leaves in place.
		try {
			AuthorityDomain.AGGRESSOR.reassertBroken(anchorLevel);
		} catch (Exception ex) {
			AuthorityDomain.LOGGER.error("[Authority: Domain] Re-asserting shattered husks failed; continuing the loop.", ex);
		}
		if (m.world != null && (cfg.rewindTime || cfg.rewindWeather)) {
			try {
				m.world.restore(anchorLevel, cfg.rewindTime, cfg.rewindWeather);
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Time/weather restore failed; continuing the loop.", ex);
			}
		}
		if (cfg.rewindAdvancements && m.advancements != null) {
			try {
				m.advancements.restore(player); // revoke any advancement earned since the Matrix was set
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Advancement restore failed; continuing the loop.", ex);
			}
		}
		// The player restore is the one phase that MUST land — wrap it too, but it is last so nothing
		// it could throw can strand the world half-rewound.
		try {
			snap.restore(player);
		} catch (Exception ex) {
			AuthorityDomain.LOGGER.error("[Authority: Domain] Player restore failed.", ex);
		}

		// Tally this return, then exact the price — unless the Authority's initiative has inverted.
		m.loops += 1;

		// The canon Aggressor side: once your burden crosses the breaking point (broken resolve), the loop's
		// mental toll lands on the foe that forced it — its mind takes the fracture instead of yours. tryInflict
		// resolves the killer and returns true only if it found a valid, non-immune tormentor to take the toll.
		double currentLoad = burden.getOrDefault(id, 0.0);
		boolean redirected = false;
		if (cfg.aggressorSide && cfg.rewindToll && m.lastKillerUuid != null
				&& currentLoad >= Math.max(1, cfg.aggressorBurdenThreshold)) {
			redirected = AuthorityDomain.AGGRESSOR.tryInflict(player, anchorLevel, m.lastKillerUuid, currentLoad);
		}

		// Respite = the canon inversion is carrying the WHOLE price of this redo: no mental toll, no
		// burden accrual, and (below) no XP toll either — the foe pays so you don't. The harsher
		// no-relief mode keeps redirected=true (the foe fractures) but respite=false (you still pay).
		boolean respite = redirected && cfg.aggressorReliefWhileActive;
		double load;
		if (respite) {
			// The foe pays, so your mind rests — the burden stops climbing (and optionally eases a touch).
			load = currentLoad;
			double ease = Math.max(0.0, cfg.aggressorBurdenEasePerLoop);
			if (ease > 0.0) {
				load = Math.max(0.0, currentLoad - ease);
				if (load <= 0.0) {
					burden.remove(id);
				} else {
					burden.put(id, load);
				}
			}
		} else {
			// No inversion (or the harsher "you still pay too" mode): take the toll as normal. Only accrue burden
			// while the toll is active — otherwise a long toll-off grind (e.g. the 'easy' preset) would silently
			// bank hundreds of burden that slam in as a max-strength cliff the instant the toll is re-enabled.
			load = cfg.rewindToll ? burden.merge(id, 1.0, Double::sum) : burden.getOrDefault(id, 0.0);
			applyRewindToll(player, load);
		}

		// The XP toll rests during respite too — "the foe pays" covers every price of the redo, not just
		// the mental one (the harsher no-relief mode still charges it alongside the mental toll).
		if (cfg.xpTollLevels > 0 && !respite) {
			player.giveExperienceLevels(-cfg.xpTollLevels);
			// PlayerSnapshot.restore already sent the (pre-toll) XP packet and giveExperienceLevels sends
			// none of its own, so push the post-toll values or the client's XP bar shows the wrong level.
			player.connection.send(new ClientboundSetExperiencePacket(
					player.experienceProgress, player.totalExperience, player.experienceLevel));
		}
		DomainRenderer.loopCue(player, load);
		recordHistory(m, anchorLevel, load, cfg);

		// A short actionbar line — the loop count and current burden in the corner of your eye.
		if (cfg.showLoopCount) {
			player.sendSystemMessage(
					Component.translatable("authority_domain.loops", m.loops, String.format("%.1f", load)), true);
		}

		// Persist the moment the loop lands, so a crash right after the rewind can't silently roll back
		// the loop count + burden you just paid (the periodic flush is only every ~30s).
		if (cfg.flushOnLoop) {
			flush(level.registryAccess());
			if (redirected) {
				// The fracture/shatter this loop just inflicted must land in the SAME save window as the
				// burden relief it justified. Left to the Aggressor store's own ~30s cadence, a save (or
				// crash) in between persists the relief while forgetting the — permanent — shatter that
				// earned it, so the husk would wake up whole on the next restore with nothing to re-assert it.
				AuthorityDomain.AGGRESSOR.flush();
			}
		}
	}

	/** Append this loop to the player's remembered "memory" of how they keep dying, trimmed to the cap. */
	private static void recordHistory(Matrix m, ServerLevel anchorLevel, double load, DomainConfig cfg) {
		if (!cfg.loopHistory) {
			return;
		}
		String cause = m.lastDeath != null ? m.lastDeath.getString() : "an unknown end";
		long day = 0L;
		try {
			day = WorldStateSnapshot.currentDay(anchorLevel);
		} catch (Exception ignored) {
			// clock lookup is best-effort for the memory log; never let it disrupt a loop
		}
		m.history.addLast(new LoopRecord(m.loops, day, load, cause));
		int max = Math.max(1, cfg.loopHistoryMax);
		while (m.history.size() > max) {
			m.history.removeFirst();
		}
	}

	/**
	 * The price of the redo is the weight of the MENTAL burden — faithful to how Aldebaran describes
	 * his Domain (a mental weight, NOT Subaru's Witch-miasma; and no cap on loops). It scales off the
	 * ACCUMULATED burden, not the raw loop count: each toll lengthens with the burden, and (when
	 * {@code tollIntensifyEvery} > 0) also DEEPENS in strength the further past its threshold you lean —
	 * a clamped, escalating fog rather than a fixed flicker. With {@code accessibleToll} on, the visual
	 * Nausea/Darkness is swapped for a felt frailty (Slowness/Weakness) so the weight is still exacted
	 * without screen-darkening or camera warp.
	 */
	private void applyRewindToll(ServerPlayer player, double load) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.rewindToll) {
			return;
		}
		// Both tolls are gated behind a burden threshold — the early loops cost nothing, and only a long
		// grind of returns (default ~30) brings on disorientation, with dread (default ~45) later still.
		double nauseaAt = Math.max(1, cfg.tollNauseaAfterLoops);
		double dreadAt = Math.max(nauseaAt, cfg.tollDarknessAfterLoops);

		// Disorientation once the burden mounts: brief, deepening with each further return (cap 12s),
		// and growing in strength as the burden climbs past the threshold (clamped).
		if (load >= nauseaAt) {
			int secs = (int) Math.min(3.0 + (load - nauseaAt), 12.0);
			int amp = tollAmplifier(load - nauseaAt, cfg);
			var disorient = cfg.accessibleToll ? MobEffects.SLOWNESS : MobEffects.NAUSEA;
			player.addEffect(new MobEffectInstance(disorient, secs * 20, amp, false, false, true));
		}
		// Dread sets in later still, starting as a flicker and lengthening as it climbs (cap 14s),
		// likewise deepening in strength with the burden. With accessibleToll, a felt Weakness stands
		// in for the screen-darkening Darkness.
		if (load >= dreadAt) {
			int secs = (int) Math.min((load - dreadAt) * 2.0 + 2.0, 14.0);
			int amp = tollAmplifier(load - dreadAt, cfg);
			var dread = cfg.accessibleToll ? MobEffects.WEAKNESS : MobEffects.DARKNESS;
			player.addEffect(new MobEffectInstance(dread, secs * 20, amp, false, false, true));
		}
	}

	/**
	 * The effect amplifier from how far the burden is PAST a toll's threshold: one tier per
	 * {@code tollIntensifyEvery} units, clamped to {@code tollMaxAmplifier} so the toll can never become
	 * unsurvivable. Returns 0 when intensifying is off — the original fixed-strength behaviour.
	 */
	private static int tollAmplifier(double over, DomainConfig cfg) {
		if (cfg.tollIntensifyEvery <= 0 || over <= 0.0) {
			return 0;
		}
		int amp = (int) (over / cfg.tollIntensifyEvery);
		return Math.max(0, Math.min(Math.max(0, cfg.tollMaxAmplifier), amp));
	}

	// ---- status / history -----------------------------------------------------------------

	/** Short status: position, loops, burden — one line. */
	public String status(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m == null) {
			return "§7No Matrix.";
		}
		PlayerSnapshot snap = m.player;
		double load = burden.getOrDefault(player.getUUID(), 0.0);
		return String.format("§dMatrix §7[%.0f %.0f %.0f] r%d · loops §f%d §7· burden §f%.1f",
				snap.x, snap.y, snap.z, snap.radius, m.loops, load);
	}

	/** The player's remembered loops, newest last — kept terse. */
	public String history(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m == null || m.history.isEmpty()) {
			return "§7No loops yet.";
		}
		StringBuilder sb = new StringBuilder("§dLoops:");
		for (LoopRecord r : m.history) {
			sb.append(String.format("\n§7#%d d%d b%.1f §8%s", r.loopNumber(), r.day(), r.burden(), r.cause()));
		}
		return sb.toString();
	}

	/**
	 * A fuller self-audit than {@link #status}: whether the Domain can actually save you RIGHT NOW, how
	 * much margin you have to the edge, and whether the lifeline is intact — the journal-full / dropped-layer
	 * states that quietly degrade protection but never show on screen. Lets a careful player confirm the
	 * net before betting a hardcore world on it.
	 */
	public String diagnose(ServerPlayer player) {
		Matrix m = matrices.get(player.getUUID());
		if (m == null) {
			return "§dDomain diagnose§7: §cUNPROTECTED §7— no Matrix set. A death now is permanent.";
		}
		PlayerSnapshot snap = m.player;
		boolean sameDim = player.level().dimension().equals(snap.dimension);
		boolean protectedNow = shouldLoop(player);
		double load = burden.getOrDefault(player.getUUID(), 0.0);

		StringBuilder sb = new StringBuilder("§dDomain diagnose§7:");
		sb.append(protectedNow
				? "\n §aPROTECTED §7— a death here loops you back."
				: "\n §cUNPROTECTED §7— a death here is permanent.");
		if (sameDim) {
			double worst = Math.max(Math.abs(player.getX() - snap.x),
					Math.max(Math.abs(player.getY() - snap.y), Math.abs(player.getZ() - snap.z)));
			int toEdge = (int) Math.floor(snap.radius - worst);
			sb.append(String.format("\n §7edge in §f%d§7 blocks  (radius §f%d§7)", Math.max(0, toEdge), snap.radius));
		} else {
			sb.append("\n §7anchor is in another world: §f").append(snap.dimension.identifier());
		}
		sb.append(String.format("\n §7loops §f%d §7· burden §f%.1f", m.loops, load));
		// The Aggressor side: whether your resolve has broken (burden past the threshold) so the next return's
		// toll would invert onto your tormentor instead of you.
		DomainConfig cfg = DomainConfig.get();
		if (cfg.aggressorSide && cfg.rewindToll) {
			boolean turned = resolveBroken(player);
			sb.append(turned
					? String.format("\n §5Aggressor §7— resolve broken (§f%.1f§7/§f%d§7): a return now breaks your tormentor's mind",
							load, cfg.aggressorBurdenThreshold)
					: String.format("\n §7Aggressor §8— dormant (turns at burden §f%d§8)", cfg.aggressorBurdenThreshold));
			// The price of holding the initiative: the side that inverts the loop is the side that doesn't
			// remember it. Surfaced here because it is otherwise invisible — read stops growing silently.
			if (turned && cfg.aggressorAmnesia && cfg.aggressorReliefWhileActive) {
				sb.append("\n §8  …and while it holds you learn nothing: Enemy Read stops growing (what you have keeps fading)");
			}
		}
		sb.append("\n §7layers: ")
				.append(layerTag("entities", m.entities != null)).append(' ')
				.append(layerTag("containers", m.containers != null)).append(' ')
				.append(layerTag("world", m.world != null)).append(' ')
				.append(layerTag("advancements", m.advancements != null)).append(' ')
				// The raid snapshot now always exists but LATCHES whether the layer was on at set — grey
				// out a latched-off (or pre-layer) snapshot rather than painting it as active coverage.
				.append(layerTag("raid", m.raids != null && m.raids.enabled())).append(' ')
				// Green only when the fight layer was on AND a fight was actually captured cleanly.
				.append(layerTag("dragonfight", m.dragonFight != null && m.dragonFight.active()));
		if (m.dragonFight != null && m.dragonFight.degraded()) {
			sb.append("\n §6dragon-fight capture degraded — a loop will leave the fight untouched; re-set the Matrix to retry");
		}
		if (m.raids != null && m.raids.enabled() && m.raids.degraded()) {
			// The layer shows green (it was on and will act) but its coverage is the stop-only fallback:
			// the anchored raid resisted capture, so a loop ENDS it rather than rewinding it. Diagnose
			// exists precisely to surface this kind of quiet degradation.
			sb.append("\n §6raid capture degraded — a loop will STOP the anchored raid; re-set the Matrix to retry");
		}
		if (m.containers != null) {
			// Only block-entities in chunks LOADED at set-time were captured; on a large-radius Domain the
			// far edge may have been unloaded, so surface the count rather than implying full coverage.
			sb.append(String.format("\n §7containers captured §f%d §7(chunks loaded at set-time only)", m.containers.size()));
		}
		sb.append(String.format("\n §7blocks journaled §f%d§7/§f%d%s",
				BlockJournal.journaledCount(), BlockJournal.cap(),
				BlockJournal.isCapReached() ? "  §4FULL — re-set Matrix" : ""));
		sb.append(String.format("\n §7creatures to revive §f%d", EntityReviveJournal.size()));
		return sb.toString();
	}

	/** Green when a snapshot layer is present and will rewind, grey when it was off / dropped. */
	private static String layerTag(String name, boolean present) {
		return (present ? "§a" : "§8") + name;
	}

	/**
	 * Single-player robustness: a player's UUID can differ between launches (dev client uses a random
	 * {@code Player###} name; offline/renamed accounts change too), which would orphan the UUID-keyed
	 * Matrix. Single-player has one human, so on join we adopt the most-invested orphaned Matrix.
	 */
	public void onPlayerJoin(MinecraftServer server, ServerPlayer player) {
		UUID id = player.getUUID();
		if (matrices.containsKey(id) || matrices.isEmpty()) {
			return;
		}
		if (!server.isSingleplayer() || server.isPublished()) {
			return;
		}
		// Prefer the Matrix with the most loops, so a stray orphan can't shadow the real save.
		UUID orphan = null;
		int best = -1;
		for (Map.Entry<UUID, Matrix> e : matrices.entrySet()) {
			if (e.getValue().loops > best) {
				best = e.getValue().loops;
				orphan = e.getKey();
			}
		}
		if (orphan == null) {
			return;
		}
		rekey(orphan, id);
		AuthorityDomain.LOGGER.info(
				"[Authority: Domain] Re-bound a saved Matrix to the current player (UUID changed across relaunch): {} -> {} ({} loops).",
				orphan, id, best);
		flush(server.registryAccess());
	}

	/** Move a player's Matrix + burden from one UUID to another (used when adopting an orphan). */
	private void rekey(UUID from, UUID to) {
		if (from.equals(to)) {
			return;
		}
		Matrix m = matrices.remove(from);
		if (m != null) {
			matrices.put(to, m);
		}
		Double b = burden.remove(from);
		if (b != null) {
			burden.put(to, b);
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	/**
	 * Bind the disk store on server start and repopulate any saved Matrix. Each snapshot layer is
	 * deserialized in its own try/catch: one corrupt layer (an unknown item, a removed block) is
	 * dropped with a specific log line instead of discarding the whole Matrix — so a hard-won loop
	 * count and burden survive a single bad layer.
	 */
	public void bindStore(MatrixStore store, HolderLookup.Provider provider) {
		// This manager is a static singleton that survives switching single-player worlds within one
		// game session, so wipe every in-memory + static field from the PREVIOUS world before loading
		// this one. Without this, burden (and matrices, and the journals) leak across worlds — e.g. a
		// burden built up in world A would still be there on a fresh world B. Each world's saved data is
		// then loaded fresh from its own MatrixStore below.
		matrices.clear();
		burden.clear();
		flushTicks = 0;
		lastArmId = 0;
		BlockJournal.disarm();
		EntityReviveJournal.disarm();
		SpawnJournal.disarm();

		this.store = store;
		List<MatrixStore.MatrixData> saved = store.matrices();
		if (saved.size() > 1) {
			AuthorityDomain.LOGGER.warn(
					"[Authority: Domain] {} saved Matrices found; the block journal is single-player only, so only one journal is kept.",
					saved.size());
		}
		for (MatrixStore.MatrixData md : saved) {
			UUID id = md.owner();
			// A burden-only row (empty player tag) carries residual mental burden for a player who has NO
			// Matrix — the weight outlives a /matrix clear (and a leash/dimension/journal collapse) per the
			// documented invariant. Restore just the burden; there is no anchor to build a Matrix from.
			if (md.player().isEmpty()) {
				burden.put(id, Double.isFinite(md.burden()) ? md.burden() : 0.0);
				continue;
			}
			if (md.schemaVersion() > MatrixStore.CURRENT_SCHEMA) {
				AuthorityDomain.LOGGER.warn(
						"[Authority: Domain] Matrix {} was saved by a newer version (schema {} > {}); loading it best-effort.",
						id, md.schemaVersion(), MatrixStore.CURRENT_SCHEMA);
			} else if (md.schemaVersion() < MatrixStore.CURRENT_SCHEMA) {
				// Older-schema save: additive fields use optionalFieldOf so they load fine; this branch is the
				// hook the CURRENT_SCHEMA doc promises for any future field-MEANING migration (none needed yet).
				AuthorityDomain.LOGGER.info(
						"[Authority: Domain] Loading Matrix {} from older schema {} (current {}); no migration needed.",
						id, md.schemaVersion(), MatrixStore.CURRENT_SCHEMA);
			}
			PlayerSnapshot ps;
			try {
				ps = PlayerSnapshot.fromTag(provider, md.player());
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error(
						"[Authority: Domain] Player layer for Matrix {} is unreadable; dropping this Matrix (burden kept).", id, ex);
				// Salvage the burden even though the Matrix is lost: the mental weight is documented to
				// outlive the Matrix, and without this the next flush would erase it from disk permanently.
				burden.put(id, Double.isFinite(md.burden()) ? md.burden() : 0.0);
				continue; // no player anchor = no Matrix; the rest is meaningless without it
			}
			Matrix m = new Matrix(ps);
			// Each layer is null when its config gate was OFF at capture; flush() then writes an EMPTY tag for
			// it. Treat an empty tag as ABSENT (leave the field null) so the null-when-off invariant survives a
			// relog. Otherwise a later loop would run an EMPTY snapshot under live config — e.g. WorldState
			// would yank the day to tick 0 — and /matrix diagnose would falsely paint the layer as present.
			// A genuinely captured-but-empty layer is NOT an empty tag (its toTag always writes its own key).
			if (!md.entities().isEmpty()) {
				try {
					m.entities = EntitySnapshot.fromTag(provider, md.entities());
				} catch (Exception ex) {
					AuthorityDomain.LOGGER.error("[Authority: Domain] Entity layer for Matrix {} dropped (corrupt).", id, ex);
				}
			}
			if (!md.containers().isEmpty()) {
				try {
					m.containers = ContainerSnapshot.fromTag(provider, md.containers());
				} catch (Exception ex) {
					AuthorityDomain.LOGGER.error("[Authority: Domain] Container layer for Matrix {} dropped (corrupt).", id, ex);
				}
			}
			if (!md.world().isEmpty()) {
				try {
					m.world = WorldStateSnapshot.fromTag(provider, md.world());
				} catch (Exception ex) {
					AuthorityDomain.LOGGER.error("[Authority: Domain] World layer for Matrix {} dropped (corrupt).", id, ex);
				}
			}
			if (!md.advancements().isEmpty()) {
				try {
					m.advancements = AdvancementSnapshot.fromTag(provider, md.advancements());
				} catch (Exception ex) {
					AuthorityDomain.LOGGER.error("[Authority: Domain] Advancement layer for Matrix {} dropped (corrupt).", id, ex);
				}
			}
			if (!md.raids().isEmpty()) {
				try {
					m.raids = RaidSnapshot.fromTag(provider, md.raids());
				} catch (Exception ex) {
					AuthorityDomain.LOGGER.error("[Authority: Domain] Raid layer for Matrix {} dropped (corrupt).", id, ex);
				}
			}
			if (!md.dragonFight().isEmpty()) {
				try {
					m.dragonFight = DragonFightSnapshot.fromTag(provider, md.dragonFight());
				} catch (Exception ex) {
					AuthorityDomain.LOGGER.error("[Authority: Domain] Dragon-fight layer for Matrix {} dropped (corrupt).", id, ex);
				}
			}
			m.loops = md.loops();
			m.armId = md.armId();
			m.pendingLoop = md.pendingLoop(); // a death scheduled pre-crash replays on the next tick after join
			lastArmId = Math.max(lastArmId, md.armId()); // a future /matrix set stays distinct from saved nonces
			// Coerce a corrupt (NaN/Infinity) burden from an older save to 0 on load, so a poisoned value
			// can't survive even when decay is disabled (the toll reads this directly).
			burden.put(id, Double.isFinite(md.burden()) ? md.burden() : 0.0);
			try {
				BlockJournal.loadFrom(provider, md.journal());
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error("[Authority: Domain] Block journal for Matrix {} dropped (corrupt).", id, ex);
				// The journal's DATA is lost, but its ARMED state must not go with it: bindStore disarmed
				// everything up front, so leaving this loaded Matrix with an inactive journal would run
				// block-rewind silently DEAD (the mixin records nothing, restore reverts nothing) with no
				// in-game sign — the exact silent protection loss the in-memory journals' re-arm below
				// exists to prevent. Re-arm EMPTY under the same rule capture() uses; block changes made
				// before this relog are gone with the corrupt data, but changes from now on rewind again.
				if (DomainConfig.get().rewindBlocks) {
					BlockJournal.arm();
				}
			}
			matrices.put(id, m);
		}

		// The BlockJournal re-arms itself from its persisted 'active' flag, but the two in-memory journals
		// (spawn-prune + revive) have NO persisted state, so a Matrix loaded back as armed would otherwise
		// run with dupe-pruning and revival silently OFF after a relog — new mobs wouldn't be swept and
		// kills wouldn't revive (the exact symptom of the just-fixed revive bug, returning post-relog).
		// Re-arm them whenever a Matrix was loaded so the armed invariant holds across a restart.
		if (!matrices.isEmpty()) {
			// Re-arm with the SAVED nonce so the Matrix's spawn tags stay recognizable after a relog (a fresh
			// nonce would make this session's own spawns look foreign). lastArmId == the loaded Matrix's nonce
			// here (single-player keeps one Matrix).
			SpawnJournal.arm(lastArmId);
			EntityReviveJournal.arm();
			// No KNOWN re-seed needed on relog: the durable authority_domain_known tag lives in entity NBT,
			// so a set-time entity is recognized as pre-existing the moment its chunk reloads after a restart.
		}
	}

	/** Serialize the current Matrix state into the store; Minecraft persists it on save/quit. */
	public void flush(HolderLookup.Provider provider) {
		if (store == null) {
			return;
		}
		List<MatrixStore.MatrixData> list = new ArrayList<>();
		CompoundTag journalTag = BlockJournal.toTag(provider);
		for (Map.Entry<UUID, Matrix> e : matrices.entrySet()) {
			UUID id = e.getKey();
			Matrix m = e.getValue();
			list.add(new MatrixStore.MatrixData(
					id,
					m.player.toTag(provider),
					m.entities != null ? m.entities.toTag(provider) : new CompoundTag(),
					m.world != null ? m.world.toTag(provider) : new CompoundTag(),
					journalTag,
					m.loops,
					m.containers != null ? m.containers.toTag(provider) : new CompoundTag(),
					burden.getOrDefault(id, 0.0),
					m.advancements != null ? m.advancements.toTag(provider) : new CompoundTag(),
					m.raids != null ? m.raids.toTag(provider) : new CompoundTag(),
					m.armId,
					m.pendingLoop,
					MatrixStore.CURRENT_SCHEMA,
					m.dragonFight != null ? m.dragonFight.toTag(provider) : new CompoundTag()));
		}
		// Persist residual burden for players who currently have NO Matrix (cleared / strayed / collapsed) so
		// the accumulated mental weight survives a relog as the docs promise — written as a burden-only row
		// (empty player tag) that bindStore restores as burden without building a Matrix. Only positive
		// burdens reach here (decayBurden drops zeroed entries).
		for (Map.Entry<UUID, Double> e : burden.entrySet()) {
			UUID id = e.getKey();
			Double load = e.getValue();
			if (matrices.containsKey(id) || load == null || load <= 0.0) {
				continue; // matrix'd players are already written above; nothing to persist for zeroed burden
			}
			list.add(new MatrixStore.MatrixData(id, new CompoundTag(), new CompoundTag(), new CompoundTag(),
					new CompoundTag(), 0, new CompoundTag(), load, new CompoundTag(), new CompoundTag(), 0L,
					false, MatrixStore.CURRENT_SCHEMA, new CompoundTag()));
		}
		store.set(list);
	}

	/** Periodic flush (~every 30s while a Matrix is active) for crash/quit safety, plus burden decay. */
	public void tickPersistence(MinecraftServer server) {
		decayBurden();
		// Flush while a Matrix OR residual burden exists, so a cleared player's decaying burden is kept
		// fresh on disk (not frozen at its clear-time value, which would resurrect decayed burden on relog).
		if (store == null || (matrices.isEmpty() && burden.isEmpty())) {
			return;
		}
		if (++flushTicks >= 600) {
			flushTicks = 0;
			flush(server.registryAccess());
		}
	}

	/** Each tick, ease every player's mental burden back toward zero at the configured rate. */
	private void decayBurden() {
		if (burden.isEmpty()) {
			return;
		}
		double perTick = DomainConfig.get().burdenRecoverPerMinute / 1200.0; // 60s * 20 ticks
		if (!(perTick > 0.0)) {
			return; // <=0, or NaN/unset (negated guard is NaN-safe, unlike `perTick <= 0.0` which is false for NaN)
		}
		// Decay, self-healing any corrupt (NaN/Infinity) legacy value to 0, then drop entries that reach 0 —
		// a 0 burden is indistinguishable from absent (getOrDefault returns 0), so the map can't grow unbounded.
		burden.replaceAll((id, v) -> Math.max(0.0, (Double.isFinite(v) ? v : 0.0) - perTick));
		burden.values().removeIf(v -> v <= 0.0);
	}
}

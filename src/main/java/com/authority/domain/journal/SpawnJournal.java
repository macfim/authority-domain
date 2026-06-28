package com.authority.domain.journal;

import java.util.ArrayList;
import java.util.List;

import com.authority.domain.config.DomainConfig;
import com.authority.domain.util.EntityRemoval;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.player.Player;

/**
 * Tags entities that come into being while a Matrix is armed, so a loop can remove exactly them —
 * closing the "outside the cube" leaks the cube snapshot can't:
 *
 * <ul>
 *   <li>Loot (item entities) and XP orbs dropped by a mob you killed far from the anchor — the revive
 *       journal brings the mob back, but its drops would otherwise persist, so each kill dupes loot.</li>
 *   <li>Mobs that spawned (naturally, bred, from a spawner) outside the cube during the armed window —
 *       the cube snapshot never saw them, so a spawner farm by your anchor would accumulate every redo.</li>
 * </ul>
 *
 * <p>Mechanism: while armed, stamp a spawn tag (the {@link #TAG} prefix plus the Matrix's nonce,
 * persisted in the entity's NBT so it survives chunk unload/relog) on every entity at the moment it
 * comes into being — {@link #onFreshSpawn}, called from the {@code ServerLevel.addFreshEntity} mixin,
 * the one path every genuine spawn takes and no chunk-reload/teleport re-add ever does. On a loop,
 * sweep every loaded entity in every dimension and discard the ones carrying the CURRENT nonce.
 *
 * <p>{@code ServerEntityEvents.ENTITY_LOAD} ({@link #onEntityLoad}) fires for fresh spawns AND chunk
 * reloads alike, so it can no longer be the tagger; instead it CLASSIFIES arrivals. A fresh spawn was
 * already stamped at {@code addFreshEntity} before the event fired, so any UNtagged arrival reached the
 * world by a non-spawn path (chunk load, worldgen entities, cross-dimension re-add) and therefore
 * PRE-DATES the Matrix: it is marked with the SECOND durable tag, {@link #KNOWN_TAG} — the same tag
 * {@link #markKnownLoaded} stamps on everything loaded at {@code /matrix set}. Anything KNOWN is never
 * swept. Because both tags live in entity NBT they survive a full relog, so a set-time pet/villager —
 * or a wild animal whose chunk was unloaded when the Matrix was set — survives the loop.
 *
 * <p>A spawn tag from a PRIOR Matrix is made harmless by the per-Matrix nonce, NOT by relying on re-marking
 * it KNOWN: the previous design left a tag from Matrix-1 (leaked in unloaded-chunk NBT past a clear) able to
 * delete a legitimately pre-existing entity once Matrix-2 was set, because {@code markKnownLoaded} only
 * reaches LOADED entities. Now the sweep matches only the current nonce, so a prior Matrix's tag is inert;
 * when such a stale-tagged entity reloads, {@link #onEntityLoad} strips the foreign tag and marks it KNOWN
 * (it pre-dates the current Matrix), closing that data-loss path.
 *
 * <p>In-memory armed flag only; the durable state is the per-entity tags + the persisted nonce. Single-player.
 */
public final class SpawnJournal {
	/**
	 * Scoreboard-tag PREFIX stamped on entities born while armed; swept on a loop. The full tag carries a
	 * per-Matrix nonce ({@code TAG + "_" + armId}) so a tag stamped under one Matrix can never be mistaken
	 * for one stamped under another (see {@link #arm(long)}). The bare prefix is also the legacy (pre-nonce)
	 * tag form, recognized when stripping stale tags.
	 */
	public static final String TAG = "authority_domain_spawned";
	/** Durable tag marking an entity that PRE-DATES the current Matrix — never tagged or swept. */
	public static final String KNOWN_TAG = "authority_domain_known";

	private static boolean active = false;
	/** True while a loop is re-adding restored entities, so we don't tag them as "spawned since". */
	private static boolean restoring = false;
	/**
	 * The {@code pruneSpawnedEntities} config value LATCHED at arm time. Gates the {@link #sweep} (which
	 * discards) only — tagging in {@link #onFreshSpawn} is unconditional so the spawn tag stays a reliable
	 * "born after the anchor" signal for {@code EntityReviveJournal} even when the sweep is off. Latched so
	 * a live {@code /matrix config prunespawned} toggle mid-window can't desync the armed sweep from arm.
	 */
	private static boolean prunePolicy = false;
	/**
	 * The {@code pruneProtectedSpawns} config value LATCHED at arm time. When on (default), the spawn tag —
	 * now stamped on the PROVABLE spawn path, not the ambiguous load event — outranks
	 * {@link #isProtectedFromSweep}: a mob that spawned mid-window and then picked up your dropped gear
	 * (which sets persistence-required) or was named/tamed still never existed at the anchor, so the loop
	 * removes it. Off = the old conservative behaviour (such entities are spared and can accumulate).
	 */
	private static boolean pruneProtectedPolicy = true;
	/**
	 * The current Matrix's nonce, set at {@link #arm(long)} and persisted with the Matrix. The spawn tag is
	 * {@code TAG + "_" + armId}, so a leaked tag from a PRIOR Matrix (e.g. one that survived in unloaded-chunk
	 * NBT past a {@code /matrix clear}) carries a different armId and is therefore inert under this Matrix —
	 * it can never be swept as "spawned since", which previously deleted legitimately pre-existing entities.
	 */
	private static long armId = 0L;
	/** Cached {@code TAG + "_" + armId} for the current Matrix, recomputed on each {@link #arm(long)}. */
	private static String currentTag = TAG;

	private SpawnJournal() {
	}

	public static boolean isActive() {
		return active;
	}

	/** The current Matrix's spawn-tag nonce (persisted, so it stays stable across a relog). */
	public static long armId() {
		return armId;
	}

	/** Arm with the Matrix's persisted nonce, so its spawn tags stay recognizable across a relog. */
	public static void arm(long matrixArmId) {
		active = true;
		restoring = false; // a fresh arm always starts clean, even if a prior restore's endRestore was skipped
		prunePolicy = DomainConfig.get().pruneSpawnedEntities;
		pruneProtectedPolicy = DomainConfig.get().pruneProtectedSpawns;
		armId = matrixArmId;
		currentTag = TAG + "_" + armId;
	}

	/**
	 * Entities whose loss would be real data when their freshness is UNCERTAIN — covers tamed/owned pets,
	 * custom-named mobs, and persistence-required mobs (villagers, traders, structure/event mobs). This is
	 * the safety net for an entity with NO classification tag at all (pre-dating the tagging scheme, or
	 * stamped by an older build's ambiguous event tagger): rather than risk an irreplaceable pre-existing
	 * pet/villager, we refuse to destroy it. An entity stamped on the PROVABLE spawn path is different —
	 * see {@link #sweepableDespiteProtection}: certainty outranks this shield (by default), because a
	 * fresh-spawned mob that later picks up loot (persistence-required!) or a name never existed at the
	 * anchor and would otherwise squat in the Domain across every loop.
	 */
	public static boolean isProtectedFromSweep(Entity entity) {
		if (entity.hasCustomName()) {
			return true;
		}
		if (entity instanceof OwnableEntity owned && owned.getOwner() != null) {
			return true;
		}
		return entity instanceof Mob mob && mob.isPersistenceRequired();
	}

	/** True if the entity was tagged as spawned-since under the CURRENT Matrix (not a prior one). */
	public static boolean isSpawnedThisArm(Entity entity) {
		return entity.entityTags().contains(currentTag);
	}

	/**
	 * True when this entity's spawn tag PROVES it came into being under the current Matrix and policy says
	 * the {@link #isProtectedFromSweep} shield must NOT spare it (config {@code pruneProtectedSpawns},
	 * latched at arm). The shield exists for entities whose freshness is UNCERTAIN; an entity stamped on
	 * the {@code addFreshEntity} spawn path is certain, so picking up loot (persistence-required), a name,
	 * or an owner after it spawned doesn't earn it a place in a moment it never existed in. Consulted by
	 * both {@link #sweep} and the cube intruder-scan in {@code EntitySnapshot.restore}.
	 */
	public static boolean sweepableDespiteProtection(Entity entity) {
		return pruneProtectedPolicy && isSpawnedThisArm(entity);
	}

	/** Whether a scoreboard tag is one of our spawn tags — the current nonce, a prior one, or legacy bare. */
	private static boolean isSpawnTag(String tag) {
		return tag.equals(TAG) || tag.startsWith(TAG + "_");
	}

	public static void disarm() {
		active = false;
		restoring = false; // never leave the restore guard stuck across a clear (would silently disable tagging)
	}

	/**
	 * Mark every currently-loaded non-player entity as PRE-DATING this Matrix (durable {@link #KNOWN_TAG},
	 * persisted in NBT). Called from {@code /matrix set}. A set-time entity then survives a chunk reload —
	 * even across a full relog — instead of being mistaken for a fresh spawn and swept.
	 */
	public static void markKnownLoaded(MinecraftServer server) {
		if (server == null) {
			return;
		}
		for (ServerLevel level : server.getAllLevels()) {
			for (Entity entity : level.getAllEntities()) {
				if (entity != null && !(entity instanceof Player) && !entity.entityTags().contains(KNOWN_TAG)) {
					entity.addTag(KNOWN_TAG);
				}
			}
		}
	}

	/**
	 * Stamp a PROVABLY fresh-spawned entity (and any pre-attached riders) as born-after-the-anchor.
	 * Called from the {@code ServerLevel.addFreshEntity} mixin — the one path every genuine spawn takes
	 * and that no chunk-reload / cross-dimension re-add ever does — BEFORE the add fires
	 * {@code ENTITY_LOAD}, so {@link #onEntityLoad} can treat any still-untagged arrival as pre-existing.
	 */
	public static void onFreshSpawn(Entity entity) {
		if (!active || restoring || entity instanceof Player) {
			return; // restoring: the cube snapshot / revive journal are re-adding set-time entities
		}
		// NB: tagging is intentionally NOT gated by prunePolicy. Even when pruning (the sweep) is off, the
		// spawn tag is the signal EntityReviveJournal uses to know a creature came into being AFTER the
		// anchor and so must NOT be revived. Gating the tag on the prune flag silently re-enabled phantom
		// revival of post-anchor mobs whenever prune was off. The prune flag now gates only the sweep.
		for (Entity member : entity.getSelfAndPassengers().toList()) {
			if (member instanceof Player || member.entityTags().contains(currentTag)) {
				continue;
			}
			if (hasForeignSpawnTag(member)) {
				// A stale tag from a PRIOR Matrix arriving on the spawn path = a conversion of a mob that
				// pre-dated this checkpoint. Strip the inert tag and fall through to the KNOWN+fresh stamp.
				stripForeignSpawnTags(member);
				member.addTag(KNOWN_TAG);
			}
			if (member.entityTags().contains(KNOWN_TAG)) {
				// A mob CONVERSION (zombie→drowned, slime split, villager→zombie villager) copies the old
				// mob's NBT — tags included — into a brand-new entity and re-adds it through the spawn path.
				// This "fresh" entity REPLACES one that existed at the anchor, so it keeps KNOWN (the sweep
				// must never destroy it outright, and a kill must not phantom-revive a pure fresh spawn) —
				// but it ALSO gets the spawn tag, marking it RE-MATERIALIZED this arm. The cube intruder-scan
				// uses that pair to remove an in-cube conversion product whose set-time SOURCE the snapshot
				// is about to restore; without it, every loop kept the drowned AND re-created the zombie,
				// duplicating one mob per conversion per loop.
				member.addTag(currentTag);
				continue;
			}
			member.addTag(currentTag);
		}
	}

	/**
	 * Classify an entity arriving in the world. Called from the {@code ENTITY_LOAD} hook, which fires for
	 * fresh spawns and chunk reloads ALIKE — but a fresh spawn was already stamped by {@link #onFreshSpawn}
	 * before this event fired, so an UNtagged, un-KNOWN arrival reached the world by a non-spawn path
	 * (chunk load of an entity that was unloaded at {@code /matrix set}, worldgen chunk entities, a
	 * cross-dimension re-add): it PRE-DATES the Matrix and is durably marked {@link #KNOWN_TAG}. This
	 * closes the old "wild un-named animal in a chunk unloaded at set-time gets swept" hole — under the
	 * event-only design such an arrival was indistinguishable from a spawn and was doomed by default.
	 */
	public static void onEntityLoad(Entity entity) {
		if (!active || restoring || entity instanceof Player) {
			return; // restoring: the cube snapshot / revive journal are re-adding set-time entities
		}
		if (entity.entityTags().contains(currentTag)) {
			return; // stamped on the spawn path under THIS Matrix (or a chunk reload of such an entity)
		}
		if (entity.entityTags().contains(KNOWN_TAG)) {
			return; // already classified as pre-dating the Matrix
		}
		if (hasForeignSpawnTag(entity)) {
			// Tagged as spawned-since under a PRIOR Matrix (now cleared) and leaked here in chunk NBT. It
			// therefore already existed before THIS Matrix was set, so it PRE-DATES this checkpoint: strip the
			// stale tag and mark it KNOWN so neither the sweep nor the cube intruder-scan can destroy it.
			// Never stamp it as spawned-this-arm.
			stripForeignSpawnTags(entity);
			entity.addTag(KNOWN_TAG);
			return;
		}
		// Untagged while armed = arrived by a non-spawn path: it existed before this Matrix. Mark it KNOWN.
		entity.addTag(KNOWN_TAG);
	}

	/** True if the entity carries a spawn tag from a DIFFERENT armed window than the current one. */
	private static boolean hasForeignSpawnTag(Entity entity) {
		for (String tag : entity.entityTags()) {
			if (isSpawnTag(tag) && !tag.equals(currentTag)) {
				return true;
			}
		}
		return false;
	}

	/** Remove every spawn tag that isn't the current Matrix's nonce (stale prior-Matrix / legacy tags). */
	private static void stripForeignSpawnTags(Entity entity) {
		for (String tag : new ArrayList<>(entity.entityTags())) {
			if (isSpawnTag(tag) && !tag.equals(currentTag)) {
				entity.removeTag(tag);
			}
		}
	}

	/**
	 * Remove every entity tagged as spawned-while-armed, across all loaded dimensions. Called during a
	 * loop restore BEFORE the cube snapshot re-adds its entities, so genuine restored mobs aren't swept.
	 * Sets the {@code restoring} guard for the rest of the restore so the re-added set-time entities are
	 * not themselves re-tagged; {@link #endRestore()} clears it.
	 */
	public static void sweep(MinecraftServer server) {
		restoring = true;
		if (!prunePolicy) {
			return; // prune was off when this Matrix was armed (latched at arm time)
		}
		for (ServerLevel level : server.getAllLevels()) {
			// Collect first, discard after: calling discard() while iterating getAllEntities() mutates
			// the live entity list mid-iteration, which can surface null slots (NPE) or skip entries.
			// The null guard is belt-and-suspenders for an entity caught mid add/remove this tick.
			List<Entity> doomed = new ArrayList<>();
			for (Entity entity : level.getAllEntities()) {
				if (entity == null || entity instanceof Player || entity.isRemoved()) {
					continue;
				}
				if (entity.entityTags().contains(KNOWN_TAG)) {
					continue; // pre-dates the Matrix — never sweep it, even if it carries a stale spawn tag
				}
				if (!entity.entityTags().contains(currentTag)) {
					continue; // not spawned under THIS Matrix (a prior Matrix's nonce is inert)
				}
				// The tag is stamped on the PROVABLE spawn path (the addFreshEntity mixin), so by default it
				// outranks the protected-entity shield: a mid-window mob that picked up your dropped gear
				// (persistence-required), or was named/tamed after it spawned, still never existed at the
				// anchor — sweep it. This is what stopped "some mob came from who knows where and survives
				// every loop". pruneProtectedSpawns=off restores the old conservative spare.
				if (!pruneProtectedPolicy && isProtectedFromSweep(entity)) {
					continue;
				}
				doomed.add(entity);
			}
			for (Entity entity : doomed) {
				// Drop-free: a chest boat / chest minecart that spawned this arm is being un-spawned, so it must
				// not scatter its inventory as item entities — those drops would persist past the loop as a dupe.
				EntityRemoval.discardWithoutDrops(entity);
			}
		}
	}

	/** Clear the restoring guard once the loop has finished re-adding entities. Always call after sweep. */
	public static void endRestore() {
		restoring = false;
	}

	/**
	 * Strip the spawn tag off every currently-loaded entity. Called on {@code /matrix clear} so a tag
	 * stamped under one Matrix can't survive in entity NBT and then be swept by a LATER, unrelated Matrix.
	 * The durable {@link #KNOWN_TAG} is deliberately LEFT in place — it only ever protects a pre-existing
	 * entity, and a future Matrix re-marks its own set-time entities anyway. Best-effort over loaded chunks.
	 */
	public static void untagAllLoaded(MinecraftServer server) {
		if (server == null) {
			return;
		}
		for (ServerLevel level : server.getAllLevels()) {
			for (Entity entity : level.getAllEntities()) {
				if (entity == null) {
					continue;
				}
				// Strip every spawn tag form (current nonce, a prior Matrix's, or the legacy bare tag).
				for (String tag : new ArrayList<>(entity.entityTags())) {
					if (isSpawnTag(tag)) {
						entity.removeTag(tag);
					}
				}
			}
		}
	}
}

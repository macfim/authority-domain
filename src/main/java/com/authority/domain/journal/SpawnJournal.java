package com.authority.domain.journal;

import java.util.ArrayList;
import java.util.List;

import com.authority.domain.config.DomainConfig;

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
 * <p>Mechanism: on {@code ServerEntityEvents.ENTITY_LOAD} while armed, stamp a spawn tag (the {@link #TAG}
 * prefix plus the Matrix's nonce) persisted in the entity's NBT, so it survives chunk unload/relog. On a
 * loop, sweep every loaded entity in every dimension and discard the ones carrying the CURRENT nonce.
 *
 * <p>The danger is that {@code ENTITY_LOAD} also fires on chunk RELOAD, so a creature that PRE-DATES the
 * Matrix and whose chunk merely cycled would be mistaken for a fresh spawn and wrongly swept. To prevent
 * that we stamp a SECOND durable tag, {@link #KNOWN_TAG}, on every entity that exists at {@code /matrix
 * set} time (see {@link #markKnownLoaded}); anything carrying it is never tagged or swept. Because it
 * lives in the entity's NBT it survives a full relog, so a set-time pet/villager/animal whose chunk cycles
 * after a restart still survives the loop.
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
	 * discards) only — tagging in {@link #onEntityLoad} is unconditional so the spawn tag stays a reliable
	 * "born after the anchor" signal for {@code EntityReviveJournal} even when the sweep is off. Latched so
	 * a live {@code /matrix config prunespawned} toggle mid-window can't desync the armed sweep from arm.
	 */
	private static boolean prunePolicy = false;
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
		armId = matrixArmId;
		currentTag = TAG + "_" + armId;
	}

	/**
	 * Entities whose loss would be real data — never swept or intruder-deleted even if they carry (or get
	 * mis-stamped with) a spawn tag. Covers tamed/owned pets, custom-named mobs, and persistence-required
	 * mobs (villagers, traders, structure/event mobs). This is the safety net for a pre-existing entity in
	 * a chunk that was UNLOADED at {@code /matrix set} (so {@link #markKnownLoaded} never reached it) and
	 * later loads mid-window: {@code onEntityLoad} can't tell it from a fresh spawn, but if it is one of
	 * these we refuse to destroy it. (A genuinely fresh-spawned-then-tamed/named entity is also spared —
	 * keeping it is the lesser evil versus deleting an irreplaceable pre-existing one.)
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
	 * Tag a freshly-loaded entity if it's the kind a loop should erase. Called from the entity-load
	 * hook. We tag only loose loot, XP orbs, and mobs/creatures — never players, never entities that
	 * already carry the tag, and never an entity that PRE-DATES the Matrix ({@link #KNOWN_TAG}).
	 */
	public static void onEntityLoad(Entity entity) {
		if (!active || restoring || entity instanceof Player) {
			return; // restoring: the cube snapshot / revive journal are re-adding set-time entities
		}
		// NB: tagging is intentionally NOT gated by prunePolicy. Even when pruning (the sweep) is off, the
		// spawn tag is the signal EntityReviveJournal uses to know a creature came into being AFTER the
		// anchor and so must NOT be revived. Gating the tag on the prune flag silently re-enabled phantom
		// revival of post-anchor mobs whenever prune was off. The prune flag now gates only the sweep.
		if (entity.entityTags().contains(currentTag)) {
			return; // already stamped under THIS Matrix (e.g. chunk reload of a previously-tagged entity)
		}
		if (entity.entityTags().contains(KNOWN_TAG)) {
			return; // existed when the Matrix was armed — a chunk-reload, not a fresh spawn; never tag it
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
		if (isProtectedFromSweep(entity)) {
			// A tamed/named/persistence-required entity loading mid-window is almost certainly a pre-existing
			// one whose chunk was UNLOADED at set-time (so markKnownLoaded missed it). ENTITY_LOAD can't
			// prove spawn-vs-reload, so rather than risk deleting an irreplaceable pet/villager we mark it
			// KNOWN (durably spared) instead of stamping it as spawned-this-arm.
			entity.addTag(KNOWN_TAG);
			return;
		}
		// A genuinely fresh spawn under the current Matrix: loose loot + XP, mobs, projectiles, falling
		// blocks — anything that came into being after the anchor and would otherwise linger across a rewind.
		entity.addTag(currentTag);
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
				if (isProtectedFromSweep(entity)) {
					continue; // tamed/named/persistent — never destroy it even if it was mis-stamped as spawned
				}
				if (entity.entityTags().contains(currentTag)) {
					doomed.add(entity); // spawned-since under THIS Matrix (a prior Matrix's nonce is ignored)
				}
			}
			for (Entity entity : doomed) {
				entity.discard();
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

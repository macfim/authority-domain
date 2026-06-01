package com.authority.domain.journal;

import java.util.ArrayList;
import java.util.List;

import com.authority.domain.config.DomainConfig;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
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
 * <p>Mechanism: on {@code ServerEntityEvents.ENTITY_LOAD} while armed, stamp the {@link #TAG} scoreboard
 * tag (persisted in the entity's NBT, so it survives chunk unload/relog). On a loop, sweep every loaded
 * entity in every dimension and discard the tagged ones.
 *
 * <p>The danger is that {@code ENTITY_LOAD} also fires on chunk RELOAD, so a creature that PRE-DATES the
 * Matrix and whose chunk merely cycled would be mistaken for a fresh spawn and wrongly swept. To prevent
 * that we stamp a SECOND durable tag, {@link #KNOWN_TAG}, on every entity that exists at {@code /matrix
 * set} time (see {@link #markKnownLoaded}); anything carrying it is never tagged or swept. Because it
 * lives in the entity's NBT it survives a full relog — unlike an in-memory set, which a restart empties —
 * so a set-time pet/villager/animal whose chunk cycles after a restart still survives the loop. It also
 * makes a stale {@link #TAG} from a prior Matrix harmless: the entity is re-marked KNOWN by the next
 * {@code /matrix set}, so the next loop won't delete it.
 *
 * <p>In-memory armed flag only; the durable state is the two per-entity tags. Single-player, like the rest.
 */
public final class SpawnJournal {
	/** Scoreboard tag stamped on entities born while armed; swept on a loop. */
	public static final String TAG = "authority_domain_spawned";
	/** Durable tag marking an entity that PRE-DATES the current Matrix — never tagged or swept. */
	public static final String KNOWN_TAG = "authority_domain_known";

	private static boolean active = false;
	/** True while a loop is re-adding restored entities, so we don't tag them as "spawned since". */
	private static boolean restoring = false;

	private SpawnJournal() {
	}

	public static boolean isActive() {
		return active;
	}

	public static void arm() {
		active = true;
	}

	public static void disarm() {
		active = false;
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
		if (!DomainConfig.get().pruneSpawnedEntities) {
			return;
		}
		if (entity.entityTags().contains(TAG)) {
			return; // already stamped (e.g. chunk reload of a previously-tagged entity)
		}
		if (entity.entityTags().contains(KNOWN_TAG)) {
			return; // existed when the Matrix was armed — a chunk-reload, not a fresh spawn; never tag it
		}
		// Loose loot + XP always; other entities (mobs, projectiles, falling blocks) too — anything that
		// came into being after the anchor and would otherwise linger across the rewind.
		entity.addTag(TAG);
	}

	/**
	 * Remove every entity tagged as spawned-while-armed, across all loaded dimensions. Called during a
	 * loop restore BEFORE the cube snapshot re-adds its entities, so genuine restored mobs aren't swept.
	 * Sets the {@code restoring} guard for the rest of the restore so the re-added set-time entities are
	 * not themselves re-tagged; {@link #endRestore()} clears it.
	 */
	public static void sweep(MinecraftServer server) {
		restoring = true;
		if (!DomainConfig.get().pruneSpawnedEntities) {
			return;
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
				if (entity.entityTags().contains(TAG)) {
					doomed.add(entity);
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
				if (entity != null && entity.entityTags().contains(TAG)) {
					entity.removeTag(TAG);
				}
			}
		}
	}
}

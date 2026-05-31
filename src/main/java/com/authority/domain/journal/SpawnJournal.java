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
 * <p>Mechanism: on {@code ServerEntityEvents.ENTITY_LOAD} while armed, stamp a scoreboard tag on the entity
 * (persisted in its NBT, so it survives chunk unload/relog). On a loop, sweep every loaded entity in
 * every dimension and discard the tagged ones. The cube snapshot's own restored entities are NOT
 * tagged (they're added during the restore, after the loop sweep), so they're never caught.
 *
 * <p>In-memory armed flag only; the durable state is the per-entity tag, so nothing extra needs
 * persisting. Single-player, like the rest of the mod.
 */
public final class SpawnJournal {
	/** Scoreboard tag stamped on entities born while armed; swept on a loop. */
	public static final String TAG = "authority_domain_spawned";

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
	 * Tag a freshly-loaded entity if it's the kind a loop should erase. Called from the entity-load
	 * hook. We tag only loose loot, XP orbs, and mobs/creatures — never players, and never entities
	 * that already carry the tag (re-load of an already-tagged entity).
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
}

package com.authority.domain.journal;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

/**
 * While a Matrix is armed, records non-player creatures that DIE anywhere, so a loop can bring them
 * back — covering kills the cube {@link com.authority.domain.snapshot.EntitySnapshot} misses (e.g. a
 * mob you lured far away, or one in another dimension).
 *
 * <p>The cube snapshot restores entities near the Matrix to their exact set-time state; this journal
 * is the safety net for everything else: any creature that died during the loop and isn't otherwise
 * restored is recreated at full health where it fell. In-memory only (not persisted across relog).
 *
 * <p>By default (config {@code reviveOnlyPlayerKills}) only deaths YOU caused are recorded, so
 * lure-and-kill still rewinds while a passive mob farm running beside an armed Matrix is not
 * resurrected every loop. A cap ({@code reviveJournalCap}) bounds memory and mass-revive.
 */
public final class EntityReviveJournal {
	private record Dead(ResourceKey<Level> dim, CompoundTag nbt, List<UUID> stackUuids) {
	}

	private static final Map<UUID, Dead> DEAD = new HashMap<>();
	private static boolean active = false;
	private static boolean warnedCap = false;

	private EntityReviveJournal() {
	}

	public static void arm() {
		DEAD.clear();
		warnedCap = false;
		active = true;
	}

	public static void disarm() {
		active = false;
		DEAD.clear();
		warnedCap = false;
	}

	public static boolean isActive() {
		return active;
	}

	/** How many killed creatures are currently queued to revive on the next loop (for /matrix diagnose). */
	public static int size() {
		return DEAD.size();
	}

	/**
	 * Capture a dying creature's whole stack so it can be re-created on the next loop.
	 *
	 * @param playerCaused whether the player (directly or via a projectile/pet) caused this death;
	 *                     gated by {@code reviveOnlyPlayerKills}.
	 */
	public static void recordDeath(LivingEntity entity, boolean playerCaused) {
		if (!active || entity instanceof Player) {
			return;
		}
		// A creature that came into being AFTER the Matrix was set (tagged by the SpawnJournal) never
		// existed at the checkpoint. The rewind is to before it spawned, so it must simply be GONE — not
		// revived. Without this, a mob that spawned during the armed window (e.g. zombies at night) and was
		// then killed would be resurrected on the loop and linger in the rewound (morning) world. When
		// pruneSpawnedEntities is off nothing carries the tag, so this is a no-op and old behaviour stands.
		if (entity.entityTags().contains(SpawnJournal.TAG)) {
			return;
		}
		DomainConfig cfg = DomainConfig.get();
		// A creature that PRE-DATES the Matrix (KNOWN_TAG) existed at the checkpoint, so it must come back
		// HOWEVER it died — even if a pet/golem or the environment killed it, not you directly. Only a
		// creature that is NEITHER player-caused NOR pre-existing honours reviveOnlyPlayerKills (so a stray
		// passive death that slipped the spawn tag isn't resurrected every loop).
		boolean known = entity.entityTags().contains(SpawnJournal.KNOWN_TAG);
		if (cfg.reviveOnlyPlayerKills && !playerCaused && !known) {
			return;
		}
		if (DEAD.size() >= Math.max(1, cfg.reviveJournalCap)) {
			if (!warnedCap) {
				warnedCap = true;
				AuthorityDomain.LOGGER.warn(
						"[Authority: Domain] Revive journal reached its cap ({}); further kills won't be revived this loop.",
						cfg.reviveJournalCap);
			}
			return;
		}
		if (!(entity.level() instanceof ServerLevel serverLevel)) {
			return;
		}
		Entity root = entity.getRootVehicle();
		if (root instanceof Player) {
			return; // riding a player — leave that stack alone
		}
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, serverLevel.registryAccess());
			if (root.save(out)) {
				List<UUID> stackUuids = root.getSelfAndPassengers().map(Entity::getUUID).toList();
				DEAD.put(root.getUUID(), new Dead(serverLevel.dimension(), out.buildResult(), stackUuids));
			}
		}
	}

	/** Re-create every recorded dead creature that isn't already back (the cube may have restored some). */
	public static void reviveAll(MinecraftServer server) {
		if (DEAD.isEmpty()) {
			return;
		}
		for (Map.Entry<UUID, Dead> e : DEAD.entrySet()) {
			Dead dead = e.getValue();
			ServerLevel level = server.getLevel(dead.dim());
			if (level == null) {
				continue;
			}
			if (level.getEntityInAnyDimension(e.getKey()) != null) {
				continue; // root already alive again (e.g. restored by the cube snapshot)
			}
			// Clear any lingering member of this stack (a surviving passenger whose root died) so the
			// duplicate-UUID guard in tryAddFreshEntityWithPassengers doesn't silently drop the whole stack.
			for (UUID member : dead.stackUuids()) {
				Entity existing = level.getEntityInAnyDimension(member);
				if (existing != null && !(existing instanceof Player) && !existing.isRemoved()) {
					existing.discard();
				}
			}
			try (ProblemReporter.ScopedCollector reporter =
					new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
				EntityType.create(
						TagValueInput.create(reporter, level.registryAccess(), dead.nbt()),
						level, EntitySpawnReason.LOAD)
						.ifPresent(created -> {
							// Heal the WHOLE stack (root and any riders) to full set-time health, not just the root.
							for (Entity member : created.getSelfAndPassengers().toList()) {
								if (member instanceof LivingEntity living) {
									living.setHealth(living.getMaxHealth());
								}
							}
							if (!level.tryAddFreshEntityWithPassengers(created)) {
								created.discard();
							}
						});
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.warn("[Authority: Domain] Failed to revive a journaled entity.", ex);
			}
		}
		DEAD.clear();
		warnedCap = false;
	}
}

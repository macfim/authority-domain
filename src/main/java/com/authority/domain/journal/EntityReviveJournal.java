package com.authority.domain.journal;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;
import com.authority.domain.util.EntityRemoval;
import com.authority.domain.world.DragonFightSnapshot;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityProcessor;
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
		// The dragon fight is owned by DragonFightSnapshot — never resurrect a killed dragon / arena
		// crystal here (a generic revive would fight that layer's authoritative rebuild and could
		// resurrect a dragon an overworld-anchored Matrix never captured).
		if (DragonFightSnapshot.isFightManaged(entity)) {
			return;
		}
		// A creature that came into being AFTER the Matrix was set (tagged by the SpawnJournal) never
		// existed at the checkpoint. The rewind is to before it spawned, so it must simply be GONE — not
		// revived. Without this, a mob that spawned during the armed window (e.g. zombies at night) and was
		// then killed would be resurrected on the loop and linger in the rewound (morning) world. The
		// SpawnJournal now tags spawns regardless of pruneSpawnedEntities (the prune flag gates only the
		// sweep), so this exclusion holds even when pruning is off — fixing the phantom-revival that
		// otherwise resurrected post-anchor kills whenever prune was disabled.
		if (SpawnJournal.isSpawnedThisArm(entity)) {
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
		// A pre-existing (KNOWN) set-time creature is largely exempt from the SOFT cap: it genuinely existed
		// at the checkpoint and (if lured/drifted beyond cube+margin) the cube snapshot doesn't cover it, so
		// the revive journal is its only safety net — dropping it at the soft cap would lose a real set-time
		// mob. But it still respects a generous HARD ceiling (16x), so culling a huge in-cube KNOWN farm in
		// one armed window can't grow the journal without bound (those in-cube mobs are already restored by
		// the cube snapshot, so dropping the overflow is harmless). The soft cap guards non-KNOWN floods.
		// Clamp at the use site (not just the /matrix config path): a hand-edited config JSON bypasses the
		// command's 1..4096 clamp, and an absurd value would overflow cap*16 to a NEGATIVE int — making the
		// guard always true and silently dropping every revive (incl. KNOWN set-time mobs). 4096*16 is safe.
		int cap = Math.max(1, Math.min(4096, cfg.reviveJournalCap));
		int limit = known ? cap * 16 : cap;
		if (DEAD.size() >= limit) {
			if (!warnedCap) {
				warnedCap = true;
				AuthorityDomain.LOGGER.warn(
						"[Authority: Domain] Revive journal reached its cap ({}); further {} kills won't be revived this loop.",
						limit, known ? "pre-existing" : "non-pre-existing");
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
		// A passenger that died while its VEHICLE survives must be recorded on its OWN. die() does not
		// dismount the dying rider, so keying by the live root would file the entry under the surviving
		// vehicle's UUID — and reviveAll would then find the vehicle alive and skip the whole stack, never
		// bringing the rider back. saveAsPassenger writes the rider's full NBT (with its type id) without
		// mutating the live vehicle; it revives standalone where it fell.
		boolean rootGone = root.isRemoved() || (root instanceof LivingEntity rootLiving && !rootLiving.isAlive());
		Entity recordEntity = (entity.isPassenger() && root != entity && !rootGone) ? entity : root;
		// The entity we'd actually record (often the root vehicle, not the dying passenger) must itself not
		// be spawned-since: reviving a root that came into being after the anchor would resurrect a stack
		// that never existed at the checkpoint. The dying-entity guard above doesn't cover a pre-existing
		// rider dying on a spawned-this-arm vehicle.
		if (SpawnJournal.isSpawnedThisArm(recordEntity)) {
			return;
		}
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, serverLevel.registryAccess());
			boolean saved = recordEntity == root ? recordEntity.save(out) : recordEntity.saveAsPassenger(out);
			if (saved) {
				List<UUID> stackUuids = recordEntity.getSelfAndPassengers().map(Entity::getUUID).toList();
				DEAD.put(recordEntity.getUUID(), new Dead(serverLevel.dimension(), out.buildResult(), stackUuids));
			}
		}
	}

	/**
	 * Re-create every recorded dead creature that isn't already back (the cube may have restored some).
	 *
	 * @return every UUID this journal is responsible for restoring to set-time state (each entry's whole
	 *         stack). A revived neutral mob re-locks onto its angry-at target during load, so the loop's
	 *         {@code pacifyHunters} pass must spare these — otherwise a foe you angered, killed, and looped
	 *         back would forget you. Empty when nothing was journaled.
	 */
	public static Set<UUID> reviveAll(MinecraftServer server) {
		if (DEAD.isEmpty()) {
			return Set.of();
		}
		Set<UUID> handled = new HashSet<>();
		for (Map.Entry<UUID, Dead> e : DEAD.entrySet()) {
			Dead dead = e.getValue();
			ServerLevel level = server.getLevel(dead.dim());
			if (level == null) {
				continue;
			}
			Entity existingRoot = level.getEntityInAnyDimension(e.getKey());
			boolean backAlive = existingRoot != null && !existingRoot.isRemoved()
					&& !(existingRoot instanceof LivingEntity living && !living.isAlive());
			if (backAlive) {
				// Root already alive again (e.g. restored by the cube snapshot): it IS a faithfully
				// restored set-time foe, so mark it handled — the loop's pacify pass must spare it too.
				// The aliveness test matters: a corpse mid-death-animation (a LivingEntity stays in the
				// entity index for ~20 ticks after dying) is NOT "back" — a plain non-null check mistook
				// a mob killed in the last second before the loop for a restored one and never revived it.
				// The corpse itself is cleared by the stack-clearing pass below before the re-add.
				handled.addAll(dead.stackUuids());
				continue;
			}
			// Clear any lingering member of this stack (a surviving passenger whose root died) so the
			// duplicate-UUID guard in tryAddFreshEntityWithPassengers doesn't silently drop the whole stack.
			for (UUID member : dead.stackUuids()) {
				Entity existing = level.getEntityInAnyDimension(member);
				if (existing != null && !(existing instanceof Player) && !existing.isRemoved()) {
					// Drop-free: discarding a lingering chest boat / chest minecart here would scatter its
					// items, duplicating them against the stack we're about to revive with the same contents.
					EntityRemoval.discardWithoutDrops(existing);
				}
			}
			try (ProblemReporter.ScopedCollector reporter =
					new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
				// loadEntityRecursive (NOT EntityType.create) so a revived VEHICLE comes back with its riders:
				// create(ValueInput,…) drops the nested Passengers, leaving a mount rider-less on revival.
				Entity created = EntityType.loadEntityRecursive(
						TagValueInput.create(reporter, level.registryAccess(), dead.nbt()),
						level, EntitySpawnReason.LOAD, EntityProcessor.NOP);
				if (created != null) {
					// Heal the WHOLE stack (root and any riders) to full set-time health, not just the root.
					for (Entity member : created.getSelfAndPassengers().toList()) {
						if (member instanceof LivingEntity living) {
							living.setHealth(living.getMaxHealth());
						}
					}
					if (level.tryAddFreshEntityWithPassengers(created)) {
						// Only now is this stack actually back in the world — mark it handled so the
						// loop's pacify pass spares its (load-restored) anger. A failed add adds nothing.
						handled.addAll(dead.stackUuids());
					} else {
						EntityRemoval.discardWithoutDrops(created); // a failed re-add must not scatter the rebuilt container
					}
				}
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.warn("[Authority: Domain] Failed to revive a journaled entity.", ex);
			}
		}
		DEAD.clear();
		warnedCap = false;
		return handled;
	}
}

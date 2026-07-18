package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.journal.SpawnJournal;
import com.authority.domain.util.EntityRemoval;
import com.authority.domain.world.DragonFightSnapshot;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityProcessor;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Snapshot of every non-player entity in the Domain cube (mobs, dropped items, item frames,
 * paintings, armor stands, vehicles with their riders, ...), so that on each loop the living
 * contents of the Domain rewind exactly like its blocks do.
 *
 * <p>Only ROOT entities are serialized. {@link Entity#save} refuses to write a passenger by
 * itself (it returns {@code false} when {@code isPassenger()}), and {@code saveWithoutId} writes
 * each vehicle's passengers as a recursive {@code "Passengers"} list. So one saved tag per root
 * captures the whole vehicle/rider stack, and {@link EntityType#create(ValueInput, net.minecraft.world.level.Level,
 * EntitySpawnReason)} rebuilds the entire stack (re-attaching riders) with the original UUIDs.
 *
 * <p>On restore every saved UUID (root <em>and</em> indirect passengers) is discarded first —
 * including any entity that wandered out of the cube — because
 * {@link ServerLevel#tryAddFreshEntityWithPassengers} silently adds nothing if any UUID in the
 * stack still exists (the duplicate-UUID guard behind MC-82945).
 */
public final class EntitySnapshot {

	/** One saved root entity: its full NBT (incl. nested Passengers) plus every UUID in its stack. */
	private static final class SavedEntity {
		final CompoundTag tag;
		final List<UUID> stackUuids;

		SavedEntity(CompoundTag tag, List<UUID> stackUuids) {
			this.tag = tag;
			this.stackUuids = stackUuids;
		}
	}

	/** Codec for one saved root stack: its full NBT plus every UUID in the stack. */
	private static final Codec<SavedEntity> ENTRY_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			CompoundTag.CODEC.fieldOf("tag").forGetter(s -> s.tag),
			UUIDUtil.CODEC.listOf().fieldOf("uuids").forGetter(s -> s.stackUuids))
			.apply(instance, SavedEntity::new));

	private final List<SavedEntity> saved;
	/** Flat union of every UUID across every saved stack (for fast collision clearing on restore). */
	private final Set<UUID> allSavedUuids;

	private EntitySnapshot(List<SavedEntity> saved, Set<UUID> allSavedUuids) {
		this.saved = saved;
		this.allSavedUuids = allSavedUuids;
	}

	/**
	 * Every UUID captured at set-time (root + passengers, across the cube + margin). Consumed by
	 * {@code SnapshotManager.restore} to build the {@code pacifyHunters} "spared" set — a neutral mob the
	 * loop just restored from set-time NBT re-locks onto its angry-at target during load, so it must be
	 * spared from the post-loop pacify pass to keep the hostility you anchored on. (Pre-existence safety
	 * for the SpawnJournal is handled separately by the durable per-entity {@code KNOWN_TAG} in NBT, not by
	 * this set.)
	 */
	public Set<UUID> savedUuids() {
		return allSavedUuids;
	}

	/** Capture every non-player entity whose bounding box intersects {@code cube}. */
	public static EntitySnapshot capture(ServerLevel level, AABB cube) {
		HolderLookup.Provider provider = level.registryAccess();

		List<Entity> inCube = level.getEntitiesOfClass(
				Entity.class, cube,
				// The dragon fight (dragon + arena crystals) is owned exclusively by DragonFightSnapshot;
				// capturing it here too would race that layer and re-introduce the duplicate-dragon desync.
				e -> !(e instanceof Player) && !e.isRemoved() && !DragonFightSnapshot.isFightManaged(e));

		List<SavedEntity> saved = new ArrayList<>();
		Set<UUID> allSavedUuids = new HashSet<>();
		Set<UUID> savedRoots = new HashSet<>();

		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			for (Entity entity : inCube) {
				Entity root = entity.getRootVehicle();
				// A player riding a mob would make the player the root — never capture that stack.
				if (root instanceof Player || root.isRemoved()) {
					continue;
				}
				if (!savedRoots.add(root.getUUID())) {
					continue; // already captured this vehicle stack via another passenger
				}

				TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
				if (!root.save(out)) {
					savedRoots.remove(root.getUUID());
					continue;
				}
				CompoundTag tag = out.buildResult();

				List<UUID> stackUuids = new ArrayList<>();
				for (Entity member : root.getSelfAndPassengers().toList()) {
					if (member instanceof Player) {
						continue; // a player riding a captured mount — never track the player's UUID (it would
						          // leak into the pacify 'spared' / replace sets); the player is rewound + re-mounted
						          // by PlayerSnapshot, and loadEntityRecursive drops the un-creatable player passenger.
					}
					stackUuids.add(member.getUUID());
				}
				allSavedUuids.addAll(stackUuids);
				saved.add(new SavedEntity(tag, stackUuids));
			}
		}
		return new EntitySnapshot(saved, allSavedUuids);
	}

	/**
	 * Rewind the Domain's entities: recreate each saved stack with its original UUIDs, removing the
	 * current set as we go. Every mob in the cube at set-time is restored to that exact state — full
	 * health, original spot — so on each death you refight the same foes you anchored on, until you
	 * finally clear them in a single life.
	 *
	 * <p>Ordering is deliberate to never LOSE an entity: we first build the replacements from NBT
	 * <em>before</em> discarding anything. Only stacks that successfully rebuild get their live
	 * originals discarded; a stack whose NBT can't be recreated leaves its live original in place
	 * (the best available fallback) instead of vanishing.
	 */
	public void restore(ServerLevel level, AABB cube) {
		HolderLookup.Provider provider = level.registryAccess();

		// ---- (1) Pre-build every saved stack from NBT, BEFORE discarding anything. ----
		List<Entity> recreated = new ArrayList<>(saved.size());
		Set<UUID> willReplace = new HashSet<>(); // every UUID of a stack we can actually rebuild
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			for (SavedEntity entry : saved) {
				ValueInput in = TagValueInput.create(reporter, provider, entry.tag);
				// loadEntityRecursive (NOT EntityType.create) rebuilds the WHOLE stack: it reads the nested
				// "Passengers" list and re-attaches every rider. The 3-arg create(ValueInput,…) only builds the
				// root and silently drops all passengers, so a horse/boat/minecart with riders — or any stacked
				// mount — came back rider-less. NOP processor = build-and-link only; we add via
				// tryAddFreshEntityWithPassengers below. A no-passenger entity is unaffected (same as before).
				Entity created = EntityType.loadEntityRecursive(in, level, EntitySpawnReason.LOAD, EntityProcessor.NOP);
				if (created == null) {
					AuthorityDomain.LOGGER.warn(
							"[Authority: Domain] Could not recreate a saved entity stack {}; leaving the live one in place.",
							entry.stackUuids);
					continue;
				}
				recreated.add(created);
				willReplace.addAll(entry.stackUuids);
			}
		}

		// ---- (2) Discard what we are about to replace. ----
		Set<UUID> toRemove = new HashSet<>();
		// (a) Non-player entities sitting in the cube now, EXCEPT a saved-stack original we failed to
		//     rebuild — keep that one rather than delete it with nothing to put back.
		for (Entity e : level.getEntitiesOfClass(Entity.class, cube,
				// Never discard a dragon / arena crystal here — DragonFightSnapshot owns their rewind (and
				// removing a dragon that drifted into the cube would make the fight respawn a replacement).
				e -> !(e instanceof Player) && !DragonFightSnapshot.isFightManaged(e))) {
			UUID uuid = e.getUUID();
			boolean saved = allSavedUuids.contains(uuid);
			// A pre-existing (KNOWN-tagged) entity that was never captured — it sat outside cube+margin at
			// set-time — but has since drifted into the scan region must NOT be destroyed: we have no
			// set-time position to relocate it to, and deleting it would lose a tamed/named pet or villager.
			// Leave it in place. EXCEPT a KNOWN entity that ALSO carries the current spawn tag: that pair
			// marks a mob RE-MATERIALIZED this arm (a conversion — zombie→drowned, slime split — copies the
			// source's tags into a new entity on the spawn path). Its set-time SOURCE is what this snapshot
			// restores, so sparing the product kept both: one duplicate mob per conversion per loop.
			if (!saved && e.entityTags().contains(SpawnJournal.KNOWN_TAG) && !SpawnJournal.isSpawnedThisArm(e)) {
				continue;
			}
			// Same defensive spare for an entity with NO classification tag (it slipped both markKnownLoaded
			// and the spawn-path tagger — e.g. it pre-dates this build's tagging scheme): if it is a
			// tamed/named/persistence-required creature, never delete it on the chance it's a fresh spawn — a
			// lost pet/villager is far worse than a stray un-rewound mob. But an entity PROVABLY spawned
			// this arm (stamped at addFreshEntity) is not spared by becoming persistence-required (it picked
			// up loot) or named/tamed mid-window: it never existed at the anchor, so the rewound moment
			// doesn't contain it (gated by pruneProtectedSpawns, latched at arm).
			if (!saved && !SpawnJournal.sweepableDespiteProtection(e) && SpawnJournal.isProtectedFromSweep(e)) {
				continue;
			}
			if (!saved || willReplace.contains(uuid)) {
				toRemove.add(uuid);
			}
		}
		// (b) Every UUID of a rebuildable stack wherever it drifted — clears the collision that would
		//     otherwise make tryAddFreshEntityWithPassengers a silent no-op.
		toRemove.addAll(willReplace);

		for (UUID id : toRemove) {
			Entity e = level.getEntityInAnyDimension(id);
			if (e != null && !(e instanceof Player) && !e.isRemoved()) {
				// discardWithoutDrops, not discard(): discarding a chest boat / chest minecart we're about to
				// re-add from set-time NBT would otherwise dump its inventory as item entities that survive the
				// loop (they spawn after the spawn-sweep, under the restoring guard, so nothing catches them).
				EntityRemoval.discardWithoutDrops(e);
			}
		}

		// ---- (3) Add the rebuilt stacks whole, preserving UUIDs. ----
		for (Entity root : recreated) {
			if (!level.tryAddFreshEntityWithPassengers(root)) {
				AuthorityDomain.LOGGER.warn(
						"[Authority: Domain] Refused to re-add entity stack {} (UUID still present?)",
						root.getUUID());
				EntityRemoval.discardWithoutDrops(root); // a failed re-add must not scatter the rebuilt container's items
			}
		}
	}

	/**
	 * The Domain's rewind makes your foes forget the life that just ended: clear the target, anger and
	 * navigation of any mob in {@code region} still hunting {@code player}, and kill its momentum so it
	 * stops mid-stride. This catches the foe that lured you to the Domain's edge and killed you there —
	 * a mob that sat just <em>outside</em> the cube when the Matrix was set, so it is neither in the
	 * cube snapshot (never captured) nor in the revive journal (it's alive, not dead). Without this its
	 * mind survives the loop and it keeps chasing a death that no longer happened.
	 *
	 * <p>{@code spared} holds every UUID the loop already restored to its exact set-time state — the
	 * cube snapshot's entities and the revive journal's resurrected kills. Those are NOT pacified: a
	 * neutral mob (iron golem, wolf, zombified piglin) rebuilt from set-time NBT re-locks onto its
	 * angry-at target <em>during load</em> ({@code NeutralMob.readPersistentAngerSaveData} resolves
	 * {@code AngryAt} and calls {@code setTarget} immediately), so by the time this runs it already
	 * shows {@code getTarget() == player}. Pacifying it would erase the very hostility we just faithfully
	 * restored — the foe you anchored mid-fight would forget you on every loop. The cube snapshot owns
	 * those mobs' minds (at their set-time anger AND set-time health); pacify only resets the un-anchored
	 * straggler that no layer restored.
	 */
	public static void pacifyHunters(ServerLevel level, AABB region, ServerPlayer player, Set<UUID> spared) {
		for (Mob mob : level.getEntitiesOfClass(Mob.class, region, Mob::isAlive)) {
			if (mob.getTarget() != player) {
				continue; // only the foes actually locked onto you — leave ambient mobs alone
			}
			if (spared.contains(mob.getUUID())) {
				continue; // restored to its exact set-time state (cube snapshot / revive journal) — keep its anger
			}
			mob.setTarget(null);
			mob.setAggressive(false);
			mob.getNavigation().stop();
			mob.setDeltaMovement(Vec3.ZERO);
			if (mob instanceof NeutralMob neutral) {
				neutral.stopBeingAngry(); // zombified piglin / wolf / bee / enderman: drop persistent anger
			}
			// Heal the foe back to full, like the revive journal does for kills — so a border mob you
			// chipped down loops back at FULL strength to refight, not progressively weaker each redo.
			mob.setHealth(mob.getMaxHealth());
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	public CompoundTag toTag(HolderLookup.Provider provider) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
			out.store("entities", ENTRY_CODEC.listOf(), saved);
			return out.buildResult();
		}
	}

	public static EntitySnapshot fromTag(HolderLookup.Provider provider, CompoundTag tag) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			ValueInput in = TagValueInput.create(reporter, provider, tag);
			List<SavedEntity> saved =
					new ArrayList<>(in.read("entities", ENTRY_CODEC.listOf()).orElse(List.of()));
			Set<UUID> allSavedUuids = new HashSet<>();
			for (SavedEntity entry : saved) {
				allSavedUuids.addAll(entry.stackUuids);
			}
			return new EntitySnapshot(saved, allSavedUuids);
		}
	}
}

package com.authority.domain.world;

import java.util.ArrayList;
import java.util.List;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.mixin.EnderDragonFightAccessor;
import com.authority.domain.util.EntityRemoval;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityProcessor;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;

/**
 * Rewinds the End's boss fight to its set-time state on a loop — the one piece of world state that no
 * other layer touched. The {@link EnderDragonFight} is a
 * {@link net.minecraft.world.level.saveddata.SavedData}: it tracks which dragon is "the" dragon (by
 * {@code dragonUUID}), whether it has been killed, the crystal-respawn ritual, the gateways and the
 * exit portal. None of that rewound, and the dragon entity was rewound like an ordinary cube mob —
 * so the fight desynced, and worse, each time the mod discarded the dragon on a loop the fight lost
 * sight of it and (after 1200 ticks) spawned a fresh full-health replacement: duplicate dragons that
 * piled up across deaths (the bug this layer exists to fix).
 *
 * <p>This layer owns the whole boss ecosystem — the {@link EnderDragon}(s) and the arena's
 * {@link EndCrystal}s — so the generic entity snapshot / revive journal skip them (see
 * {@link #isFightManaged}). On a loop it:
 * <ol>
 *   <li>copies the CODEC-decoded set-time fight state back onto the <em>live</em> fight instance in
 *       place (via {@link EnderDragonFightAccessor}), preserving the boss bar and the
 *       {@code SavedDataStorage} identity, and resets {@code ticksSinceDragonSeen} so the fight
 *       re-adopts the restored dragon (matching {@code dragonUUID}) instead of respawning one;</li>
 *   <li>removes every current dragon (dimension-wide) and every arena crystal, then re-adds exactly
 *       the anchored dragon + crystals from their set-time NBT (original UUIDs, set-time health) —
 *       wiping any duplicates the desync had spawned.</li>
 * </ol>
 * The exit portal, pillars, crystal cages and gateway blocks are ordinary blocks, already covered by
 * the {@link com.authority.domain.journal.BlockJournal}; this layer only handles the fight object and
 * its entities.
 *
 * <p>Like {@link RaidSnapshot}, the {@code rewindDragonFight} gate is latched at {@code /matrix set}
 * and the snapshot is captured even for a non-End anchor (it then just latches "no fight" and its
 * restore is a no-op).
 */
public final class DragonFightSnapshot {
	/**
	 * Horizontal half-extent (blocks) of the arena scan around the fight origin — comfortably past the
	 * outer pillars (~43) and end gateways (~96) so every fight crystal is caught. Dragons are handled
	 * dimension-wide via {@code getDragons()}, so this only has to bound the crystal sweep.
	 */
	private static final int ARENA_RADIUS = 160;

	/** Whether the layer was ON when this Matrix was set — latched, so restore honours the anchor. */
	private final boolean enabled;
	/** Whether an End dragon fight existed at the anchor (meaningless when !enabled). */
	private final boolean hasFight;
	/** The whole {@link EnderDragonFight} encoded at set-time (null when !hasFight or degraded). */
	private final CompoundTag fightTag;
	/** Full NBT of every arena dragon + crystal at set-time (empty when !hasFight). */
	private final List<CompoundTag> entities;
	/** The fight origin, captured from the live fight, so restore can bound the arena without re-reading. */
	private final BlockPos origin;
	/** True when a fight WAS present but couldn't be encoded — the loop then leaves the fight untouched. */
	private final boolean degraded;

	private DragonFightSnapshot(boolean enabled, boolean hasFight, CompoundTag fightTag,
			List<CompoundTag> entities, BlockPos origin, boolean degraded) {
		this.enabled = enabled;
		this.hasFight = hasFight;
		this.fightTag = fightTag;
		this.entities = entities;
		this.origin = origin;
		this.degraded = degraded;
	}

	/** Whether the layer was ON when this Matrix was set AND a fight was actually captured (drives diagnose). */
	public boolean active() {
		return enabled && hasFight && !degraded;
	}

	/** Whether the anchored fight failed to encode at set-time (a loop will leave it untouched). */
	public boolean degraded() {
		return enabled && degraded;
	}

	/**
	 * True for entities the dragon-fight layer owns exclusively, so the generic entity snapshot / revive
	 * journal never capture, discard or resurrect them (that would race this layer and re-introduce the
	 * duplicate-dragon desync). An {@link EnderDragon} is always fight-managed; an {@link EndCrystal}
	 * only in the End, so a crystal placed elsewhere (a respawn-anchor-style bomb) still rewinds normally.
	 */
	public static boolean isFightManaged(Entity entity) {
		if (entity instanceof EnderDragon) {
			return true;
		}
		return entity instanceof EndCrystal && entity.level().dimension().equals(Level.END);
	}

	/** The arena scan box around the fight origin. */
	private static AABB arenaBox(BlockPos origin) {
		return new AABB(
				origin.getX() - ARENA_RADIUS, origin.getY() - 128, origin.getZ() - ARENA_RADIUS,
				origin.getX() + ARENA_RADIUS, origin.getY() + 256, origin.getZ() + ARENA_RADIUS);
	}

	/**
	 * Snapshot the anchor dimension's dragon fight (or latch that there is none). Never returns null.
	 * With {@code enabled} false (rewindDragonFight off at set) it only latches that the layer was off.
	 */
	public static DragonFightSnapshot capture(ServerLevel level, boolean enabled) {
		if (!enabled || !level.dimension().equals(Level.END)) {
			return new DragonFightSnapshot(enabled, false, null, List.of(), null, false);
		}
		EnderDragonFight fight = level.getDragonFight();
		if (fight == null) {
			return new DragonFightSnapshot(true, false, null, List.of(), null, false);
		}
		Tag encoded = EnderDragonFight.CODEC.encodeStart(NbtOps.INSTANCE, fight).resultOrPartial().orElse(null);
		if (!(encoded instanceof CompoundTag fightTag)) {
			AuthorityDomain.LOGGER.warn(
					"[Authority: Domain] Could not encode the dragon fight at the anchor; a loop will leave it untouched.");
			return new DragonFightSnapshot(true, false, null, List.of(), null, true);
		}
		BlockPos origin = ((EnderDragonFightAccessor) fight).authoritydomain$getOrigin();
		List<CompoundTag> ents = new ArrayList<>();
		if (origin != null) {
			try (ProblemReporter.ScopedCollector reporter =
					new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
				for (Entity e : level.getEntitiesOfClass(Entity.class, arenaBox(origin),
						DragonFightSnapshot::isFightManaged)) {
					if (e.isRemoved()) {
						continue;
					}
					TagValueOutput out = TagValueOutput.createWithContext(reporter, level.registryAccess());
					if (e.save(out)) {
						ents.add(out.buildResult());
					}
				}
			}
		}
		return new DragonFightSnapshot(true, true, fightTag, ents, origin, false);
	}

	/**
	 * Rewind the End's boss fight to its set-time state. Must run in the entity phase (under the spawn
	 * journal's restore guard) so the re-added dragon/crystals aren't tagged as spawned-this-arm.
	 */
	public void restore(ServerLevel level) {
		if (!enabled || !hasFight || fightTag == null) {
			return; // layer off, no fight at the anchor, or encode failed — leave the live fight untouched
		}
		EnderDragonFight live = level.getDragonFight();
		if (live == null) {
			return; // not the End (or no fight object) — nothing to restore into
		}

		// (1) Copy the set-time persistent state back onto the LIVE fight instance, in place — so the
		//     boss bar and SavedDataStorage identity are preserved. A decode failure is non-fatal: the
		//     entity rebuild below still de-duplicates the dragons.
		EnderDragonFight decoded = EnderDragonFight.CODEC.parse(NbtOps.INSTANCE, fightTag).result().orElse(null);
		if (decoded != null) {
			copyFightState(decoded, live);
		} else {
			AuthorityDomain.LOGGER.warn(
					"[Authority: Domain] Saved dragon-fight state was unreadable; de-duplicating the dragon only.");
		}

		BlockPos arenaOrigin = origin != null
				? origin
				: ((EnderDragonFightAccessor) live).authoritydomain$getOrigin();
		if (arenaOrigin == null) {
			return; // can't bound the arena; the state copy above already prevented the auto-respawn
		}
		AABB arena = arenaBox(arenaOrigin);

		// (2) Pre-build the anchored dragon + crystals BEFORE discarding anything, so a rebuild failure
		//     doesn't leave the arena empty.
		List<Entity> rebuilt = new ArrayList<>(entities.size());
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			for (CompoundTag tag : entities) {
				Entity created = EntityType.loadEntityRecursive(
						TagValueInput.create(reporter, level.registryAccess(), tag),
						level, EntitySpawnReason.LOAD, EntityProcessor.NOP);
				if (created != null) {
					rebuilt.add(created);
				}
			}
		}

		// (3) Remove every current dragon (wherever it drifted) and every arena crystal — this is what
		//     wipes the duplicate dragons the desync had spawned — then re-add the anchored set.
		for (EnderDragon dragon : new ArrayList<EnderDragon>(level.getDragons())) {
			EntityRemoval.discardWithoutDrops(dragon);
		}
		for (EndCrystal crystal : level.getEntitiesOfClass(EndCrystal.class, arena, c -> !c.isRemoved())) {
			EntityRemoval.discardWithoutDrops(crystal);
		}
		for (Entity e : rebuilt) {
			// Clear any lingering entity holding this UUID so tryAddFreshEntityWithPassengers isn't a no-op.
			Entity dup = level.getEntityInAnyDimension(e.getUUID());
			if (dup != null && !dup.isRemoved()) {
				EntityRemoval.discardWithoutDrops(dup);
			}
			if (!level.tryAddFreshEntityWithPassengers(e)) {
				AuthorityDomain.LOGGER.warn(
						"[Authority: Domain] Refused to re-add dragon-fight entity {} (UUID still present?)", e.getUUID());
				EntityRemoval.discardWithoutDrops(e);
			}
		}
	}

	/** Copy the persistent fight fields from a CODEC-decoded set-time instance onto the live one. */
	private static void copyFightState(EnderDragonFight from, EnderDragonFight to) {
		EnderDragonFightAccessor s = (EnderDragonFightAccessor) from;
		EnderDragonFightAccessor d = (EnderDragonFightAccessor) to;
		d.authoritydomain$setDragonKilled(s.authoritydomain$getDragonKilled());
		d.authoritydomain$setHasPreviouslyKilledDragon(s.authoritydomain$getHasPreviouslyKilledDragon());
		d.authoritydomain$setNeedsStateScanning(s.authoritydomain$getNeedsStateScanning());
		d.authoritydomain$setDragonUUID(s.authoritydomain$getDragonUUID());
		d.authoritydomain$setExitPortalLocation(s.authoritydomain$getExitPortalLocation());
		d.authoritydomain$setRespawnStage(s.authoritydomain$getRespawnStage());
		d.authoritydomain$setRespawnTime(s.authoritydomain$getRespawnTime());
		d.authoritydomain$setRespawnCrystals(s.authoritydomain$getRespawnCrystals());
		List<Integer> gateways = d.authoritydomain$getGateways();
		gateways.clear();
		gateways.addAll(s.authoritydomain$getGateways());
		// Reset the transient counters: with dragonUUID pointed back at the restored dragon, a 0 "seen"
		// counter makes the fight re-adopt it next tick instead of counting toward the 1200-tick auto-spawn.
		d.authoritydomain$setTicksSinceDragonSeen(0);
		d.authoritydomain$setAliveCrystals(0); // recomputed within 100 ticks by updateCrystalCount
		to.setDirty();
	}

	// ---- persistence ----------------------------------------------------------------------

	public CompoundTag toTag(HolderLookup.Provider provider) {
		// Always writes its own keys (never an empty tag) so the snapshot — including a latched-OFF or
		// no-fight one — survives the bindStore empty-tag-means-absent convention across a relog.
		CompoundTag tag = new CompoundTag();
		tag.putBoolean("enabled", enabled);
		tag.putBoolean("hasFight", hasFight);
		tag.putBoolean("degraded", degraded);
		if (hasFight && fightTag != null) {
			tag.put("fight", fightTag.copy());
			if (origin != null) {
				tag.putInt("ox", origin.getX());
				tag.putInt("oy", origin.getY());
				tag.putInt("oz", origin.getZ());
			}
			ListTag list = new ListTag();
			for (CompoundTag e : entities) {
				list.add(e.copy());
			}
			tag.put("entities", list);
		}
		return tag;
	}

	public static DragonFightSnapshot fromTag(HolderLookup.Provider provider, CompoundTag tag) {
		boolean enabled = tag.getBooleanOr("enabled", true);
		boolean degraded = tag.getBooleanOr("degraded", false);
		if (!enabled || !tag.getBooleanOr("hasFight", false)) {
			return new DragonFightSnapshot(enabled, false, null, List.of(), null, degraded);
		}
		CompoundTag fight = tag.getCompoundOrEmpty("fight");
		if (fight.isEmpty()) {
			return new DragonFightSnapshot(true, false, null, List.of(), null, true);
		}
		BlockPos origin = tag.contains("ox")
				? new BlockPos(tag.getIntOr("ox", 0), tag.getIntOr("oy", 0), tag.getIntOr("oz", 0))
				: null;
		List<CompoundTag> ents = new ArrayList<>();
		for (Tag e : tag.getListOrEmpty("entities")) {
			if (e instanceof CompoundTag c) {
				ents.add(c.copy());
			}
		}
		return new DragonFightSnapshot(true, true, fight.copy(), ents, origin, false);
	}
}

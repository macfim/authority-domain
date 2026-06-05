package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;

/**
 * Snapshot of every block-entity's CONTENTS inside the Domain cube (chests, barrels, furnaces,
 * brewing stands, hoppers, dispensers, shulker boxes, signs, …) so a loop also rewinds anything you
 * <em>looted or used</em> — not just blocks you placed or broke.
 *
 * <p>This closes a gap the {@link com.authority.domain.journal.BlockJournal} can't: that journal only
 * records a position when the block itself changes (via {@code Level.setBlock}). Opening a chest and
 * taking its items, or smelting in a furnace, changes the container's NBT <em>without</em> a block
 * change, so the journal never sees it. Here we snapshot the full block-entity NBT of every container
 * present when the Matrix is set, and write it back on each loop.
 *
 * <p>Captured in the anchor dimension's cube only (symmetric with {@link EntitySnapshot}). Restored
 * AFTER the block journal, so the host block already exists; a per-position type guard refuses to
 * load our NBT into a different block-entity than the one we captured.
 */
public final class ContainerSnapshot {

	/** One captured block-entity: its position and full (registry-aware) NBT, incl. the "id" type tag. */
	private record Saved(BlockPos pos, CompoundTag nbt) {
		static final Codec<Saved> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				BlockPos.CODEC.fieldOf("pos").forGetter(Saved::pos),
				CompoundTag.CODEC.fieldOf("nbt").forGetter(Saved::nbt))
				.apply(instance, Saved::new));
	}

	private final List<Saved> saved;

	private ContainerSnapshot(List<Saved> saved) {
		this.saved = saved;
	}

	/** How many block-entities were captured (only those in chunks loaded at set-time). For /matrix diagnose. */
	public int size() {
		return saved.size();
	}

	/** Capture the NBT of every block-entity whose position lies within the Domain cube. */
	public static ContainerSnapshot capture(ServerLevel level, BlockPos center, int radius) {
		HolderLookup.Provider provider = level.registryAccess();
		int cx = center.getX();
		int cy = center.getY();
		int cz = center.getZ();
		int minChunkX = (cx - radius) >> 4;
		int maxChunkX = (cx + radius) >> 4;
		int minChunkZ = (cz - radius) >> 4;
		int maxChunkZ = (cz + radius) >> 4;

		List<Saved> saved = new ArrayList<>();
		for (int chx = minChunkX; chx <= maxChunkX; chx++) {
			for (int chz = minChunkZ; chz <= maxChunkZ; chz++) {
				// getChunkNow never forces generation/loading — chunks around the player are loaded.
				LevelChunk chunk = level.getChunkSource().getChunkNow(chx, chz);
				if (chunk == null) {
					continue;
				}
				for (Map.Entry<BlockPos, BlockEntity> e : chunk.getBlockEntities().entrySet()) {
					BlockPos pos = e.getKey();
					if (Math.abs(pos.getX() - cx) > radius
							|| Math.abs(pos.getY() - cy) > radius
							|| Math.abs(pos.getZ() - cz) > radius) {
						continue; // outside the inclusive cube
					}
					saved.add(new Saved(pos.immutable(), e.getValue().saveWithFullMetadata(provider)));
				}
			}
		}
		return new ContainerSnapshot(saved);
	}

	/** Restore every captured block-entity's contents (only where the same kind of block-entity remains). */
	public void restore(ServerLevel level) {
		if (saved.isEmpty()) {
			return;
		}
		HolderLookup.Provider provider = level.registryAccess();
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			for (Saved s : saved) {
				BlockPos pos = s.pos();
				if (!level.isLoaded(pos)) {
					continue;
				}
				BlockEntity be = level.getBlockEntity(pos);
				if (be == null) {
					continue; // no block-entity here now (block journal restored a plain block) — skip
				}
				// Type guard: only reload if it's still the same KIND of block-entity we captured, so we never
				// pour a chest's NBT into a furnace the block journal restored at this position. Compare the
				// registry id of the live type directly instead of fully re-serializing the live block-entity
				// (a 27-slot chest, a shulker's contents, …) just to read one "id" string.
				Identifier liveId = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
				if (liveId == null || !liveId.toString().equals(s.nbt().getStringOr("id", ""))) {
					continue;
				}
				be.loadWithComponents(TagValueInput.create(reporter, provider, s.nbt()));
				be.setChanged();
				// setChanged only marks the chunk disk-dirty; push the block-entity payload to clients too,
				// so reverted container/sign/lectern visuals don't render stale until the chunk reloads.
				level.getChunkSource().blockChanged(pos);
				// Re-evaluate adjacent comparators reading this container's fill level — loadWithComponents
				// replaces contents wholesale and bypasses the per-slot path that normally fires this, so
				// without it a comparator keeps emitting its looted-era signal until some unrelated update.
				if (DomainConfig.get().rewindComparatorUpdates) {
					level.updateNeighbourForOutputSignal(pos, level.getBlockState(pos).getBlock());
				}
			}
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	public CompoundTag toTag(HolderLookup.Provider provider) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
			out.store("containers", Saved.CODEC.listOf(), saved);
			return out.buildResult();
		}
	}

	public static ContainerSnapshot fromTag(HolderLookup.Provider provider, CompoundTag tag) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			ValueInput in = TagValueInput.create(reporter, provider, tag);
			List<Saved> saved =
					new ArrayList<>(in.read("containers", Saved.CODEC.listOf()).orElse(List.of()));
			return new ContainerSnapshot(saved);
		}
	}
}

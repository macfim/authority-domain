package com.authority.domain.snapshot;

import java.util.HashMap;
import java.util.Map;

import com.authority.domain.AuthorityDomain;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.TagValueInput;

/**
 * Snapshot of every block entity's contents in the Domain cube (chests, furnaces, hoppers,
 * signs, ...), so container CONTENTS rewind on each loop.
 *
 * <p>Must be restored AFTER {@link BlockSnapshot} (which re-creates the correct, empty block
 * entity of the right type) and BEFORE the player. Pairs {@code saveWithFullMetadata} with
 * {@code loadWithComponents} so data components (custom names, locks, loot tables) round-trip.
 */
public final class BlockEntitySnapshot {
	private final Map<BlockPos, CompoundTag> contents;

	private BlockEntitySnapshot(Map<BlockPos, CompoundTag> contents) {
		this.contents = contents;
	}

	/** Capture the NBT of every block entity whose position lies inside the clamped cube. */
	public static BlockEntitySnapshot capture(ServerLevel level, BlockPos center, int radius) {
		int minX = center.getX() - radius;
		int maxX = center.getX() + radius;
		int minZ = center.getZ() - radius;
		int maxZ = center.getZ() + radius;
		int minY = Math.max(level.getMinY(), center.getY() - radius);
		int maxY = Math.min(level.getMaxY(), center.getY() + radius);

		HolderLookup.Provider provider = level.registryAccess();
		Map<BlockPos, CompoundTag> out = new HashMap<>();

		// Only walk chunks that overlap the cube, and read their already-loaded block entities.
		for (int cx = Math.floorDiv(minX, 16); cx <= Math.floorDiv(maxX, 16); cx++) {
			for (int cz = Math.floorDiv(minZ, 16); cz <= Math.floorDiv(maxZ, 16); cz++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
				if (chunk == null) {
					continue;
				}
				for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
					BlockPos pos = entry.getKey();
					if (pos.getX() < minX || pos.getX() > maxX || pos.getZ() < minZ || pos.getZ() > maxZ
							|| pos.getY() < minY || pos.getY() > maxY) {
						continue;
					}
					out.put(pos.immutable(), entry.getValue().saveWithFullMetadata(provider));
				}
			}
		}
		return new BlockEntitySnapshot(out);
	}

	/** Refill each captured block entity. Call AFTER BlockSnapshot.restore has set the states. */
	public void restore(ServerLevel level) {
		if (contents.isEmpty()) {
			return;
		}
		HolderLookup.Provider provider = level.registryAccess();
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			for (Map.Entry<BlockPos, CompoundTag> entry : contents.entrySet()) {
				BlockPos pos = entry.getKey();
				if (!level.isLoaded(pos)) {
					continue;
				}
				BlockEntity be = level.getBlockEntity(pos);
				if (be == null) {
					// The block at this position is no longer a block entity; state is already
					// restored by BlockSnapshot, so nothing to refill.
					continue;
				}
				be.loadWithComponents(TagValueInput.create(reporter, provider, entry.getValue()));
				be.setChanged();
			}
		}
	}
}

package com.authority.domain.snapshot;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Snapshot of every block state in the Domain cube, so terrain the player changes after the
 * Matrix (mined, placed, exploded) reverts on each loop.
 *
 * <p>This restores block STATES only — container CONTENTS (block entities) and mobs/items are
 * handled by later layers. Storing interned {@link BlockState} references is cheap (~1 pointer
 * per block), and on restore only blocks that actually changed are re-set.
 */
public final class BlockSnapshot {
	/** Re-set blocks without neighbour cascades, drops, or block-entity side effects — but still notify clients. */
	private static final int RESTORE_FLAGS =
			Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS
					| Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

	private final int minX;
	private final int minY;
	private final int minZ;
	private final int sizeX;
	private final int sizeY;
	private final int sizeZ;
	private final BlockState[] states;

	private BlockSnapshot(int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ,
			BlockState[] states) {
		this.minX = minX;
		this.minY = minY;
		this.minZ = minZ;
		this.sizeX = sizeX;
		this.sizeY = sizeY;
		this.sizeZ = sizeZ;
		this.states = states;
	}

	/** Capture the cube of block states centred on {@code center}, clamped to world height. */
	public static BlockSnapshot capture(ServerLevel level, BlockPos center, int radius) {
		int minX = center.getX() - radius;
		int minZ = center.getZ() - radius;
		int minY = Math.max(level.getMinY(), center.getY() - radius);
		int maxY = Math.min(level.getMaxY(), center.getY() + radius);
		int sizeX = radius * 2 + 1;
		int sizeZ = radius * 2 + 1;
		int sizeY = maxY - minY + 1;

		BlockState[] states = new BlockState[sizeX * sizeY * sizeZ];
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int i = 0;
		for (int dx = 0; dx < sizeX; dx++) {
			for (int dy = 0; dy < sizeY; dy++) {
				for (int dz = 0; dz < sizeZ; dz++) {
					pos.set(minX + dx, minY + dy, minZ + dz);
					states[i++] = level.getBlockState(pos);
				}
			}
		}
		return new BlockSnapshot(minX, minY, minZ, sizeX, sizeY, sizeZ, states);
	}

	/** Restore any block in the cube that has changed since the snapshot was taken. */
	public void restore(ServerLevel level) {
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int i = 0;
		for (int dx = 0; dx < sizeX; dx++) {
			for (int dy = 0; dy < sizeY; dy++) {
				for (int dz = 0; dz < sizeZ; dz++) {
					BlockState target = states[i++];
					pos.set(minX + dx, minY + dy, minZ + dz);
					if (!level.getBlockState(pos).equals(target)) {
						level.setBlock(pos, target, RESTORE_FLAGS);
					}
				}
			}
		}
	}
}

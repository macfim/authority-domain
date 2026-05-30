package com.authority.domain.snapshot;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;

/**
 * Stores each player's active Matrix and performs the loop-back on death.
 *
 * <p>v0 restores player health, position and facing. The Domain radius mirrors Aldebaran's
 * Authority being a bounded territory rather than the whole world.
 */
public final class SnapshotManager {
	/** Default Domain radius in blocks (cube half-extent around the Matrix). */
	public static final int DEFAULT_RADIUS = 24;

	private final Map<UUID, PlayerSnapshot> snapshots = new HashMap<>();
	private final Map<UUID, BlockSnapshot> blocks = new HashMap<>();
	private final Map<UUID, BlockEntitySnapshot> blockEntities = new HashMap<>();
	private final Map<UUID, EntitySnapshot> entities = new HashMap<>();

	/** Anchor the Matrix: snapshot the player AND the whole Domain (blocks, container contents, entities). */
	public void capture(ServerPlayer player) {
		UUID id = player.getUUID();
		ServerLevel level = player.level();
		BlockPos center = player.blockPosition();
		snapshots.put(id, PlayerSnapshot.capture(player, DEFAULT_RADIUS));
		blocks.put(id, BlockSnapshot.capture(level, center, DEFAULT_RADIUS));
		blockEntities.put(id, BlockEntitySnapshot.capture(level, center, DEFAULT_RADIUS));
		entities.put(id, EntitySnapshot.capture(level, domainCube(center, DEFAULT_RADIUS)));
	}

	public void clear(ServerPlayer player) {
		UUID id = player.getUUID();
		snapshots.remove(id);
		blocks.remove(id);
		blockEntities.remove(id);
		entities.remove(id);
	}

	/**
	 * The Domain cube as an AABB, expanded by 1 on the max corner so it spans the full inclusive
	 * (2*radius+1)^3 block volume that BlockSnapshot captures. Derived from the Matrix anchor so
	 * capture and restore always use the exact same volume.
	 */
	private static AABB domainCube(BlockPos center, int radius) {
		return new AABB(
				center.getX() - radius, center.getY() - radius, center.getZ() - radius,
				center.getX() + radius + 1, center.getY() + radius + 1, center.getZ() + radius + 1);
	}

	public boolean hasMatrix(ServerPlayer player) {
		return snapshots.containsKey(player.getUUID());
	}

	/** True when the player has a Matrix AND is currently inside its Domain (so death loops). */
	public boolean shouldLoop(ServerPlayer player) {
		PlayerSnapshot snap = snapshots.get(player.getUUID());
		return snap != null && isInsideDomain(player, snap);
	}

	/** Whether the player is within the Domain cube of this snapshot, in the same dimension. */
	private boolean isInsideDomain(ServerPlayer player, PlayerSnapshot snap) {
		if (!player.level().dimension().equals(snap.dimension)) {
			return false;
		}
		return Math.abs(player.getX() - snap.x) <= snap.radius
				&& Math.abs(player.getY() - snap.y) <= snap.radius
				&& Math.abs(player.getZ() - snap.z) <= snap.radius;
	}

	/**
	 * Called every server tick: if the player strays beyond their Domain it collapses and the
	 * Matrix is cleared — mirroring how Al's Domain is undone when he strays too far from it.
	 */
	public void tickBoundary(ServerPlayer player) {
		PlayerSnapshot snap = snapshots.get(player.getUUID());
		if (snap == null) {
			return;
		}
		if (!isInsideDomain(player, snap)) {
			clear(player);
			player.sendSystemMessage(Component.literal(
					"§cYou have strayed beyond the Domain. §7The Matrix collapses."));
		}
	}

	/**
	 * A death that was not looped (the player was outside the Domain). The Authority could not
	 * reach them, so the Matrix collapses with them.
	 */
	public void onRealDeath(ServerPlayer player) {
		if (snapshots.containsKey(player.getUUID())) {
			clear(player);
			player.sendSystemMessage(Component.literal(
					"§4Your Domain collapses — you have died beyond its reach."));
		}
	}

	/**
	 * Loop back to the Matrix in strict order — blocks, then container contents, then entities,
	 * then the player last (so the player is never among the rebuilt entities).
	 */
	public void restore(ServerPlayer player) {
		UUID id = player.getUUID();
		PlayerSnapshot snap = snapshots.get(id);
		if (snap == null) {
			return;
		}
		ServerLevel level = player.level();

		BlockSnapshot block = blocks.get(id);
		if (block != null) {
			block.restore(level);
		}
		BlockEntitySnapshot blockEntity = blockEntities.get(id);
		if (blockEntity != null) {
			blockEntity.restore(level);
		}
		EntitySnapshot entity = entities.get(id);
		if (entity != null) {
			// Derive the cube from the stored Matrix anchor, not the player's death position.
			entity.restore(level, domainCube(BlockPos.containing(snap.x, snap.y, snap.z), snap.radius));
		}
		snap.restore(player);
	}

	public String status(ServerPlayer player) {
		PlayerSnapshot snap = snapshots.get(player.getUUID());
		if (snap == null) {
			return "§7No Matrix set. Use §f/matrix set§7 to anchor your Domain.";
		}
		return String.format(
				"§dMatrix §7at [%.0f, %.0f, %.0f] in %s, Domain radius %d.",
				snap.x, snap.y, snap.z, snap.dimension.identifier(), snap.radius);
	}
}

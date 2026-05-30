package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.journal.BlockJournal;
import com.authority.domain.persist.MatrixStore;
import com.authority.domain.world.WorldStateSnapshot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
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
	/**
	 * Default Domain radius in blocks — the leash half-extent (how far you can stray from the
	 * Matrix before it collapses) and the area mobs/items rewind within. Blocks rewind unbounded
	 * via the journal, so this only limits roaming + the entity area. Tunable with /matrix radius.
	 */
	public static final int DEFAULT_RADIUS = 48;

	/** Current configurable Domain radius; applies to the next /matrix set. */
	private int radius = DEFAULT_RADIUS;

	private final Map<UUID, PlayerSnapshot> snapshots = new HashMap<>();
	private final Map<UUID, EntitySnapshot> entities = new HashMap<>();
	private final Map<UUID, WorldStateSnapshot> worldState = new HashMap<>();
	/** How many times each Matrix has looped back (deaths returned), shown so you needn't count. */
	private final Map<UUID, Integer> loops = new HashMap<>();
	/** Players whose death was vetoed this tick; their loop restore runs at end-of-tick. */
	private final Set<UUID> pendingLoop = new HashSet<>();

	/** Disk-backed persistence, bound on server start; null until then. */
	private MatrixStore store;
	private int flushTicks;

	/** Anchor the Matrix: snapshot the player + entities + time/weather, and ARM the block journal. */
	public void capture(ServerPlayer player) {
		UUID id = player.getUUID();
		ServerLevel level = player.level();
		snapshots.put(id, PlayerSnapshot.capture(player, radius));
		entities.put(id, EntitySnapshot.capture(level, domainCube(player.blockPosition(), radius)));
		worldState.put(id, WorldStateSnapshot.capture(level));
		loops.put(id, 0); // a fresh anchor starts a fresh loop count
		// Single-player has one Matrix; drop any stale entries left by old (different-UUID) sessions.
		MinecraftServer server = level.getServer();
		if (server != null && server.isSingleplayer() && !server.isPublished()) {
			retainOnly(id);
		}
		// Begin journaling every block change in this dimension until the loop or /matrix clear.
		BlockJournal.arm(level.dimension());
		flush(level.registryAccess());
	}

	/** Single-player: collapse all per-player maps down to just this one Matrix. */
	private void retainOnly(UUID keep) {
		Set<UUID> only = Set.of(keep);
		snapshots.keySet().retainAll(only);
		entities.keySet().retainAll(only);
		worldState.keySet().retainAll(only);
		loops.keySet().retainAll(only);
		pendingLoop.retainAll(only);
	}

	public void clear(ServerPlayer player) {
		UUID id = player.getUUID();
		snapshots.remove(id);
		entities.remove(id);
		worldState.remove(id);
		loops.remove(id);
		pendingLoop.remove(id);
		BlockJournal.disarm();
		flush(player.level().registryAccess());
	}

	/** Mark that this player's loop is scheduled to run at end-of-tick (the death was vetoed). */
	public void markPendingLoop(ServerPlayer player) {
		pendingLoop.add(player.getUUID());
	}

	/** Returns true (and clears the flag) if a loop restore is scheduled for this player. */
	public boolean consumePendingLoop(ServerPlayer player) {
		return pendingLoop.remove(player.getUUID());
	}

	public int getRadius() {
		return radius;
	}

	/** Set the Domain radius (clamped 8..256), used for the next /matrix set. */
	public void setRadius(int blocks) {
		this.radius = Math.max(8, Math.min(256, blocks));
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
	 * Loop back to the Matrix in strict order — world blocks + container contents (journal), then
	 * entities, then time/weather, then the player last (so the player is never among rebuilt entities).
	 */
	public void restore(ServerPlayer player) {
		UUID id = player.getUUID();
		PlayerSnapshot snap = snapshots.get(id);
		if (snap == null) {
			return;
		}
		ServerLevel level = player.level();

		// Undo every journaled block/container change in the Matrix's dimension, anywhere.
		BlockJournal.restore(level);
		EntitySnapshot entity = entities.get(id);
		if (entity != null) {
			// Derive the cube from the stored Matrix anchor, not the player's death position.
			entity.restore(level, domainCube(BlockPos.containing(snap.x, snap.y, snap.z), snap.radius));
		}
		WorldStateSnapshot world = worldState.get(id);
		if (world != null) {
			world.restore(level);
		}
		snap.restore(player);

		// Quietly tally this return — no popup. The count is shown only on demand via /matrix status.
		loops.merge(id, 1, Integer::sum);
	}

	public String status(ServerPlayer player) {
		PlayerSnapshot snap = snapshots.get(player.getUUID());
		if (snap == null) {
			return "§7No Matrix set. Use §f/matrix set§7 to anchor your Domain.";
		}
		int looped = loops.getOrDefault(player.getUUID(), 0);
		return String.format(
				"§dMatrix §7at [%.0f, %.0f, %.0f] in %s, Domain radius %d. §f%d§7 loop%s so far.",
				snap.x, snap.y, snap.z, snap.dimension.identifier(), snap.radius,
				looped, looped == 1 ? "" : "s");
	}

	/**
	 * Single-player robustness for "the Matrix should stay even if I quit the game and come back."
	 *
	 * <p>The Matrix is saved in the <em>world's</em> data, but it is keyed by the player's UUID — and
	 * a UUID is not guaranteed stable across a full game restart. The dev client logs in as a random
	 * {@code Player###} each launch, and an offline/renamed account changes too; either way the saved
	 * Matrix would be "orphaned" (its owner no longer matches anyone who logs in). Within one game
	 * session the in-memory maps survive, which is why Save&amp;Quit→re-enter worked but a full
	 * restart did not.
	 *
	 * <p>Single-player has exactly one human, so on join we adopt any orphaned saved Matrix for the
	 * connecting player — making the Matrix effectively belong to the world, as it should.
	 */
	public void onPlayerJoin(MinecraftServer server, ServerPlayer player) {
		UUID id = player.getUUID();
		if (snapshots.containsKey(id) || snapshots.isEmpty()) {
			return; // already this player's, or nothing saved to adopt
		}
		if (!server.isSingleplayer() || server.isPublished()) {
			return; // only auto-adopt in true single-player (never steal a Matrix on a LAN/multiplayer world)
		}
		UUID orphan = snapshots.keySet().iterator().next();
		rekey(orphan, id);
		AuthorityDomain.LOGGER.info(
				"[Authority: Domain] Re-bound a saved Matrix to the current player (UUID changed across relaunch): {} -> {}.",
				orphan, id);
		flush(server.registryAccess());
	}

	/** Move every per-player Matrix entry from one UUID to another (used when adopting an orphan). */
	private void rekey(UUID from, UUID to) {
		if (from.equals(to)) {
			return;
		}
		moveEntry(snapshots, from, to);
		moveEntry(entities, from, to);
		moveEntry(worldState, from, to);
		moveEntry(loops, from, to);
		if (pendingLoop.remove(from)) {
			pendingLoop.add(to);
		}
	}

	private static <V> void moveEntry(Map<UUID, V> map, UUID from, UUID to) {
		V value = map.remove(from);
		if (value != null) {
			map.put(to, value);
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	/** Bind the disk store on server start and repopulate any saved Matrix. */
	public void bindStore(MatrixStore store, HolderLookup.Provider provider) {
		this.store = store;
		for (MatrixStore.MatrixData md : store.matrices()) {
			try {
				UUID id = md.owner();
				snapshots.put(id, PlayerSnapshot.fromTag(provider, md.player()));
				entities.put(id, EntitySnapshot.fromTag(provider, md.entities()));
				worldState.put(id, WorldStateSnapshot.fromTag(provider, md.world()));
				loops.put(id, md.loops());
				BlockJournal.loadFrom(provider, md.journal());
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error(
						"[Authority: Domain] Could not load a saved Matrix (incompatible data?); dropping it.", ex);
			}
		}
	}

	/** Serialize the current Matrix state into the store; Minecraft persists it on save/quit. */
	public void flush(HolderLookup.Provider provider) {
		if (store == null) {
			return;
		}
		List<MatrixStore.MatrixData> list = new ArrayList<>();
		CompoundTag journalTag = BlockJournal.toTag(provider);
		for (Map.Entry<UUID, PlayerSnapshot> e : snapshots.entrySet()) {
			UUID id = e.getKey();
			EntitySnapshot ent = entities.get(id);
			WorldStateSnapshot world = worldState.get(id);
			list.add(new MatrixStore.MatrixData(
					id,
					e.getValue().toTag(provider),
					ent != null ? ent.toTag(provider) : new CompoundTag(),
					world != null ? world.toTag(provider) : new CompoundTag(),
					journalTag,
					loops.getOrDefault(id, 0)));
		}
		store.set(list);
	}

	/** Periodic flush (~every 30s while a Matrix is active) for crash/quit safety. */
	public void tickPersistence(MinecraftServer server) {
		if (store == null || snapshots.isEmpty()) {
			return;
		}
		if (++flushTicks >= 600) {
			flushTicks = 0;
			flush(server.registryAccess());
		}
	}
}

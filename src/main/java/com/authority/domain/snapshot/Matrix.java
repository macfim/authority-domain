package com.authority.domain.snapshot;

import java.util.ArrayDeque;
import java.util.Deque;

import com.authority.domain.world.WorldStateSnapshot;

import net.minecraft.network.chat.Component;

/**
 * All per-player state for a single armed Matrix, gathered into one object so the manager keeps a
 * single {@code Map<UUID, Matrix>} instead of many parallel maps. Adding a new piece of per-Matrix
 * state is a field here, not an edit across capture/clear/restore/flush/rekey.
 *
 * <p>The accumulating mental {@code burden} deliberately does NOT live here — it outlives the Matrix
 * (only real time eases it), so {@code SnapshotManager} keeps it in its own player-keyed map.
 */
final class Matrix {
	/** The snapshot layers. {@code player} is always present; the rest are null when their config is off. */
	PlayerSnapshot player;
	EntitySnapshot entities;
	ContainerSnapshot containers;
	WorldStateSnapshot world;
	AdvancementSnapshot advancements;

	/** How many times this Matrix has looped back since it was anchored. */
	int loops;

	/**
	 * Per-Matrix nonce for the spawn-prune journal's tags (see {@code SpawnJournal}). Persisted so the same
	 * Matrix re-arms with the same nonce across a relog (its spawn tags stay recognizable), while a fresh
	 * {@code /matrix set} gets a new one (a prior Matrix's leaked tags become inert).
	 */
	long armId;

	/** Last death cause, kept for the loop-memory log. Null until a death. */
	Component lastDeath;

	/** Remaining ticks to render the full Domain outline for (set by /matrix show). */
	int showTicks;

	/** True between the death veto and the end-of-tick restore that consumes it. */
	boolean pendingLoop;

	/** Recent loops, newest last — the player's "memory" surfaced by /matrix history. */
	final Deque<LoopRecord> history = new ArrayDeque<>();

	Matrix(PlayerSnapshot player) {
		this.player = player;
	}
}

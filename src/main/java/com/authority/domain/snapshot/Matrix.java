package com.authority.domain.snapshot;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;

import com.authority.domain.world.DragonFightSnapshot;
import com.authority.domain.world.RaidSnapshot;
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
	/**
	 * The snapshot layers. {@code player} is always present; the others are null when their config was
	 * off at capture — EXCEPT {@code raids}, which is always captured on a fresh set (it latches its own
	 * config gate internally) and is null only for a Matrix loaded from a save that pre-dates the layer
	 * or whose saved raid layer was dropped as corrupt.
	 */
	PlayerSnapshot player;
	EntitySnapshot entities;
	ContainerSnapshot containers;
	WorldStateSnapshot world;
	AdvancementSnapshot advancements;
	RaidSnapshot raids;
	/**
	 * The End boss fight, rewound to its set-time state on a loop. Like {@link #raids} it is always
	 * captured on a fresh set (it latches its own config gate + "is this even the End" internally) and
	 * is null only for a Matrix loaded from a save that pre-dates the layer or whose tag was dropped.
	 */
	DragonFightSnapshot dragonFight;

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

	/**
	 * UUID of the creature that last killed the player — the canon "Aggressor" — so a high-burden return can
	 * invert the toll onto its mind instead of yours. Null when the killer wasn't a living, non-player creature.
	 * Transient on purpose: a loop replayed after a crash simply applies the normal toll that one time.
	 */
	UUID lastKillerUuid;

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

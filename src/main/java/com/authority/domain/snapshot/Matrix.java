package com.authority.domain.snapshot;

import java.util.ArrayDeque;
import java.util.Deque;

import com.authority.domain.world.WorldStateSnapshot;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerBossEvent;

/**
 * All per-player state for a single armed Matrix, gathered into one object so the manager keeps a
 * single {@code Map<UUID, Matrix>} instead of eight parallel maps. Adding a new piece of per-Matrix
 * state is now a field here, not an edit across capture/clear/restore/flush/rekey.
 *
 * <p>Note the deliberate split: the accumulating mental {@code burden} does <em>not</em> live here.
 * The burden outlives the Matrix (collapsing or re-anchoring your Domain doesn't wipe the toll you've
 * built up; only real time eases it), so {@code SnapshotManager} keeps it in its own player-keyed map.
 * Everything in this class is born with the Matrix and dies when it is cleared.
 */
final class Matrix {
	/** The four snapshot layers. {@code player} is always present; the rest are null when their config is off. */
	PlayerSnapshot player;
	EntitySnapshot entities;
	ContainerSnapshot containers;
	WorldStateSnapshot world;

	/** How many times this Matrix has looped back since it was anchored. */
	int loops;

	/** Last death cause, shown on the next loop ("you remember dying to…"). Null until a death. */
	Component lastDeath;

	/** Remaining ticks to render the full Domain outline for (set by /matrix show). */
	int showTicks;

	/** True between the death veto and the end-of-tick restore that consumes it. */
	boolean pendingLoop;

	/** The on-screen burden meter for this Matrix; created lazily, null when the meter is disabled. */
	ServerBossEvent bossBar;

	/** Recent loops, newest last — the player's "memory" surfaced by /matrix history. */
	final Deque<LoopRecord> history = new ArrayDeque<>();

	Matrix(PlayerSnapshot player) {
		this.player = player;
	}
}

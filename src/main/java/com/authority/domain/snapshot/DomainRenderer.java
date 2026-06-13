package com.authority.domain.snapshot;

import com.authority.domain.config.DomainConfig;

import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * The Domain's visuals: the boundary "curtain" you see as you near the edge, and the full wireframe
 * outline drawn by {@code /matrix show}. Pure rendering, extracted out of {@link SnapshotManager} so
 * the orchestrator stays about the loop, not particle geometry.
 *
 * <p>Both renders cull by distance — a player far from a face pays nothing for it — so even a
 * radius-256 Domain doesn't flood the server with particle packets every few ticks.
 */
final class DomainRenderer {
	/** Beyond this distance from the nearest Domain face, skip the boundary curtain entirely. */
	private static final double CURTAIN_CULL_DISTANCE = 24.0;

	private DomainRenderer() {
	}

	/**
	 * Trace the 12 edges of the Domain cube with END_ROD particles — a clean, visible wireframe.
	 * Edges more than {@link #CURTAIN_CULL_DISTANCE} beyond the player on the perpendicular axes are
	 * skipped, so only the part of the cage near you is drawn.
	 */
	static void wireframe(ServerLevel level, PlayerSnapshot snap, ServerPlayer player) {
		double r = snap.radius;
		double minX = snap.x - r;
		double minY = snap.y - r;
		double minZ = snap.z - r;
		double maxX = snap.x + r;
		double maxY = snap.y + r;
		double maxZ = snap.z + r;
		// ~24 points per edge regardless of radius, so the outline reads cleanly without flooding.
		double step = Math.max(1.0, (2.0 * r) / 24.0);
		double px = player.getX();
		double py = player.getY();
		double pz = player.getZ();

		// Edges running along X (the four (y,z) corners) — cull by the player's distance in Y and Z.
		for (double[] yz : new double[][] { { minY, minZ }, { minY, maxZ }, { maxY, minZ }, { maxY, maxZ } }) {
			if (near(py, yz[0]) && near(pz, yz[1])) {
				for (double x = minX; x <= maxX; x += step) {
					edgePoint(level, x, yz[0], yz[1]);
				}
			}
		}
		// Edges running along Y (the four (x,z) corners).
		for (double[] xz : new double[][] { { minX, minZ }, { minX, maxZ }, { maxX, minZ }, { maxX, maxZ } }) {
			if (near(px, xz[0]) && near(pz, xz[1])) {
				for (double y = minY; y <= maxY; y += step) {
					edgePoint(level, xz[0], y, xz[1]);
				}
			}
		}
		// Edges running along Z (the four (x,y) corners).
		for (double[] xy : new double[][] { { minX, minY }, { minX, maxY }, { maxX, minY }, { maxX, maxY } }) {
			if (near(px, xy[0]) && near(py, xy[1])) {
				for (double z = minZ; z <= maxZ; z += step) {
					edgePoint(level, xy[0], xy[1], z);
				}
			}
		}
	}

	private static boolean near(double player, double edge) {
		return Math.abs(player - edge) <= CURTAIN_CULL_DISTANCE;
	}

	private static void edgePoint(ServerLevel level, double x, double y, double z) {
		level.sendParticles(ParticleTypes.END_ROD, x, y, z, 1, 0.0, 0.0, 0.0, 0.0);
	}

	/** Spawn a curtain of particles along the nearest Domain face, so you can see the edge you near. */
	static void boundaryCurtain(ServerLevel level, PlayerSnapshot snap, ServerPlayer player) {
		double r = snap.radius;
		double cx = snap.x, cy = snap.y, cz = snap.z;
		double px = player.getX(), py = player.getY(), pz = player.getZ();
		double[] faceDist = {
				px - (cx - r), (cx + r) - px,
				py - (cy - r), (cy + r) - py,
				pz - (cz - r), (cz + r) - pz };
		int nearest = 0;
		for (int i = 1; i < 6; i++) {
			if (faceDist[i] < faceDist[nearest]) {
				nearest = i;
			}
		}
		// Far from even the nearest face (e.g. near a different edge of a huge Domain): nothing to draw.
		if (faceDist[nearest] > CURTAIN_CULL_DISTANCE) {
			return;
		}
		int axis = nearest / 2; // 0=X, 1=Y, 2=Z
		double faceVal = switch (nearest) {
			case 0 -> cx - r;
			case 1 -> cx + r;
			case 2 -> cy - r;
			case 3 -> cy + r;
			case 4 -> cz - r;
			default -> cz + r;
		};
		for (double u = -2; u <= 2; u++) {
			for (double v = -1; v <= 2; v++) {
				double x;
				double y;
				double z;
				if (axis == 0) {
					x = faceVal;
					y = py + v;
					z = pz + u;
				} else if (axis == 1) {
					x = px + u;
					y = faceVal;
					z = pz + v;
				} else {
					x = px + u;
					y = py + v;
					z = faceVal;
				}
				level.sendParticles(ParticleTypes.PORTAL, x, y, z, 1, 0.0, 0.0, 0.0, 0.0);
			}
		}
	}

	/** A whoosh/heartbeat + reverse-portal burst so the rewind has a sensory beat. */
	static void loopCue(ServerPlayer player, double burden) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.loopCue) {
			return;
		}
		ServerLevel level = player.level();
		// The return's pitch sinks as the burden mounts, so each forced redo lands heavier on the ear.
		float pitch = 0.7F;
		if (cfg.loopCueHeartbeat) {
			pitch = (float) Math.max(0.35, 0.85 - burden * 0.05);
		}
		// The mod's own rewind event (resource-pack overridable — drop in the Return-by-Death sting)
		// or the legacy enderman whoosh; either way the burden-sunk pitch applies.
		net.minecraft.sounds.SoundEvent whoosh = cfg.loopCueCustom
				? com.authority.domain.ModSounds.REWIND
				: net.minecraft.sounds.SoundEvents.ENDERMAN_TELEPORT;
		level.playSound(null, player.getX(), player.getY(), player.getZ(),
				whoosh, net.minecraft.sounds.SoundSource.PLAYERS,
				0.7F, pitch);
		if (cfg.loopCueHeartbeat && burden >= Math.max(1, cfg.tollDarknessAfterLoops)) {
			// A slow heart under the dread once the burden is heavy.
			level.playSound(null, player.getX(), player.getY(), player.getZ(),
					net.minecraft.sounds.SoundEvents.WARDEN_HEARTBEAT, net.minecraft.sounds.SoundSource.PLAYERS,
					0.6F, 0.8F);
		}
		level.sendParticles(ParticleTypes.REVERSE_PORTAL,
				player.getX(), player.getY() + 1.0, player.getZ(), 40, 0.4, 0.8, 0.4, 0.05);
	}
}

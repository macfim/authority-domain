package com.authority.domain.world;

import java.util.OptionalInt;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.mixin.RaidsAccessor;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raids;

/**
 * Captures the raid raging near the anchor at {@code /matrix set} (wave progress, omen level, bar
 * health, heroes — the full {@link Raids} codec state) and re-seats it on a loop, so dying mid-raid
 * rewinds the raid to the anchored wave instead of flat-out stopping it.
 *
 * <p>The re-seat leans entirely on the vanilla save/quit round-trip: raid MEMBERSHIP is not part of
 * the {@link Raid} codec — each {@code Raider} persists its own {@code RaidId}+{@code Wave} NBT and
 * rejoins via {@code Raids.get(id)} + {@code addWaveMob} the moment it is rebuilt. So this layer only
 * has to put the decoded set-time {@code Raid} back in the live raid table <b>under its original id,
 * before the entity layer runs</b> — the cube snapshot's raiders (and the revive journal's) then
 * reattach themselves exactly as they would on a world reload.
 *
 * <p>When no raid existed at the anchor, the snapshot still restores that fact: a raid raging at
 * loop time began inside the undone timeline, so it is stopped (the pre-capture behaviour) — and the
 * player's restored Raid Omen effect lets them trigger it afresh.
 *
 * <p>The {@code rewindRaids} gate is LATCHED into the snapshot at {@code /matrix set} (like the
 * spawn-prune policies are latched at arm): a snapshot captured with the layer OFF records that and
 * makes {@link #restore} a no-op, so a mid-window {@code /matrix config rewindraids} toggle can
 * neither stop a pre-anchor raid the anchor never looked at (off→on) nor strand rewound raiders
 * half-attached to a live later-wave raid (on→off).
 */
public final class RaidSnapshot {
	/** Whether the raid layer was ON when this Matrix was set — latched, so restore honours the anchor. */
	private final boolean enabled;
	/** Whether a raid was raging near the anchor when the Matrix was set (meaningless when !enabled). */
	private final boolean hasRaid;
	/** The set-time raid's id in the anchor dimension's raid table (meaningless when !hasRaid). */
	private final int raidId;
	/** The whole {@link Raids} table encoded at set-time (null when !hasRaid). */
	private final CompoundTag raidsTag;
	/**
	 * True when a raid WAS raging at the anchor but could not be encoded: the loop then falls back to
	 * stopping it (the {@code hasRaid=false} behaviour). Kept as its own flag — otherwise the failure is
	 * state-identical to "no raid at the anchor" and {@code /matrix set} + {@code /matrix diagnose} would
	 * silently overstate coverage in exactly the case the player would want to re-set the Matrix.
	 */
	private final boolean degraded;

	private RaidSnapshot(boolean enabled, boolean hasRaid, int raidId, CompoundTag raidsTag, boolean degraded) {
		this.enabled = enabled;
		this.hasRaid = hasRaid;
		this.raidId = raidId;
		this.raidsTag = raidsTag;
		this.degraded = degraded;
	}

	/** Whether the raid layer was ON when this Matrix was set (drives /matrix diagnose). */
	public boolean enabled() {
		return enabled;
	}

	/** Whether the anchored raid failed to encode at set-time (a loop will STOP it, not rewind it). */
	public boolean degraded() {
		return degraded;
	}

	/**
	 * How far from the anchor a raid counts as "the Domain's raid" — scaled with the radius so a
	 * raid at the far edge of a large Domain is still caught (fixed 144 missed radius-256 edges).
	 */
	private static int raidRange(int radius) {
		return Math.max(144, radius + 32);
	}

	/**
	 * Snapshot the raid nearest the anchor (or the fact that there is none). Never returns null.
	 * With {@code enabled} false (rewindRaids off at set) the snapshot only latches that the layer was
	 * off — it doesn't even look at the raid table, and its restore is a no-op.
	 */
	public static RaidSnapshot capture(ServerLevel level, BlockPos anchorPos, int radius, boolean enabled) {
		if (!enabled) {
			return new RaidSnapshot(false, false, 0, null, false);
		}
		int range = raidRange(radius);
		Raids raids = level.getRaids();
		Raid raid = raids.getNearbyRaid(anchorPos, range * range);
		if (raid == null) {
			return new RaidSnapshot(true, false, 0, null, false);
		}
		OptionalInt id = raids.getId(raid);
		Tag encoded = Raids.CODEC.encodeStart(NbtOps.INSTANCE, raids).resultOrPartial().orElse(null);
		if (id.isEmpty() || !(encoded instanceof CompoundTag tag)) {
			AuthorityDomain.LOGGER.warn(
					"[Authority: Domain] Could not encode the raid near the anchor; a loop will stop it instead of rewinding it.");
			return new RaidSnapshot(true, false, 0, null, true); // degraded: surfaced at set-time + in diagnose
		}
		return new RaidSnapshot(true, true, id.getAsInt(), tag, false);
	}

	/**
	 * Rewind the anchor dimension's raid to its set-time state. MUST run before the entity layer:
	 * the restored raiders rejoin by their saved {@code RaidId}, which has to resolve to the
	 * re-seated set-time raid, not the mid-fight one being erased.
	 */
	public void restore(ServerLevel level, BlockPos anchorPos, int radius) {
		if (!enabled) {
			return; // the layer was OFF when this Matrix was set — the loop leaves raids untouched (latched)
		}
		Raids raids = level.getRaids();
		Raid live = raids.getNearbyRaid(anchorPos, raidRange(radius) * raidRange(radius));

		// Decode the set-time raid from the snapshot. Raids.load never returns null (it falls back to
		// an empty table on a parse error), so a missing raid cleanly downgrades to the stop-only path.
		Raid captured = null;
		if (hasRaid && raidsTag != null) {
			captured = Raids.load(raidsTag).get(raidId);
			if (captured == null) {
				AuthorityDomain.LOGGER.warn(
						"[Authority: Domain] Saved raid state was unreadable; stopping the live raid instead.");
			}
		}

		if (captured == null) {
			// No raid existed at the anchor: one raging now began inside the undone timeline — erase it.
			// stop() clears its boss bar synchronously and Raids.tick evicts the stopped entry next tick.
			if (live != null && live.isActive()) {
				live.stop();
			}
			return;
		}

		// A raid WAS raging at the anchor. Retire whatever is running now — the same raid at a later
		// wave, or a different raid begun since — then re-seat the set-time raid under its original id.
		if (live != null) {
			live.stop();
		}
		RaidsAccessor access = (RaidsAccessor) raids;
		// getNearbyRaid returned only the NEAREST active raid, so if a DIFFERENT raid sat closer to the
		// anchor, the anchored raid's live instance is still active in the map at this id. Evicting it
		// un-stopped would orphan it — never ticked again, its boss bar frozen on screen until relog —
		// so stop it before the put (stop() clears the bar synchronously).
		Raid displaced = access.authoritydomain$getRaidMap().get(raidId);
		if (displaced != null && displaced != live && displaced.isActive()) {
			displaced.stop();
		}
		access.authoritydomain$getRaidMap().put(raidId, captured);
		// getUniqueId() pre-increments, so nextId >= raidId keeps every future raid id collision-free.
		if (access.authoritydomain$getNextId() < raidId) {
			access.authoritydomain$setNextId(raidId);
		}
		raids.setDirty();
	}

	/**
	 * The pre-capture behaviour, kept for Matrices saved before this layer existed (their anchor
	 * state is unknown, so the old "a raid at loop time shouldn't outlive the rewind" rule applies).
	 */
	public static void stopNearbyRaid(ServerLevel level, BlockPos anchorPos, int radius) {
		int range = raidRange(radius);
		Raid raid = level.getRaids().getNearbyRaid(anchorPos, range * range);
		if (raid != null && raid.isActive()) {
			raid.stop();
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	public CompoundTag toTag(HolderLookup.Provider provider) {
		// Always writes its own keys (never an empty tag), so the snapshot — including a latched-OFF
		// one — survives the bindStore empty-tag-means-absent convention across a relog. Only a save
		// from before this layer existed round-trips as an absent layer.
		CompoundTag tag = new CompoundTag();
		tag.putBoolean("enabled", enabled);
		tag.putBoolean("hasRaid", hasRaid);
		tag.putBoolean("degraded", degraded);
		if (hasRaid && raidsTag != null) {
			tag.putInt("raidId", raidId);
			tag.put("raids", raidsTag.copy());
		}
		return tag;
	}

	public static RaidSnapshot fromTag(HolderLookup.Provider provider, CompoundTag tag) {
		// Pre-latch saves only wrote this tag when the layer was ON, so "enabled" defaults to true.
		if (!tag.getBooleanOr("enabled", true)) {
			return new RaidSnapshot(false, false, 0, null, false);
		}
		boolean degraded = tag.getBooleanOr("degraded", false);
		if (!tag.getBooleanOr("hasRaid", false)) {
			return new RaidSnapshot(true, false, 0, null, degraded);
		}
		CompoundTag raids = tag.getCompoundOrEmpty("raids");
		if (raids.isEmpty()) {
			// hasRaid was true but the table is unreadable — same stop-only downgrade as a capture-time
			// encode failure, so surface it the same way.
			return new RaidSnapshot(true, false, 0, null, true);
		}
		return new RaidSnapshot(true, true, tag.getIntOr("raidId", 0), raids.copy(), degraded);
	}
}

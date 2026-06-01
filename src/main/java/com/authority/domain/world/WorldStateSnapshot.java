package com.authority.domain.world;

import java.util.Optional;

import com.authority.domain.AuthorityDomain;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.level.saveddata.WeatherData;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;

/**
 * Captures the world's day-time (the 26.1 {@code ServerClockManager} tick counter) and weather at
 * the Matrix, and rolls them back on a loop — so dying after two in-game days returns you to the
 * day and weather you set the Matrix on.
 */
public final class WorldStateSnapshot {
	private final long clockTicks;
	private final boolean raining;
	private final int rainTime;
	private final boolean thundering;
	private final int thunderTime;
	private final int clearWeatherTime;

	private WorldStateSnapshot(long clockTicks, boolean raining, int rainTime, boolean thundering,
			int thunderTime, int clearWeatherTime) {
		this.clockTicks = clockTicks;
		this.raining = raining;
		this.rainTime = rainTime;
		this.thundering = thundering;
		this.thunderTime = thunderTime;
		this.clearWeatherTime = clearWeatherTime;
	}

	/**
	 * The day-time clock for the anchor DIMENSION, not always the Overworld: the End runs its own
	 * THE_END clock, and the Nether has none (fixed time). Resolved from the dimension type so an
	 * End-anchored Matrix rewinds the End's clock — and never silently rolls back the Overworld's.
	 */
	private static Optional<Holder<WorldClock>> clockFor(ServerLevel level) {
		return level.dimensionType().defaultClock();
	}

	/** The world's current day number (total clock ticks / 24000), for the loop-memory log. */
	public static long currentDay(ServerLevel level) {
		return clockFor(level).map(c -> level.clockManager().getTotalTicks(c)).orElse(0L) / 24000L;
	}

	public static WorldStateSnapshot capture(ServerLevel level) {
		WeatherData weather = level.getWeatherData();
		return new WorldStateSnapshot(
				clockFor(level).map(c -> level.clockManager().getTotalTicks(c)).orElse(0L),
				weather.isRaining(), weather.getRainTime(),
				weather.isThundering(), weather.getThunderTime(),
				weather.getClearWeatherTime());
	}

	public void restore(ServerLevel level, boolean doTime, boolean doWeather) {
		if (doTime) {
			// Day-time / clock — roll the anchor dimension's clock back and resync clients (no-op in the
			// Nether, which has no clock).
			clockFor(level).ifPresent(clock -> {
				level.clockManager().setTotalTicks(clock, clockTicks);
				level.getServer().getPlayerList().broadcastAll(level.clockManager().createFullSyncPacket());
			});
		}
		if (!doWeather) {
			return;
		}

		// Weather.
		WeatherData weather = level.getWeatherData();
		weather.setRaining(raining);
		weather.setRainTime(rainTime);
		weather.setThundering(thundering);
		weather.setThunderTime(thunderTime);
		weather.setClearWeatherTime(clearWeatherTime);
		weather.setDirty();

		// Snap the VISUAL weather instantly. The WeatherData flags alone let the world's
		// rain/thunder level drift toward the target over several seconds; set the levels
		// directly and tell clients to jump rather than fade.
		float rainTarget = raining ? 1.0F : 0.0F;
		float thunderTarget = thundering ? 1.0F : 0.0F;
		level.setRainLevel(rainTarget);
		level.setThunderLevel(thunderTarget);
		var players = level.getServer().getPlayerList();
		players.broadcastAll(new ClientboundGameEventPacket(
				raining ? ClientboundGameEventPacket.START_RAINING : ClientboundGameEventPacket.STOP_RAINING, 0.0F));
		players.broadcastAll(new ClientboundGameEventPacket(ClientboundGameEventPacket.RAIN_LEVEL_CHANGE, rainTarget));
		players.broadcastAll(new ClientboundGameEventPacket(ClientboundGameEventPacket.THUNDER_LEVEL_CHANGE, thunderTarget));
	}

	// ---- persistence ----------------------------------------------------------------------

	public CompoundTag toTag(HolderLookup.Provider provider) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
			out.putLong("clockTicks", clockTicks);
			out.putBoolean("raining", raining);
			out.putInt("rainTime", rainTime);
			out.putBoolean("thundering", thundering);
			out.putInt("thunderTime", thunderTime);
			out.putInt("clearWeatherTime", clearWeatherTime);
			return out.buildResult();
		}
	}

	public static WorldStateSnapshot fromTag(HolderLookup.Provider provider, CompoundTag tag) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			ValueInput in = TagValueInput.create(reporter, provider, tag);
			return new WorldStateSnapshot(
					in.getLongOr("clockTicks", 0L),
					in.getBooleanOr("raining", false),
					in.getIntOr("rainTime", 0),
					in.getBooleanOr("thundering", false),
					in.getIntOr("thunderTime", 0),
					in.getIntOr("clearWeatherTime", 0));
		}
	}
}

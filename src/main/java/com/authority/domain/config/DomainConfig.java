package com.authority.domain.config;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;

import com.authority.domain.AuthorityDomain;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.fabricmc.loader.api.FabricLoader;

/**
 * User-tunable settings, persisted to {@code config/authority_domain.json}.
 *
 * <p>Every new behaviour the mod gained is gated by a field here, so any single feature can be
 * switched off without recompiling — a safety valve if something misbehaves in your world. Values
 * are also editable live with {@code /matrix config <key> <value>}.
 */
public final class DomainConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static DomainConfig instance = new DomainConfig();

	// --- The Domain ---
	/** Default leash half-extent for a new Matrix (8..256). Overridable per-set with /matrix radius. */
	public int defaultRadius = 48;
	/** If true, travelling to another dimension no longer collapses the Matrix (enables cross-dim rewind). */
	public boolean allowDimensionTravel = true;

	// --- What a loop rewinds ---
	public boolean rewindBlocks = true;
	public boolean rewindEntities = true;
	public boolean rewindTime = true;
	public boolean rewindWeather = true;

	// --- The price of the redo (a growing MENTAL burden) ---
	/** Apply the rewind toll: disorientation from the first loop, dread that grows as deaths pile up. */
	public boolean rewindToll = true;
	/** Loops before the Darkness (dread) begins; it then starts brief and lengthens with each loop. */
	public int tollDarknessAfterLoops = 5;
	/** Experience levels burned per loop (0 = off). */
	public int xpTollLevels = 0;

	// --- Feedback / immersion ---
	public boolean rememberDeathCause = true;
	public boolean boundaryParticles = true;
	/** Show the boundary wall + warning within this many blocks of the edge. */
	public int boundaryWarnDistance = 8;
	public boolean armedAura = true;
	/** Sound + particle burst on a loop. */
	public boolean loopCue = true;

	public static DomainConfig get() {
		return instance;
	}

	private static Path path() {
		return FabricLoader.getInstance().getConfigDir().resolve("authority_domain.json");
	}

	/** Load from disk (creating defaults if absent), then re-save to backfill any new keys. */
	public static void load() {
		try {
			Path p = path();
			if (Files.exists(p)) {
				try (Reader r = Files.newBufferedReader(p)) {
					DomainConfig c = GSON.fromJson(r, DomainConfig.class);
					if (c != null) {
						instance = c;
					}
				}
			}
			save();
		} catch (Exception e) {
			AuthorityDomain.LOGGER.error("[Authority: Domain] Could not read config; using defaults.", e);
		}
	}

	public static void save() {
		try {
			Path p = path();
			Files.createDirectories(p.getParent());
			try (Writer w = Files.newBufferedWriter(p)) {
				GSON.toJson(instance, w);
			}
		} catch (Exception e) {
			AuthorityDomain.LOGGER.error("[Authority: Domain] Could not write config.", e);
		}
	}
}

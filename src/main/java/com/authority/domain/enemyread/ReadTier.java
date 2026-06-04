package com.authority.domain.enemyread;

import com.authority.domain.config.DomainConfig;

import net.minecraft.network.chat.Component;

/**
 * The four discrete steps of how well you've "read" a foe — Aldebaran's Domain made legible. Each
 * tier unlocks one new edge, so progress feels like crossing a threshold rather than a number ticking
 * up (the Re:Zero fantasy: "the first deaths teach the most"):
 *
 * <ul>
 *   <li>{@link #UNKNOWN} — you've barely seen it; the fight is a black box.</li>
 *   <li>{@link #OBSERVED} — its <b>attack telegraphs</b>: a glow a beat before it strikes, so a shot
 *       or swing becomes dodgeable even though vanilla gives no tell.</li>
 *   <li>{@link #STUDIED} — you fight it better: <b>bonus damage + damage resistance</b> versus that
 *       type, and the game flags the real <b>priority threat</b> in a mixed group.</li>
 *   <li>{@link #MASTERED} — you know the script: <b>weak-point bursts</b> when you strike it mid-windup,
 *       and your hits <b>interrupt</b> its attack (stop the witch's drink, the skeleton's draw).</li>
 * </ul>
 *
 * <p>The point thresholds between tiers are configurable (see {@link DomainConfig}); higher tiers cost
 * progressively more read, with a diminishing-returns curve on the gains so a single foe can't be
 * trivially farmed.
 */
public enum ReadTier {
	UNKNOWN("§8Unknown"),
	OBSERVED("§7Observed"),
	STUDIED("§bStudied"),
	MASTERED("§dMastered");

	private final String label;

	ReadTier(String label) {
		this.label = label;
	}

	/** Coloured display label for chat/actionbar lines. */
	public Component label() {
		return Component.literal(label);
	}

	public String labelString() {
		return label;
	}

	/** The tier a given amount of effective read sits in, by the configured thresholds. */
	public static ReadTier of(double read) {
		return of(read, 1.0);
	}

	/**
	 * The tier a given amount of read sits in, with every threshold scaled by {@code difficultyScale} —
	 * a tougher foe needs proportionally more read (more deaths/loops) to climb each rung, so a Warden
	 * takes far longer to learn than a silverfish.
	 */
	public static ReadTier of(double read, double difficultyScale) {
		DomainConfig cfg = DomainConfig.get();
		double scale = Math.max(0.01, difficultyScale);
		double observed = cfg.enemyReadObservedAt * scale;
		double studied = Math.max(observed, cfg.enemyReadStudiedAt * scale);
		double mastered = Math.max(studied, cfg.enemyReadMasteredAt * scale);
		if (read >= mastered) {
			return MASTERED;
		}
		if (read >= studied) {
			return STUDIED;
		}
		if (read >= observed) {
			return OBSERVED;
		}
		return UNKNOWN;
	}

	/** True if this tier is at least {@code other} (e.g. {@code MASTERED.atLeast(STUDIED)}). */
	public boolean atLeast(ReadTier other) {
		return ordinal() >= other.ordinal();
	}
}

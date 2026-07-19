package com.authority.domain.enemyread;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;

import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Phantom;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.monster.breeze.Breeze;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import net.minecraft.world.phys.AABB;

/**
 * "Enemy Read" — the Domain's promise that the loop hands you the edge to crack an unwinnable fight.
 * Read is tracked PER INDIVIDUAL FOE (keyed by entity UUID): the specific creature that keeps killing
 * you across the loop is the one you learn, and the edges you earn apply ONLY against THAT foe — never
 * spilling onto other mobs of the same kind, so you can never become globally invincible.
 *
 * <p>This works because the rewind restores entities <b>with their original UUIDs</b> (see
 * {@code EntitySnapshot} / {@code EntityReviveJournal}), so "mob A that killed me ten times" is the same
 * UUID every loop and the read accumulates against it. Crucially, read is NOT dropped when a foe dies:
 * a death you then undo by looping revives that foe with the same UUID, so its read must survive the
 * rewind — the creature that keeps killing you should get harder to face, never reset. A foe killed for
 * good is harmless (its UUID never returns, so the stale entry is never consulted) and simply fades out
 * via decay. Read DECAYS in real time, so a foe you disengage from fades back to unknown — there is no
 * permanent power, ever.
 *
 * <p>Each {@link ReadTier} unlocks a different edge, so a MIXED fight (ranged skeleton + bruiser zombie
 * + swarm baby + debuffer witch) is a layered puzzle you peel open one creature at a time. Gains taper
 * with diminishing returns (the first deaths teach the most), and dying to a foe is the biggest teacher.
 *
 * <p><b>Threading:</b> like {@code SnapshotManager}, every method here runs on the server thread (the
 * damage mixin, the combat events, and the tick loop are all server-side), so the plain {@link HashMap}
 * needs no synchronisation.
 */
public final class EnemyReadManager {

	/** Most foes tracked at once — a generous backstop so the map stays bounded even if decay is off. */
	private static final int MAX_TRACKED_FOES = 512;

	/** Read per individual foe, keyed by entity UUID; decays over time (a killed foe's entry just fades). */
	private final Map<String, Double> read = new HashMap<>();

	/** Disk store, bound on server start; null until then. Server-thread access only. */
	private EnemyReadStore store;
	private int flushTicks;

	// ---- lifecycle -----------------------------------------------------------------------

	/** Bind the disk store on server start and load saved knowledge (clearing any previous world's). */
	public void bind(EnemyReadStore store) {
		this.store = store;
		this.flushTicks = 0;
		load(store.data());
	}

	/** Serialize current knowledge into the store; Minecraft persists it on save/quit. */
	public void flush() {
		if (store == null) {
			return;
		}
		store.setData(save());
	}

	/** Periodic flush (~30s) for crash safety, plus the real-time decay of read. */
	public void tickPersistence(MinecraftServer server) {
		decay();
		if (store == null) {
			return;
		}
		if (++flushTicks >= 600) {
			flushTicks = 0;
			flush();
		}
	}

	/** Each tick, ease every foe's read back toward zero; a foe you stop fighting fades to unknown. */
	private void decay() {
		if (read.isEmpty()) {
			return;
		}
		// Respect the master switch: disabling Enemy Read should FREEZE hard-won knowledge, not silently
		// erode it (decay is the one read-mutating path that previously ignored its own feature flag).
		if (!DomainConfig.get().enemyRead) {
			return;
		}
		double perTick = DomainConfig.get().enemyReadDecayPerMinute / 1200.0; // 60s * 20 ticks
		if (!(perTick > 0.0)) {
			return; // <=0, or NaN/Inf from a hand-edited config (negated guard is NaN-safe)
		}
		Iterator<Map.Entry<String, Double>> it = read.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<String, Double> e = it.next();
			double v = e.getValue() - perTick;
			if (v <= 0.0) {
				it.remove(); // keep the map small; a fully-faded foe is just "unknown" again
			} else {
				e.setValue(v);
			}
		}
	}

	// ---- gains ---------------------------------------------------------------------------

	/** You struck this foe — a small read for seeing it take a hit. Also fires the mastered edges. */
	public void onDealtDamage(ServerPlayer player, Mob mob) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.enemyRead) {
			return;
		}
		award(player, mob, cfg.enemyReadGainHit);
		applyMasteredStrikeEdges(player, mob);
	}

	/** You weathered a blow from this foe — "you saw it coming next time". A solid read for engaging it. */
	public void onTookHit(ServerPlayer player, LivingEntity mob) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.enemyRead) {
			return;
		}
		award(player, mob, cfg.enemyReadGainSurvive);
	}

	/** This foe killed you (and the Domain looped you back) — the biggest teacher of all. */
	public void onDeathTo(ServerPlayer player, LivingEntity mob) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.enemyRead) {
			return;
		}
		award(player, mob, cfg.enemyReadGainDeath);
	}

	/**
	 * Add read to a single foe, with diminishing returns (the gain shrinks the better you already know
	 * it) and a tier-up whisper when a threshold is crossed.
	 */
	private void award(ServerPlayer player, LivingEntity mob, double base) {
		if (base <= 0.0) {
			return;
		}
		if (amnesiaActive(player)) {
			return; // the Aggressor side holds the initiative: your mind rests, so it also stops learning
		}
		DomainConfig cfg = DomainConfig.get();
		String key = readKey(mob);
		double scale = difficultyScale(mob);
		double cur = read.getOrDefault(key, 0.0);
		ReadTier before = ReadTier.of(cur, scale);

		// Diminishing returns: a foe you've barely seen teaches fast; one you already know, slowly.
		double softCap = cfg.enemyReadSoftCap;
		double gain = softCap > 0.0 ? base * (softCap / (softCap + cur)) : base;
		double now = cur + gain;
		// Backstop: dead foes' entries normally fade via decay, but if decay is disabled they'd accrue
		// forever as you meet new creatures. Before tracking a NEW foe at the cap, evict the faintest one
		// (least-engaged) — never a foe you've actually invested deaths in.
		if (!read.containsKey(key) && read.size() >= MAX_TRACKED_FOES) {
			evictFaintest();
		}
		read.put(key, now);

		ReadTier after = ReadTier.of(now, scale);
		if (after.ordinal() > before.ordinal() && cfg.flavorText) {
			player.sendSystemMessage(
					Component.translatable("authority_domain.read.tier_up", mob.getName(), after.label()), true);
		}
	}

	/**
	 * The canon price of the Aggressor inversion (Re:Zero Arc 9): the side holding the initiative is the side
	 * that does NOT remember the loops. While your resolve is broken and the foe is paying for every redo, your
	 * mind rests — and a resting mind learns nothing, so read stops ACCRUING.
	 *
	 * <p>Accrual only. Every edge you already earned keeps working and then fades at the normal decay rate:
	 * yanking the bonuses the instant a burden threshold is crossed would be a mid-fight power cliff, and in a
	 * hardcore world that is how a player dies to a mechanic they never saw coming. Gated on
	 * {@code aggressorReliefWhileActive} because in the harsher "you still pay too" mode you already take the
	 * full toll — taking the memory as well would buy nothing.
	 */
	private static boolean amnesiaActive(ServerPlayer player) {
		DomainConfig cfg = DomainConfig.get();
		return cfg.aggressorAmnesia && cfg.aggressorReliefWhileActive
				&& AuthorityDomain.SNAPSHOTS.resolveBroken(player);
	}

	// ---- combat edges (called from the damage mixin; must stay cheap + pure) -------------

	/**
	 * Multiplier on damage the player DEALS to {@code victim}: a study bonus that ramps from Studied to
	 * Mastered, plus a weak-point burst when you strike a Mastered foe mid-windup ("hit the witch
	 * mid-drink, the skeleton mid-draw"). 1.0 when this exact foe isn't read enough / the feature is off.
	 */
	public float outgoingMultiplier(ServerPlayer player, LivingEntity victim) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.enemyRead) {
			return 1.0F;
		}
		double scale = difficultyScale(victim);
		double r = effectiveRead(readKey(victim));
		ReadTier tier = ReadTier.of(r, scale);
		double mult = 1.0;
		if (tier.atLeast(ReadTier.STUDIED) && cfg.enemyReadDamageBonusMax > 0.0) {
			mult += cfg.enemyReadDamageBonusMax * tierProgress(r, scale);
		}
		if (tier == ReadTier.MASTERED && cfg.enemyReadWeakPointBonus > 0.0 && isWindingUp(victim)) {
			mult += cfg.enemyReadWeakPointBonus;
		}
		return (float) mult;
	}

	/**
	 * Multiplier on damage the player TAKES from {@code attacker}: a study resistance that ramps from
	 * Studied to Mastered, turning THIS foe's chip damage survivable. 1.0 when it isn't read enough.
	 */
	public float incomingMultiplier(ServerPlayer player, LivingEntity attacker) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.enemyRead || cfg.enemyReadResistMax <= 0.0) {
			return 1.0F;
		}
		double scale = difficultyScale(attacker);
		double r = effectiveRead(readKey(attacker));
		if (!ReadTier.of(r, scale).atLeast(ReadTier.STUDIED)) {
			return 1.0F;
		}
		double reduce = Math.min(0.95, cfg.enemyReadResistMax * tierProgress(r, scale));
		return (float) (1.0 - reduce);
	}

	/**
	 * How far read has climbed from Studied toward Mastered, clamped 0..1 (drives bonus/resist ramps).
	 * Both endpoints are scaled by the foe's difficulty so a tougher foe's ramp is correspondingly longer.
	 */
	private static double tierProgress(double read, double scale) {
		DomainConfig cfg = DomainConfig.get();
		double s = Math.max(0.01, scale);
		double studied = cfg.enemyReadStudiedAt * s;
		double mastered = Math.max(studied + 1.0, cfg.enemyReadMasteredAt * s);
		double t = (read - studied) / (mastered - studied);
		return Math.max(0.0, Math.min(1.0, t));
	}

	/**
	 * On a Mastered strike against a foe that's mid-windup, INTERRUPT it (stop its item use — the witch's
	 * drink/throw, the skeleton's draw) and flash a weak-point cue. Repeated hits keep a ranged/potion
	 * foe locked down. Runs after the hit lands (from AFTER_DAMAGE), so the windup state is still set.
	 */
	private void applyMasteredStrikeEdges(ServerPlayer player, Mob mob) {
		DomainConfig cfg = DomainConfig.get();
		ReadTier tier = ReadTier.of(effectiveRead(readKey(mob)), difficultyScale(mob));
		if (tier != ReadTier.MASTERED || !isWindingUp(mob)) {
			return;
		}
		ServerLevel level = player.level();
		if (cfg.enemyReadWeakPointBonus > 0.0) {
			level.sendParticles(ParticleTypes.CRIT,
					mob.getX(), mob.getY() + mob.getBbHeight() * 0.6, mob.getZ(), 8, 0.25, 0.3, 0.25, 0.3);
		}
		if (cfg.enemyReadInterrupt) {
			mob.stopUsingItem();
			level.sendParticles(ParticleTypes.ENCHANTED_HIT,
					mob.getX(), mob.getY() + mob.getBbHeight() * 0.6, mob.getZ(), 6, 0.2, 0.2, 0.2, 0.1);
		}
	}

	// ---- the per-tick read scan: telegraphs + threat priority ----------------------------

	/**
	 * Make the fight LEGIBLE (the honest translation of "Al memorises their movements"): glow a foe you've
	 * read a beat before it strikes (telegraph, at Observed+), and in a mixed group flag the real priority
	 * threat — the witch healing/poisoning the others, the creeper about to burst — with a steadier glow
	 * and a marker (at Studied+). Runs every 5 ticks; cheap and self-gating.
	 */
	public void tick(ServerPlayer player) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.enemyRead || (!cfg.enemyReadTelegraph && !cfg.enemyReadThreatGlow)) {
			return;
		}
		if (player.isCreative() || player.isSpectator()) {
			return; // combat telegraphs are survival aids — pointless work for a builder/observer
		}
		if (player.tickCount % 5 != 0) {
			return;
		}
		ServerLevel level = player.level();
		double range = Math.max(4, cfg.enemyReadScanRange);
		AABB box = player.getBoundingBox().inflate(range);
		List<Mob> mobs = level.getEntitiesOfClass(Mob.class, box, Mob::isAlive);
		if (mobs.isEmpty()) {
			return;
		}
		double rangeSqr = range * range;
		double closeSqr = 36.0; // ~6 blocks — "in your face" range for the telegraph fallback
		Mob priority = null;
		double bestDanger = -1.0;
		for (Mob mob : mobs) {
			ReadTier tier = ReadTier.of(effectiveRead(readKey(mob)), difficultyScale(mob));
			if (tier == ReadTier.UNKNOWN) {
				continue;
			}
			double distSqr = mob.distanceToSqr(player);
			if (distSqr > rangeSqr) {
				continue;
			}
			boolean targetsMe = mob.getTarget() == player;

			// Telegraph: a brief glow the instant it begins an attack (and is actually a threat to you).
			if (cfg.enemyReadTelegraph && tier.atLeast(ReadTier.OBSERVED)
					&& isWindingUp(mob) && (targetsMe || distSqr <= closeSqr)) {
				glow(mob, 8);
			}

			// Threat priority: among the studied foes hunting you, mark the single most dangerous.
			if (cfg.enemyReadThreatGlow && tier.atLeast(ReadTier.STUDIED) && (targetsMe || distSqr <= closeSqr)) {
				double danger = threatRating(mob);
				if (danger > bestDanger) {
					bestDanger = danger;
					priority = mob;
				}
			}
		}
		if (priority != null) {
			glow(priority, 12);
			level.sendParticles(ParticleTypes.ANGRY_VILLAGER,
					priority.getX(), priority.getY() + priority.getBbHeight() + 0.4, priority.getZ(),
					1, 0.1, 0.0, 0.1, 0.0);
		}
	}

	private static void glow(LivingEntity mob, int ticks) {
		mob.addEffect(new MobEffectInstance(MobEffects.GLOWING, ticks, 0, false, false, false));
	}

	/**
	 * A single universal "how dangerous / how hard to learn" rating for ANY foe — vanilla or modded —
	 * so the system covers every mob that can kill you, not a hand-listed few. The base comes from the
	 * foe's max health on a gentle √ curve (a 20 HP zombie/skeleton = 1.0; a 500 HP Warden ≈ 5.0, not a
	 * runaway 25×), then a role bump for foes that punch above their health: ranged/burst/casters/fliers
	 * that a health number alone badly underrates (a Ghast has 10 HP but is lethal). Drives BOTH the
	 * threat-priority kill-order AND (clamped, via {@link #difficultyScale}) the tier thresholds.
	 */
	public static double threatRating(LivingEntity mob) {
		double hp = Math.max(1.0, mob.getMaxHealth());
		double rating = Math.sqrt(hp / 20.0);
		// One role bump (most dangerous role wins) for threat the health curve misses.
		if (mob instanceof Ghast) {
			rating *= 2.0; // tiny HP, lethal ranged fireballs
		} else if (mob instanceof Creeper) {
			rating *= 1.7; // burst — the silent one-shot
		} else if (mob instanceof Blaze) {
			rating *= 1.6; // ranged fire
		} else if (mob instanceof Vex) {
			rating *= 1.6; // fast, phases walls
		} else if (mob instanceof Witch) {
			rating *= 1.5; // heals/poisons the group — kill first
		} else if (mob instanceof Phantom) {
			rating *= 1.5; // swooping, hard to pin
		} else if (mob instanceof Shulker) {
			rating *= 1.5; // levitation + ranged
		} else if (mob instanceof Evoker) {
			rating *= 1.5; // fangs + vex summons
		} else if (mob instanceof Breeze) {
			rating *= 1.4; // wind charges, very mobile
		} else if (mob instanceof EnderMan) {
			rating *= 1.3; // teleporting bruiser
		} else if (mob instanceof AbstractSkeleton) {
			rating *= 1.25; // ranged poke is hard to close on (covers stray/bogged/wither-skeleton)
		}
		if (mob.isBaby()) {
			rating *= 0.85; // a single baby is individually weaker (its threat is the swarm)
		}
		return rating;
	}

	/** The per-foe multiplier on the tier thresholds — a tougher foe needs more deaths to climb each rung. */
	private static double difficultyScale(LivingEntity mob) {
		return Math.max(0.6, Math.min(3.0, threatRating(mob)));
	}

	/**
	 * Whether a foe is genuinely MID-ATTACK — a real, brief tell you can punish: a witch drinking, a foe
	 * drawing/using an item (bow draw, etc.), or a melee swing in progress. Deliberately does NOT count the
	 * bare {@code isAggressive()} flag: for vanilla melee mobs that flag is set for the WHOLE chase (set by
	 * MeleeAttackGoal.start, cleared only by stop), so treating it as "winding up" fired the Mastered
	 * weak-point burst + interrupt on essentially every hit, not the intended rare timed strike.
	 */
	private static boolean isWindingUp(LivingEntity mob) {
		if (mob instanceof Witch witch && witch.isDrinkingPotion()) {
			return true;
		}
		if (mob.isUsingItem()) {
			return true;
		}
		return mob.swinging;
	}

	// ---- lookups -------------------------------------------------------------------------

	/** Effective read for one foe (by its UUID key). */
	public double effectiveRead(String key) {
		return read.getOrDefault(key, 0.0);
	}

	/** Drop the single least-known foe — the backstop when the tracking map is full (see {@link #award}). */
	private void evictFaintest() {
		String faintest = null;
		double min = Double.MAX_VALUE;
		for (Map.Entry<String, Double> e : read.entrySet()) {
			if (e.getValue() < min) {
				min = e.getValue();
				faintest = e.getKey();
			}
		}
		if (faintest != null) {
			read.remove(faintest);
		}
	}

	/** Stable per-INDIVIDUAL key: the entity's UUID, so read never spills onto other mobs of its kind. */
	public static String readKey(LivingEntity mob) {
		return mob.getUUID().toString();
	}

	// ---- /matrix read --------------------------------------------------------------------

	/** A terse report of how well you've read the individual foes around you right now (drives /matrix read). */
	public String report(ServerPlayer player) {
		if (!DomainConfig.get().enemyRead) {
			return "§7Enemy Read is off.";
		}
		ServerLevel level = player.level();
		double range = Math.max(4, DomainConfig.get().enemyReadScanRange);
		AABB box = player.getBoundingBox().inflate(range);
		List<Mob> engaged = new ArrayList<>();
		for (Mob m : level.getEntitiesOfClass(Mob.class, box, Mob::isAlive)) {
			if (read.getOrDefault(readKey(m), 0.0) > 0.0) {
				engaged.add(m);
			}
		}
		// Say it plainly whenever the inversion is suppressing accrual — otherwise "my read isn't going up"
		// is a silent mystery, and this report is the one place a player goes to ask that question.
		String amnesia = amnesiaActive(player)
				? "\n §5Aggressor §7— your resolve is broken: the loops teach you nothing while it holds."
				: "";
		if (engaged.isEmpty()) {
			return "§dEnemy Read§7: no foes you've read nearby." + amnesia;
		}
		engaged.sort(Comparator.comparingDouble((Mob m) -> effectiveRead(readKey(m))).reversed());

		StringBuilder sb = new StringBuilder("§dEnemy Read §7(foes you've read nearby, with tier):" + amnesia);
		for (Mob m : engaged) {
			double r = effectiveRead(readKey(m));
			ReadTier tier = ReadTier.of(r, difficultyScale(m));
			sb.append(String.format("\n §f%s §7%s §8(%.1f)", m.getName().getString(), tier.labelString(), r));
		}
		return sb.toString();
	}

	// ---- persistence (de)serialization ---------------------------------------------------

	private void load(CompoundTag root) {
		read.clear();
		CompoundTag tag = root.getCompoundOrEmpty("read");
		for (String key : tag.keySet()) {
			// Coerce a corrupt (NaN/Infinity) value to 0 on load: decay can never remove a non-finite
			// entry (non-finite minus perTick stays non-finite), and Infinity would grant permanent
			// MASTERED against that foe.
			double v = tag.getDoubleOr(key, 0.0);
			read.put(key, Double.isFinite(v) ? v : 0.0);
		}
	}

	private CompoundTag save() {
		CompoundTag tag = new CompoundTag();
		for (Map.Entry<String, Double> e : read.entrySet()) {
			tag.putDouble(e.getKey(), e.getValue());
		}
		CompoundTag root = new CompoundTag();
		root.put("read", tag);
		return root;
	}
}

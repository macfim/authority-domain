package com.authority.domain.aggressor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.authority.domain.config.DomainConfig;

import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.AABB;

/**
 * "Aggressor of the Domain" — the dark mirror of Enemy Read, and the faithful translation of Aldebaran's
 * canon <i>Aggressor</i> side (Re:Zero Arc 9): a "bug" born of broken resolve in which the loop's initiative
 * inverts onto the foe. Where Enemy Read is the edge YOU earn against a tormentor, the Aggressor side is the
 * ruin the tormentor suffers — when your mental burden climbs past the breaking point, the mind that keeps
 * forcing you to redo takes the toll <em>instead of yours</em>.
 *
 * <p>It accrues <b>fracture</b> per individual foe (keyed by entity UUID, so it tracks the exact creature that
 * keeps killing you and never spills onto others of its kind). Fracture decays in real time — disengage and a
 * foe's mind recovers — with one exception: once fracture reaches the shatter threshold the foe's mind breaks
 * <b>permanently</b> (canon: Leip Barielle was left "permanently incapacitated"). A shattered foe is recorded
 * in {@link #broken} forever and reduced to a vacant husk: no AI, no target, won't despawn. Because a loop
 * restores entities with their original UUIDs, a shattered foe revived by the rewind comes back with its mind
 * intact in NBT — so {@link #reassertBroken} re-breaks every loaded husk the moment a loop's entity restore
 * finishes, and {@link #tick} keeps re-asserting any nearby broken UUID every few ticks after that.
 *
 * <p>Canon "ineffective against the already-insane" (Echidna, Petra withstood it) is modelled by exempting
 * bosses ({@link #isImmune}) — minds beyond a fracture to break.
 *
 * <p><b>Threading:</b> like {@code SnapshotManager} / {@code EnemyReadManager}, every method runs on the
 * server thread (the death hook, the loop restore, and the tick loop are all server-side), so the plain
 * {@link HashMap}/{@link LinkedHashSet} need no synchronisation.
 */
public final class AggressorManager {

	/** Most fracturing foes tracked at once — a generous backstop so the map stays bounded even if decay is off. */
	private static final int MAX_TRACKED_FOES = 256;
	/** Most shattered husks remembered — broken minds never decay, so cap the set as a runaway backstop. */
	private static final int MAX_BROKEN = 256;

	/** Worsening mind-fracture per foe, keyed by UUID; decays over time (a foe you disengage from recovers). */
	private final Map<String, Double> fracture = new HashMap<>();
	/** Foes whose minds have shattered for good — permanent (does NOT decay), insertion-ordered for FIFO eviction. */
	private final Set<String> broken = new LinkedHashSet<>();

	/** Disk store, bound on server start; null until then. Server-thread access only. */
	private AggressorStore store;
	private int flushTicks;

	// ---- lifecycle -----------------------------------------------------------------------

	/** Bind the disk store on server start and load saved state (clearing any previous world's). */
	public void bind(AggressorStore store) {
		this.store = store;
		this.flushTicks = 0;
		load(store.data());
	}

	/** Serialize current state into the store; Minecraft persists it on save/quit. */
	public void flush() {
		if (store == null) {
			return;
		}
		store.setData(save());
	}

	/** Periodic flush (~30s) for crash safety, plus the real-time decay of fracture. */
	public void tickPersistence(MinecraftServer server) {
		decayFracture();
		if (store == null) {
			return;
		}
		if (++flushTicks >= 600) {
			flushTicks = 0;
			flush();
		}
	}

	/**
	 * Each tick, ease every foe's fracture back toward zero; a foe you stop looping on recovers its mind.
	 * The {@link #broken} set is deliberately untouched — a shattered mind is permanent (canon).
	 */
	private void decayFracture() {
		if (fracture.isEmpty()) {
			return;
		}
		// Respect the master switch: disabling the Aggressor side should FREEZE progress, not silently erode it
		// (mirrors how Enemy Read's decay respects its own flag).
		if (!DomainConfig.get().aggressorSide) {
			return;
		}
		double perTick = DomainConfig.get().aggressorFractureDecayPerMinute / 1200.0; // 60s * 20 ticks
		if (!(perTick > 0.0)) {
			return; // <=0, or NaN/Inf from a hand-edited config (negated guard is NaN-safe)
		}
		Iterator<Map.Entry<String, Double>> it = fracture.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<String, Double> e = it.next();
			double v = e.getValue() - perTick;
			if (v <= 0.0) {
				it.remove(); // a fully-recovered foe is just "unbroken" again
			} else {
				e.setValue(v);
			}
		}
	}

	// ---- the toll inversion (called from SnapshotManager.restore on a loop) ----------------

	/**
	 * Invert this loop's mental toll onto the foe that forced it. Resolves {@code killerUuid} to a live,
	 * non-immune creature; if found, adds a measure of fracture (or, if already shattered, re-asserts the husk)
	 * and returns {@code true} so the caller can grant the player respite. Returns {@code false} when there is
	 * no valid tormentor to take the toll (killer gone, a boss, not a creature) — the player then pays as normal.
	 *
	 * @param anchorLevel any server level; {@code getEntityInAnyDimension} spans dimensions, so the killer is
	 *                    found even if it (or you) crossed worlds.
	 */
	public boolean tryInflict(ServerPlayer player, ServerLevel anchorLevel, UUID killerUuid, double burdenLoad) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.aggressorSide || killerUuid == null || anchorLevel == null) {
			return false;
		}
		Entity e = anchorLevel.getEntityInAnyDimension(killerUuid);
		if (!(e instanceof Mob foe) || !foe.isAlive() || isImmune(foe)) {
			return false;
		}
		fractureOne(player, foe, cfg);
		// …and, canon late-Arc-9, on through the rest of the fight standing around you.
		spreadToGroup(player, foe, cfg);
		return true;
	}

	/**
	 * Apply one return's worth of fracture to a single mind — or re-assert the husk if it has already shattered
	 * (the toll then has nowhere harmful to land, but the inversion still held). The shared body behind both the
	 * killer and every foe {@link #spreadToGroup} reaches, so a group victim answers to exactly the same shatter
	 * threshold, tracking cap and decay as the killer does.
	 */
	private void fractureOne(ServerPlayer player, Mob foe, DomainConfig cfg) {
		String key = foe.getUUID().toString();
		if (broken.contains(key)) {
			enforceBroken(foe);
			return;
		}
		double shatterAt = Math.max(0.5, cfg.aggressorFractureToShatter);
		double now = fracture.getOrDefault(key, 0.0) + Math.max(0.0, cfg.aggressorFracturePerLoop);
		if (now >= shatterAt) {
			shatter(player, foe, key);
			return;
		}
		if (!fracture.containsKey(key) && fracture.size() >= MAX_TRACKED_FOES) {
			evictFaintest();
		}
		fracture.put(key, now);
		manifest(foe, now / shatterAt);
	}

	/**
	 * Spread the inversion from the killer to the other hostiles in the fight — canon: by late Arc 9 Aldebaran
	 * turns Aggressor on several minds at once, in a span so short the outside world barely registers it.
	 *
	 * <p>Scanned around the PLAYER, who has just been returned to the anchor, so this catches the group as it
	 * stood at the checkpoint — the fight you keep redoing. Restricted to {@code Enemy} (hostiles): a villager,
	 * a tamed wolf or a cow standing in the same room is not part of what is tormenting you and must never be
	 * husked. Bosses stay immune, and the count/radius bounds keep one return from flattening a biome.
	 */
	private void spreadToGroup(ServerPlayer player, Mob killer, DomainConfig cfg) {
		if (!cfg.aggressorGroup) {
			return;
		}
		int max = Math.max(0, cfg.aggressorGroupMax);
		double radius = Math.max(0, cfg.aggressorGroupRadius);
		if (max <= 0 || radius <= 0.0) {
			return;
		}
		ServerLevel level = player.level();
		AABB box = player.getBoundingBox().inflate(radius);
		int touched = 0;
		for (Mob mob : level.getEntitiesOfClass(Mob.class, box, Mob::isAlive)) {
			if (touched >= max) {
				break;
			}
			if (mob == killer || !(mob instanceof Enemy) || isImmune(mob)) {
				continue;
			}
			fractureOne(player, mob, cfg);
			touched++;
		}
	}

	/**
	 * The foe's mind frays as fracture climbs toward the shatter point: it momentarily forgets you (drops its
	 * target — the canon "forgot his long-held ambition"), staggers (Slowness/Weakness deepening with progress),
	 * and leaks soul. A brief glow marks WHICH foe is breaking so the inversion is legible.
	 */
	private void manifest(Mob foe, double progress) {
		DomainConfig cfg = DomainConfig.get();
		foe.setTarget(null);
		int amp = (int) Math.min(2, Math.floor(progress * 3.0)); // worsens as it nears shatter
		foe.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 30, amp, false, true, true));
		foe.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 30, amp, false, false, true));
		if (cfg.aggressorCues) {
			foe.addEffect(new MobEffectInstance(MobEffects.GLOWING, 12, 0, false, false, false));
			// The FOE's world, not the player's: the killer is resolved across dimensions, so with
			// dimension travel on it can be fracturing in the Nether while you loop in the overworld —
			// its cues must land where IT stands.
			ServerLevel level = (ServerLevel) foe.level();
			level.sendParticles(ParticleTypes.SCULK_SOUL,
					foe.getX(), foe.getY() + foe.getBbHeight() * 0.8, foe.getZ(),
					(int) (4 + progress * 10), 0.25, 0.4, 0.25, 0.02);
		}
	}

	/** The mind breaks for good: record it permanently, reduce it to a vacant husk, and sound the rift. */
	private void shatter(ServerPlayer player, Mob foe, String key) {
		fracture.remove(key);
		if (!broken.contains(key) && broken.size() >= MAX_BROKEN) {
			// Backstop: forget the oldest husk so the set can't grow unbounded (an old husk is long dead anyway).
			Iterator<String> it = broken.iterator();
			if (it.hasNext()) {
				it.next();
				it.remove();
			}
		}
		broken.add(key);
		enforceBroken(foe);

		DomainConfig cfg = DomainConfig.get();
		// The foe's own world (see manifest) — the shatter must sound where the husk stands.
		ServerLevel level = (ServerLevel) foe.level();
		if (cfg.aggressorCues) {
			level.sendParticles(ParticleTypes.REVERSE_PORTAL,
					foe.getX(), foe.getY() + foe.getBbHeight() * 0.6, foe.getZ(), 60, 0.4, 0.6, 0.4, 0.1);
			level.sendParticles(ParticleTypes.SCULK_SOUL,
					foe.getX(), foe.getY() + foe.getBbHeight() * 0.6, foe.getZ(), 30, 0.3, 0.5, 0.3, 0.05);
			level.playSound(null, foe.getX(), foe.getY(), foe.getZ(),
					SoundEvents.GLASS_BREAK, SoundSource.HOSTILE, 1.0F, 0.6F); // a mind cracking like glass
			level.playSound(null, foe.getX(), foe.getY(), foe.getZ(),
					SoundEvents.WARDEN_HEARTBEAT, SoundSource.HOSTILE, 0.7F, 0.7F);
		}
		if (cfg.flavorText) {
			player.sendSystemMessage(Component.translatable("authority_domain.aggressor.shatter", foe.getName()));
		}
	}

	/**
	 * Reduce a foe to a vacant husk: no target, no attack posture, no AI, and persistence-required so it doesn't
	 * quietly despawn (the ruin lingers). A high Weakness is layered on as defense-in-depth so that even if some
	 * external system re-enables its AI for a tick, it can do nothing meaningful. Idempotent — safe to re-assert.
	 */
	private static void enforceBroken(Mob foe) {
		foe.setTarget(null);
		foe.setAggressive(false);
		foe.setNoAi(true);
		foe.setPersistenceRequired();
		foe.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, 60, 4, false, false, true));
	}

	/**
	 * Re-break every shattered foe that is loaded ANYWHERE, in one pass. Called from the loop restore right
	 * after the entity layers finish: the cube snapshot / revive journal rebuild a mid-window-shattered foe
	 * from its set-time NBT — mind intact — and the distance-gated {@link #tick} pass only reaches husks near
	 * the player, so a restored husk across the Domain (radius up to 256 vs a 24-block scan) would otherwise
	 * fight on until approached. The restore is the one moment every rebuilt foe is guaranteed loaded.
	 */
	public void reassertBroken(ServerLevel anyLevel) {
		if (broken.isEmpty() || anyLevel == null) {
			return;
		}
		// Honour the master switch: with aggressorSide off the side stands down, and it is tick() that
		// actively RELEASES nearby husks (their no-AI state is persistent entity NBT — a loop restores a
		// husk's own husk NBT right back, so mere non-enforcement could never free them). A restore
		// must therefore not re-break them here. The broken record stays frozen for re-enable.
		if (!DomainConfig.get().aggressorSide) {
			return;
		}
		for (String key : broken) {
			UUID id;
			try {
				id = UUID.fromString(key);
			} catch (IllegalArgumentException ignored) {
				continue; // a malformed key (hand-edited save) names no entity to re-assert
			}
			Entity e = anyLevel.getEntityInAnyDimension(id);
			if (e instanceof Mob mob && mob.isAlive()) {
				enforceBroken(mob);
			}
		}
	}

	/**
	 * Every 5 ticks, pin the husk state on any nearby shattered foe — or, with {@code aggressorSide} OFF,
	 * actively RELEASE it (wake its AI) so the master switch can genuinely undo the feature's effects. A
	 * loop restores entities from their set-time NBT — with their minds intact — so without the pinning a
	 * revived husk would wake up whole ({@link #reassertBroken} covers the restore moment itself; this
	 * keeps the state pinned afterwards). Cheap and self-gating (does nothing while no minds are broken).
	 */
	public void tick(ServerPlayer player) {
		if (broken.isEmpty() || player.isSpectator()) {
			return;
		}
		if (player.tickCount % 5 != 0) {
			return;
		}
		DomainConfig cfg = DomainConfig.get();
		// Master switch off = the side stands down FOR REAL: the husk state (NoAi) lives in persistent
		// entity NBT, so merely skipping enforcement would leave permanent statue mobs with nothing to
		// ever free them (a loop restores a husk's own husk NBT right back; a husk outside the cube is
		// never restored at all). Actively RELEASE nearby husks instead — while keeping the broken
		// record frozen, so re-enabling the side re-asserts their ruin.
		boolean dormant = !cfg.aggressorSide;
		ServerLevel level = player.level();
		double range = Math.max(4, cfg.enemyReadScanRange); // shares Enemy Read's "foe scan range" knob
		AABB box = player.getBoundingBox().inflate(range);
		for (Mob mob : level.getEntitiesOfClass(Mob.class, box, Mob::isAlive)) {
			if (!broken.contains(mob.getUUID().toString())) {
				continue;
			}
			if (dormant) {
				if (mob.isNoAi()) {
					// Wake the statue. persistence-required is left in place (no public un-setter) — the
					// released mob simply never despawns, a far smaller leak than an unkillable freeze.
					mob.setNoAi(false);
				}
				continue;
			}
			enforceBroken(mob);
			if (cfg.aggressorCues && player.tickCount % 20 == 0) {
				level.sendParticles(ParticleTypes.SOUL,
						mob.getX(), mob.getY() + mob.getBbHeight(), mob.getZ(), 2, 0.2, 0.2, 0.2, 0.0);
			}
		}
	}

	// ---- lookups -------------------------------------------------------------------------

	/** Canon "ineffective against the already-insane": bosses are minds beyond a fracture to break. */
	private static boolean isImmune(Mob foe) {
		if (!DomainConfig.get().aggressorImmuneBosses) {
			return false;
		}
		EntityType<?> t = foe.getType();
		return t == EntityType.ENDER_DRAGON || t == EntityType.WITHER
				|| t == EntityType.WARDEN || t == EntityType.ELDER_GUARDIAN;
	}

	/** Current fracture for one foe (by UUID key); 0 if untouched. Drives /matrix diagnose. */
	public double fractureOf(String key) {
		return fracture.getOrDefault(key, 0.0);
	}

	/** Whether this foe's mind has shattered for good. */
	public boolean isBroken(String key) {
		return broken.contains(key);
	}

	/** Drop the single least-fractured foe — the backstop when the tracking map is full (see {@link #tryInflict}). */
	private void evictFaintest() {
		String faintest = null;
		double min = Double.MAX_VALUE;
		for (Map.Entry<String, Double> e : fracture.entrySet()) {
			if (e.getValue() < min) {
				min = e.getValue();
				faintest = e.getKey();
			}
		}
		if (faintest != null) {
			fracture.remove(faintest);
		}
	}

	// ---- persistence (de)serialization ---------------------------------------------------

	private void load(CompoundTag root) {
		fracture.clear();
		broken.clear();
		CompoundTag fr = root.getCompoundOrEmpty("fracture");
		for (String key : fr.keySet()) {
			// Coerce a corrupt (NaN/Infinity) value to absent on load: decay can never remove a non-finite entry.
			double v = fr.getDoubleOr(key, 0.0);
			if (Double.isFinite(v) && v > 0.0) {
				fracture.put(key, v);
			}
		}
		// Rebuild the shatter ORDER, not just the membership: CompoundTag's backing map is hash-ordered,
		// so iterating br.keySet() directly would reload the husks in arbitrary order — and the FIFO
		// eviction at MAX_BROKEN would then discard an ARBITRARY husk (possibly the newest, still-active
		// one) instead of the oldest. Each key's double value is its insertion index (see save); legacy
		// saves wrote 1.0 for all, and the stable sort keeps their (already arbitrary) order unchanged.
		CompoundTag br = root.getCompoundOrEmpty("broken");
		List<Map.Entry<String, Double>> ordered = new ArrayList<>();
		for (String key : br.keySet()) {
			ordered.add(Map.entry(key, br.getDoubleOr(key, 1.0)));
		}
		ordered.sort(Map.Entry.comparingByValue());
		// An over-cap tag (hand-edited save, or a cap lowered between versions) keeps the NEWEST entries:
		// dropping the oldest matches the runtime eviction policy, while truncating at the cap from the
		// front would discard exactly the most recently shattered — most likely still-active — husks.
		int skip = Math.max(0, ordered.size() - MAX_BROKEN);
		for (int i = skip; i < ordered.size(); i++) {
			broken.add(ordered.get(i).getKey());
		}
	}

	private CompoundTag save() {
		CompoundTag fr = new CompoundTag();
		for (Map.Entry<String, Double> e : fracture.entrySet()) {
			fr.putDouble(e.getKey(), e.getValue());
		}
		// UUID -> insertion index (same double encoding as fracture), so load() can rebuild the
		// LinkedHashSet's shatter order and keep the oldest-husk-first eviction honest across a relog.
		CompoundTag br = new CompoundTag();
		int order = 0;
		for (String key : broken) {
			br.putDouble(key, ++order);
		}
		CompoundTag root = new CompoundTag();
		root.put("fracture", fr);
		root.put("broken", br);
		return root;
	}
}

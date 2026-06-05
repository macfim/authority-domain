package com.authority.domain.snapshot;

import java.util.List;

import com.authority.domain.config.DomainConfig;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Difficulty;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;

/**
 * The "harder world": extra hostiles spawned near you as you explore so dangerous groups form, and
 * the empowerment of the foes you anchor a Matrix on. Extracted from {@link SnapshotManager} — none
 * of it touches the loop's snapshot state, it just makes the world the loop refights worth fearing.
 */
final class WorldDifficulty {
	/** The roster of hostiles the harder world spawns (all daylight-safe under the dark gate). */
	private static final List<EntityType<? extends Monster>> HOSTILE_ROSTER = List.of(
			EntityType.ZOMBIE, EntityType.SKELETON, EntityType.SPIDER, EntityType.WITCH);

	/** How far from the player to place a density spawn, and how wide to count nearby hostiles for the cap. */
	private static final int DENSER_SPAWN_RANGE = 20;
	private static final int DENSER_COUNT_RANGE = 28;

	private WorldDifficulty() {
	}

	/**
	 * Spawn extra hostiles near the player in dark, valid spots. ORDINARY mobs — once you {@code /matrix
	 * set} on a group, the loop refights that same group each death. Runs every ~40 ticks, honours a
	 * Peaceful world, and keeps a lit refuge / daylight safe via the dark gate in {@link #isSpawnable}.
	 */
	static void tickDenserSpawns(ServerPlayer player) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.denserSpawns || player.tickCount % 40 != 0) {
			return;
		}
		if (player.isCreative() || player.isSpectator()) {
			return; // don't spawn hostiles around a builder/observer who can't fight the loop anyway
		}
		ServerLevel level = player.level();
		if (level.getDifficulty() == Difficulty.PEACEFUL) {
			return; // a peaceful world means no monsters — honour that
		}
		AABB nearby = player.getBoundingBox().inflate(DENSER_COUNT_RANGE);
		if (level.getEntitiesOfClass(Monster.class, nearby, Monster::isAlive).size() >= cfg.denserSpawnsMax) {
			return; // enough threats around already
		}
		RandomSource rng = level.getRandom();
		BlockPos origin = player.blockPosition();
		for (int attempt = 0; attempt < 8; attempt++) {
			int dx = rng.nextInt(DENSER_SPAWN_RANGE * 2 + 1) - DENSER_SPAWN_RANGE;
			int dz = rng.nextInt(DENSER_SPAWN_RANGE * 2 + 1) - DENSER_SPAWN_RANGE;
			if (dx * dx + dz * dz < 64) {
				continue; // keep them at least ~8 blocks off so nothing pops in your face
			}
			for (int dy = 1; dy >= -4; dy--) {
				BlockPos spot = new BlockPos(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
				if (isSpawnable(level, spot)) {
					pickHostile(rng).spawn(level, spot, EntitySpawnReason.EVENT);
					return;
				}
			}
		}
	}

	/**
	 * Inside an armed Domain, empower the foes you anchored on — Strength + Speed + Health Boost,
	 * re-applied each scan so a mob that leaves the Domain sheds the buffs within seconds. Runs every
	 * 40 ticks (~2s).
	 */
	static void empowerDomainMobs(ServerPlayer player, AABB cube, DomainConfig cfg) {
		if (!cfg.strongerMobs || cfg.mobStrength < 1 || player.tickCount % 40 != 0) {
			return;
		}
		if (player.isCreative() || player.isSpectator()) {
			return; // no point empowering the Domain's foes for a non-survival player
		}
		ServerLevel level = player.level();
		for (Monster mob : level.getEntitiesOfClass(Monster.class, cube, Monster::isAlive)) {
			empower(mob, cfg.mobStrength);
		}
	}

	/**
	 * Empower a mob: Strength, Speed and Health Boost, scaled by {@code tier} and clamped so no config
	 * value can make a mob unsurvivable. The buffs are short and re-applied on every scan while the mob
	 * is inside the Domain, so one that strays out sheds them within seconds. No particles — a felt
	 * difficulty, not a visual one.
	 */
	private static void empower(Monster mob, int tier) {
		int amp = Math.min(tier - 1, 4);
		if (amp < 0) {
			return;
		}
		int dur = 100; // ~5s: comfortably longer than the 40-tick (2s) scan that refreshes it
		boolean fresh = !mob.hasEffect(MobEffects.HEALTH_BOOST);
		float before = mob.getMaxHealth();
		mob.addEffect(new MobEffectInstance(MobEffects.STRENGTH, dur, amp, false, false, false));
		mob.addEffect(new MobEffectInstance(MobEffects.SPEED, dur, amp, false, false, false));
		mob.addEffect(new MobEffectInstance(MobEffects.HEALTH_BOOST, dur, amp, false, false, false));
		if (fresh) {
			// Grant ONLY the new bonus hearts — never a full heal. Adding the max-health delta tops up
			// the freshly-added Health Boost capacity without erasing damage you've already dealt, so a
			// mob you've whittled down doesn't snap back to full when the 2s empower scan first hits it.
			float bonus = mob.getMaxHealth() - before;
			if (bonus > 0) {
				mob.setHealth(Math.min(mob.getMaxHealth(), mob.getHealth() + bonus));
			}
		}
	}

	/** Pick a hostile from the roster; creepers join the pool only when {@code denserSpawnsCreepers} is on. */
	private static EntityType<? extends Monster> pickHostile(RandomSource rng) {
		int bound = HOSTILE_ROSTER.size() + (DomainConfig.get().denserSpawnsCreepers ? 1 : 0);
		int idx = rng.nextInt(bound);
		return idx < HOSTILE_ROSTER.size() ? HOSTILE_ROSTER.get(idx) : EntityType.CREEPER;
	}

	/** A spot a mob can stand in: clear body + head, solid floor, no fluid, and dark enough to spawn. */
	private static boolean isSpawnable(ServerLevel level, BlockPos spot) {
		BlockState body = level.getBlockState(spot);
		BlockState head = level.getBlockState(spot.above());
		BlockState floor = level.getBlockState(spot.below());
		if (body.blocksMotion() || head.blocksMotion() || !floor.blocksMotion()) {
			return false;
		}
		if (!body.getFluidState().isEmpty() || !head.getFluidState().isEmpty()) {
			return false;
		}
		return level.getMaxLocalRawBrightness(spot) <= 7;
	}
}

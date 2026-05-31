package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;
import com.authority.domain.journal.BlockJournal;
import com.authority.domain.journal.EntityReviveJournal;
import com.authority.domain.persist.MatrixStore;
import com.authority.domain.world.WorldStateSnapshot;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * Stores each player's active Matrix and performs the loop-back on death — restoring the player,
 * the world's blocks/containers (every dimension), the entities, and time/weather to the anchored
 * moment, with a configurable toll for each forced redo.
 */
public final class SnapshotManager {
	/** Built-in default Domain radius (the leash half-extent); overridden by config + /matrix radius. */
	public static final int DEFAULT_RADIUS = 48;

	/** Current configurable Domain radius; applies to the next /matrix set. */
	private int radius = DEFAULT_RADIUS;

	private final Map<UUID, PlayerSnapshot> snapshots = new HashMap<>();
	private final Map<UUID, EntitySnapshot> entities = new HashMap<>();
	private final Map<UUID, ContainerSnapshot> containers = new HashMap<>();
	private final Map<UUID, WorldStateSnapshot> worldState = new HashMap<>();
	/** How many times each Matrix has looped back (deaths returned), shown so you needn't count. */
	private final Map<UUID, Integer> loops = new HashMap<>();
	/**
	 * Accumulating MENTAL burden per Matrix — rises with each loop and slowly recovers in real time
	 * (see {@link #decayBurden}). The rewind toll scales off this, NOT the raw loop count: a panicked
	 * flurry of deaths stacks the burden high (heavy toll), while spacing them out lets it ease.
	 */
	private final Map<UUID, Double> burden = new HashMap<>();
	/** Last death cause per player, shown on the next loop ("you remember dying to…"). */
	private final Map<UUID, Component> lastDeath = new HashMap<>();
	/** Remaining ticks to render the full Domain outline for (set by /matrix show). */
	private final Map<UUID, Integer> showTicks = new HashMap<>();
	/** Players whose death was vetoed this tick; their loop restore runs at end-of-tick. */
	private final Set<UUID> pendingLoop = new HashSet<>();

	/** Disk-backed persistence, bound on server start; null until then. */
	private MatrixStore store;
	private int flushTicks;

	/** Apply the configured default radius (called once after the config loads). */
	public void initRadiusFromConfig() {
		setRadius(DomainConfig.get().defaultRadius);
	}

	/** Anchor the Matrix: snapshot the player + (optionally) entities + time/weather, and ARM the journals. */
	public void capture(ServerPlayer player) {
		UUID id = player.getUUID();
		ServerLevel level = player.level();
		DomainConfig cfg = DomainConfig.get();

		snapshots.put(id, PlayerSnapshot.capture(player, radius));
		if (cfg.rewindEntities) {
			entities.put(id, EntitySnapshot.capture(level, domainCube(player.blockPosition(), radius)));
		} else {
			entities.remove(id);
		}
		if (cfg.rewindContainers) {
			containers.put(id, ContainerSnapshot.capture(level, player.blockPosition(), radius));
		} else {
			containers.remove(id);
		}
		if (cfg.rewindTime || cfg.rewindWeather) {
			worldState.put(id, WorldStateSnapshot.capture(level));
		} else {
			worldState.remove(id);
		}
		loops.put(id, 0); // a fresh anchor starts a fresh loop count
		burden.put(id, 0.0); // …and a clear mind
		lastDeath.remove(id);
		showTicks.remove(id);

		// Single-player has one Matrix; drop any stale entries left by old (different-UUID) sessions.
		MinecraftServer server = level.getServer();
		if (server != null && server.isSingleplayer() && !server.isPublished()) {
			retainOnly(id);
		}

		// Begin journaling block changes (every dimension) and entity deaths until the loop or clear.
		BlockJournal.arm();
		EntityReviveJournal.arm();
		flush(level.registryAccess());
	}

	/** Single-player: collapse all per-player maps down to just this one Matrix. */
	private void retainOnly(UUID keep) {
		Set<UUID> only = Set.of(keep);
		snapshots.keySet().retainAll(only);
		entities.keySet().retainAll(only);
		containers.keySet().retainAll(only);
		worldState.keySet().retainAll(only);
		loops.keySet().retainAll(only);
		burden.keySet().retainAll(only);
		lastDeath.keySet().retainAll(only);
		showTicks.keySet().retainAll(only);
		pendingLoop.retainAll(only);
	}

	public void clear(ServerPlayer player) {
		UUID id = player.getUUID();
		snapshots.remove(id);
		entities.remove(id);
		containers.remove(id);
		worldState.remove(id);
		loops.remove(id);
		burden.remove(id);
		lastDeath.remove(id);
		showTicks.remove(id);
		pendingLoop.remove(id);
		BlockJournal.disarm();
		EntityReviveJournal.disarm();
		flush(player.level().registryAccess());
	}

	/** Mark that this player's loop is scheduled to run at end-of-tick (the death was vetoed). */
	public void markPendingLoop(ServerPlayer player) {
		pendingLoop.add(player.getUUID());
	}

	/** Returns true (and clears the flag) if a loop restore is scheduled for this player. */
	public boolean consumePendingLoop(ServerPlayer player) {
		return pendingLoop.remove(player.getUUID());
	}

	/** Remember what killed the player, to whisper it back on the next loop. */
	public void rememberDeath(ServerPlayer player, DamageSource source) {
		if (DomainConfig.get().rememberDeathCause) {
			lastDeath.put(player.getUUID(), source.getLocalizedDeathMessage(player));
		}
	}

	public int getRadius() {
		return radius;
	}

	/** Set the Domain radius (clamped 8..256), used for the next /matrix set. */
	public void setRadius(int blocks) {
		this.radius = Math.max(8, Math.min(256, blocks));
	}

	/**
	 * The Domain cube as an AABB, expanded by 1 on the max corner so it spans the full inclusive
	 * (2*radius+1)^3 block volume. Derived from the Matrix anchor so capture and restore match.
	 */
	private static AABB domainCube(BlockPos center, int radius) {
		return new AABB(
				center.getX() - radius, center.getY() - radius, center.getZ() - radius,
				center.getX() + radius + 1, center.getY() + radius + 1, center.getZ() + radius + 1);
	}

	public boolean hasMatrix(ServerPlayer player) {
		return snapshots.containsKey(player.getUUID());
	}

	/** True when the player has a Matrix AND is inside its Domain (loops are unlimited). */
	public boolean shouldLoop(ServerPlayer player) {
		PlayerSnapshot snap = snapshots.get(player.getUUID());
		return snap != null && isInsideDomain(player, snap);
	}

	/** Whether the player is physically within the Domain cube of this snapshot, same dimension. */
	private boolean isInsideDomain(ServerPlayer player, PlayerSnapshot snap) {
		if (!player.level().dimension().equals(snap.dimension)) {
			return false;
		}
		return Math.abs(player.getX() - snap.x) <= snap.radius
				&& Math.abs(player.getY() - snap.y) <= snap.radius
				&& Math.abs(player.getZ() - snap.z) <= snap.radius;
	}

	/**
	 * Every tick: enforce the leash (stray too far in the anchor dimension → collapse) and render the
	 * boundary as you near the edge. Travelling to another dimension no longer collapses the Matrix
	 * when {@code allowDimensionTravel} is on.
	 */
	public void tickBoundary(ServerPlayer player) {
		PlayerSnapshot snap = snapshots.get(player.getUUID());
		if (snap == null) {
			return;
		}
		DomainConfig cfg = DomainConfig.get();
		boolean sameDim = player.level().dimension().equals(snap.dimension);

		if (sameDim) {
			double worst = Math.max(Math.abs(player.getX() - snap.x),
					Math.max(Math.abs(player.getY() - snap.y), Math.abs(player.getZ() - snap.z)));
			if (worst > snap.radius) {
				clear(player);
				player.sendSystemMessage(Component.literal("§cStrayed too far — Matrix lost"), true);
				return;
			}
			if (cfg.boundaryParticles && (snap.radius - worst) <= cfg.boundaryWarnDistance
					&& player.tickCount % 4 == 0) {
				spawnBoundaryCurtain(player.level(), snap, player);
				player.sendSystemMessage(Component.literal("§5The Domain strains against you…"), true);
			}
		} else if (!cfg.allowDimensionTravel) {
			clear(player);
			player.sendSystemMessage(Component.literal("§cLeft the dimension — Matrix lost"), true);
			return;
		}

		// /matrix show: trace the full Domain outline for a few seconds so you can see its bounds.
		Integer remaining = showTicks.get(player.getUUID());
		if (remaining != null && remaining > 0) {
			if (sameDim && remaining % 3 == 0) {
				spawnDomainWireframe(player.level(), snap);
			}
			int next = remaining - 1;
			if (next <= 0) {
				showTicks.remove(player.getUUID());
			} else {
				showTicks.put(player.getUUID(), next);
			}
		}

		// The Domain is a trial: while you stand inside it, empower its mobs and conjure fresh threats.
		if (sameDim) {
			tickDomainTrial(player, snap, cfg);
		}
	}

	/**
	 * The roster of threats the Domain conjures inside its bounds (all daylight-safe under the dark gate).
	 * Creepers are left out by default — they crater the base on a run you survive, and the rewind only
	 * undoes that if a loop actually fires — and rejoin the pool via {@code trialAllowCreepers}.
	 */
	private static final List<EntityType<? extends Monster>> TRIAL_MOBS = List.of(
			EntityType.ZOMBIE, EntityType.SKELETON, EntityType.SPIDER, EntityType.WITCH);

	/**
	 * The Domain as a proving ground: while a Matrix is armed and you stand inside it, every hostile in
	 * the cube is empowered and a fresh threat is conjured — but only where it's dark enough for a
	 * natural spawn, so a lit refuge stays safe and nothing burns in daylight. This is what gives the
	 * loop its stakes: you anchor a Matrix to attempt something that should kill you, and the rewind
	 * lets you keep trying.
	 *
	 * <p>The rewind leaves nothing behind: conjured mobs still in the cube are removed by the entity
	 * rewind, ones you killed are tagged so {@link EntityReviveJournal} never resurrects them, and the
	 * buffs are short and re-applied each scan so a mob that strays out of the Domain sheds them within
	 * seconds. Because that cleanup rides on the entity rewind, the trial only runs when
	 * {@code rewindEntities} is on. Runs every 40 ticks (~2s).
	 */
	private void tickDomainTrial(ServerPlayer player, PlayerSnapshot snap, DomainConfig cfg) {
		if (!cfg.domainTrial || (!cfg.trialStrongerMobs && !cfg.trialExtraSpawns)) {
			return;
		}
		if (!cfg.rewindEntities) {
			return; // the trial conjures mobs; without the entity rewind, a loop wouldn't wipe them
		}
		if (player.tickCount % 40 != 0) {
			return;
		}
		ServerLevel level = player.level();
		AABB cube = domainCube(BlockPos.containing(snap.x, snap.y, snap.z), snap.radius);
		List<Monster> mobs = level.getEntitiesOfClass(Monster.class, cube, Monster::isAlive);

		if (cfg.trialStrongerMobs) {
			for (Monster mob : mobs) {
				empower(mob, cfg.trialMobStrength);
			}
		}
		if (cfg.trialExtraSpawns && mobs.size() < cfg.trialMaxMobs) {
			Monster spawned = conjureThreat(level, player, snap);
			if (spawned != null && cfg.trialStrongerMobs) {
				empower(spawned, cfg.trialMobStrength);
			}
		}
	}

	/**
	 * Empower a Domain mob: Strength (harder hits), Speed (harder to flee), and Health Boost (tankier),
	 * scaled by {@code tier} and clamped so no config value can make a mob unsurvivable. The buffs are
	 * short and re-applied on every scan while the mob is inside the Domain, so one that strays out
	 * sheds them within seconds and never carries Domain power past a loop. No particles — a felt
	 * difficulty, not a visual one.
	 */
	private static void empower(Monster mob, int tier) {
		int amp = Math.min(tier - 1, 4);
		if (amp < 0) {
			return;
		}
		int dur = 100; // ~5s: comfortably longer than the 40-tick (2s) scan that refreshes it
		boolean fresh = !mob.hasEffect(MobEffects.HEALTH_BOOST);
		mob.addEffect(new MobEffectInstance(MobEffects.STRENGTH, dur, amp, false, false, false));
		mob.addEffect(new MobEffectInstance(MobEffects.SPEED, dur, amp, false, false, false));
		mob.addEffect(new MobEffectInstance(MobEffects.HEALTH_BOOST, dur, amp, false, false, false));
		if (fresh) {
			mob.setHealth(mob.getMaxHealth()); // fill the new bonus hearts once, not every scan
		}
	}

	/**
	 * Try to conjure one fresh hostile inside the Domain — near the player but at least ~6 blocks off, on
	 * a solid floor with head-room, in a spot dark enough for a natural spawn. The search window scales
	 * with the Domain radius so small Domains still get threats, and the mob is tagged so the revive
	 * journal won't resurrect it after a loop. Returns the mob, or null if no valid spot turned up.
	 */
	private Monster conjureThreat(ServerLevel level, ServerPlayer player, PlayerSnapshot snap) {
		RandomSource rng = level.getRandom();
		BlockPos origin = player.blockPosition();
		int r = snap.radius;
		int range = Math.max(6, Math.min(20, r)); // keep the ~6-block min distance feasible at small radii
		for (int attempt = 0; attempt < 8; attempt++) {
			int dx = rng.nextInt(range * 2 + 1) - range;
			int dz = rng.nextInt(range * 2 + 1) - range;
			if (dx * dx + dz * dz < 36) {
				continue; // keep them at least ~6 blocks away
			}
			int bx = origin.getX() + dx;
			int bz = origin.getZ() + dz;
			if (Math.abs(bx - snap.x) > r || Math.abs(bz - snap.z) > r) {
				continue; // stay inside the Domain cube
			}
			for (int dy = 1; dy >= -4; dy--) {
				int by = origin.getY() + dy;
				if (Math.abs(by - snap.y) > r) {
					continue;
				}
				BlockPos spot = new BlockPos(bx, by, bz);
				if (isSpawnable(level, spot)) {
					Monster mob = pickTrialMob(rng).spawn(level, spot, EntitySpawnReason.EVENT);
					if (mob != null) {
						mob.addTag(EntityReviveJournal.TRIAL_TAG);
					}
					return mob;
				}
			}
		}
		return null;
	}

	/** Pick a threat from the roster; creepers join the pool only when {@code trialAllowCreepers} is on. */
	private static EntityType<? extends Monster> pickTrialMob(RandomSource rng) {
		int bound = TRIAL_MOBS.size() + (DomainConfig.get().trialAllowCreepers ? 1 : 0);
		int idx = rng.nextInt(bound);
		return idx < TRIAL_MOBS.size() ? TRIAL_MOBS.get(idx) : EntityType.CREEPER;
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

	/** Begin a ~5s render of the full Domain outline. Returns false if there's no Matrix to reveal. */
	public boolean showBoundary(ServerPlayer player) {
		if (!snapshots.containsKey(player.getUUID())) {
			return false;
		}
		showTicks.put(player.getUUID(), 100);
		return true;
	}

	/** Trace the 12 edges of the Domain cube with END_ROD particles — a clean, visible wireframe. */
	private static void spawnDomainWireframe(ServerLevel level, PlayerSnapshot snap) {
		double r = snap.radius;
		double minX = snap.x - r;
		double minY = snap.y - r;
		double minZ = snap.z - r;
		double maxX = snap.x + r;
		double maxY = snap.y + r;
		double maxZ = snap.z + r;
		// ~24 points per edge regardless of radius, so the outline reads cleanly without flooding.
		double step = Math.max(1.0, (2.0 * r) / 24.0);

		// Edges running along X (the four (y,z) corners).
		for (double[] yz : new double[][] { { minY, minZ }, { minY, maxZ }, { maxY, minZ }, { maxY, maxZ } }) {
			for (double x = minX; x <= maxX; x += step) {
				edgePoint(level, x, yz[0], yz[1]);
			}
		}
		// Edges running along Y (the four (x,z) corners).
		for (double[] xz : new double[][] { { minX, minZ }, { minX, maxZ }, { maxX, minZ }, { maxX, maxZ } }) {
			for (double y = minY; y <= maxY; y += step) {
				edgePoint(level, xz[0], y, xz[1]);
			}
		}
		// Edges running along Z (the four (x,y) corners).
		for (double[] xy : new double[][] { { minX, minY }, { minX, maxY }, { maxX, minY }, { maxX, maxY } }) {
			for (double z = minZ; z <= maxZ; z += step) {
				edgePoint(level, xy[0], xy[1], z);
			}
		}
	}

	private static void edgePoint(ServerLevel level, double x, double y, double z) {
		level.sendParticles(ParticleTypes.END_ROD, x, y, z, 1, 0.0, 0.0, 0.0, 0.0);
	}

	/** Spawn a curtain of particles along the nearest Domain face, so you can see the edge. */
	private static void spawnBoundaryCurtain(ServerLevel level, PlayerSnapshot snap, ServerPlayer player) {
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

	/**
	 * A death that was not looped — the player died beyond the Domain's reach (outside the radius or
	 * in another dimension). The Authority could not reach them, so the Matrix collapses with them.
	 */
	public void onRealDeath(ServerPlayer player) {
		if (snapshots.containsKey(player.getUUID())) {
			clear(player);
			player.sendSystemMessage(Component.literal("§4Died outside the Domain — Matrix lost"), true);
		}
	}

	/**
	 * Loop back to the Matrix in strict order — world blocks/containers (every dimension), then
	 * entities (cube + revive any creatures killed elsewhere), then time/weather, then the player.
	 * Finally exact the price: the rewind toll, an optional XP toll, and a sensory cue.
	 */
	public void restore(ServerPlayer player) {
		UUID id = player.getUUID();
		PlayerSnapshot snap = snapshots.get(id);
		if (snap == null) {
			return;
		}
		ServerLevel level = player.level();
		MinecraftServer server = level.getServer();
		DomainConfig cfg = DomainConfig.get();
		ServerLevel anchorLevel = server != null ? server.getLevel(snap.dimension) : level;
		if (anchorLevel == null) {
			anchorLevel = level;
		}

		if (cfg.rewindBlocks && server != null) {
			BlockJournal.restoreAll(server);
		}
		if (cfg.rewindContainers) {
			ContainerSnapshot cont = containers.get(id);
			if (cont != null) {
				cont.restore(anchorLevel); // after blocks: the host containers exist again
			}
		}
		if (cfg.rewindEntities) {
			EntitySnapshot entity = entities.get(id);
			if (entity != null) {
				entity.restore(anchorLevel, domainCube(BlockPos.containing(snap.x, snap.y, snap.z), snap.radius));
			}
			if (server != null) {
				EntityReviveJournal.reviveAll(server);
			}
		}
		WorldStateSnapshot world = worldState.get(id);
		if (world != null && (cfg.rewindTime || cfg.rewindWeather)) {
			world.restore(anchorLevel, cfg.rewindTime, cfg.rewindWeather);
		}
		snap.restore(player);

		// Tally this return, add a death's weight to the mental burden, then exact the price.
		loops.merge(id, 1, Integer::sum);
		double load = burden.merge(id, 1.0, Double::sum);
		applyRewindToll(player, load);
		if (cfg.xpTollLevels > 0) {
			player.giveExperienceLevels(-cfg.xpTollLevels);
		}
		playLoopCue(player);

		Component death = lastDeath.get(id);
		if (death != null && cfg.rememberDeathCause) {
			player.sendSystemMessage(Component.literal("§7You remember: §8").append(death), true);
		}
	}

	/**
	 * The price of the redo is the weight of the MENTAL burden — faithful to how Aldebaran describes
	 * his Domain (a mental weight, NOT Subaru's Witch-miasma; and no cap on loops). It scales off the
	 * ACCUMULATED burden, not the raw loop count: each death adds a unit and the burden recovers
	 * slowly in real time ({@link #decayBurden}). So a panicked flurry of deaths stacks it high —
	 * disorientation deepens and dread (Darkness) sets in, short at first and lengthening — while
	 * deaths spaced out by calm, surviving play keep it light.
	 */
	private void applyRewindToll(ServerPlayer player, double load) {
		DomainConfig cfg = DomainConfig.get();
		if (!cfg.rewindToll) {
			return;
		}
		// Disorientation from the first loop on: brief, deepening with the burden (cap 12s).
		int nauseaSeconds = (int) Math.min(3.0 + (load - 1.0), 12.0);
		player.addEffect(new MobEffectInstance(MobEffects.NAUSEA, nauseaSeconds * 20, 0, false, false, true));
		// Dread only begins once the burden mounts, then starts as a flicker and grows (cap 14s).
		double darknessAt = Math.max(1, cfg.tollDarknessAfterLoops);
		if (load >= darknessAt) {
			int darknessSeconds = (int) Math.min((load - darknessAt) * 2.0 + 2.0, 14.0);
			player.addEffect(new MobEffectInstance(MobEffects.DARKNESS, darknessSeconds * 20, 0, false, false, true));
		}
	}

	/** A whoosh + reverse-portal burst so the rewind has a sensory beat. */
	private void playLoopCue(ServerPlayer player) {
		if (!DomainConfig.get().loopCue) {
			return;
		}
		ServerLevel level = player.level();
		level.playSound(null, player.getX(), player.getY(), player.getZ(),
				SoundEvents.ENDERMAN_TELEPORT, SoundSource.PLAYERS, 0.7F, 0.6F);
		level.sendParticles(ParticleTypes.REVERSE_PORTAL,
				player.getX(), player.getY() + 1.0, player.getZ(), 40, 0.4, 0.8, 0.4, 0.05);
	}

	public String status(ServerPlayer player) {
		PlayerSnapshot snap = snapshots.get(player.getUUID());
		if (snap == null) {
			return "§7No Matrix set. Use §f/matrix set§7 to anchor your Domain.";
		}
		int looped = loops.getOrDefault(player.getUUID(), 0);
		double load = burden.getOrDefault(player.getUUID(), 0.0);
		return String.format(
				"§dMatrix §7at [%.0f, %.0f, %.0f] in %s, Domain radius %d. §f%d§7 loop%s so far. §8(burden %.1f)",
				snap.x, snap.y, snap.z, snap.dimension.identifier(), snap.radius,
				looped, looped == 1 ? "" : "s", load);
	}

	/**
	 * Single-player robustness: a player's UUID can differ between launches (dev client uses a random
	 * {@code Player###} name; offline/renamed accounts change too), which would orphan the UUID-keyed
	 * Matrix. Single-player has one human, so on join we adopt any orphaned saved Matrix.
	 */
	public void onPlayerJoin(MinecraftServer server, ServerPlayer player) {
		UUID id = player.getUUID();
		if (snapshots.containsKey(id) || snapshots.isEmpty()) {
			return;
		}
		if (!server.isSingleplayer() || server.isPublished()) {
			return;
		}
		UUID orphan = snapshots.keySet().iterator().next();
		rekey(orphan, id);
		AuthorityDomain.LOGGER.info(
				"[Authority: Domain] Re-bound a saved Matrix to the current player (UUID changed across relaunch): {} -> {}.",
				orphan, id);
		flush(server.registryAccess());
	}

	/** Move every per-player Matrix entry from one UUID to another (used when adopting an orphan). */
	private void rekey(UUID from, UUID to) {
		if (from.equals(to)) {
			return;
		}
		moveEntry(snapshots, from, to);
		moveEntry(entities, from, to);
		moveEntry(containers, from, to);
		moveEntry(worldState, from, to);
		moveEntry(loops, from, to);
		moveEntry(burden, from, to);
		moveEntry(lastDeath, from, to);
		if (pendingLoop.remove(from)) {
			pendingLoop.add(to);
		}
	}

	private static <V> void moveEntry(Map<UUID, V> map, UUID from, UUID to) {
		V value = map.remove(from);
		if (value != null) {
			map.put(to, value);
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	/** Bind the disk store on server start and repopulate any saved Matrix. */
	public void bindStore(MatrixStore store, HolderLookup.Provider provider) {
		this.store = store;
		for (MatrixStore.MatrixData md : store.matrices()) {
			try {
				UUID id = md.owner();
				snapshots.put(id, PlayerSnapshot.fromTag(provider, md.player()));
				entities.put(id, EntitySnapshot.fromTag(provider, md.entities()));
				containers.put(id, ContainerSnapshot.fromTag(provider, md.containers()));
				worldState.put(id, WorldStateSnapshot.fromTag(provider, md.world()));
				loops.put(id, md.loops());
				burden.put(id, md.burden());
				BlockJournal.loadFrom(provider, md.journal());
			} catch (Exception ex) {
				AuthorityDomain.LOGGER.error(
						"[Authority: Domain] Could not load a saved Matrix (incompatible data?); dropping it.", ex);
			}
		}
	}

	/** Serialize the current Matrix state into the store; Minecraft persists it on save/quit. */
	public void flush(HolderLookup.Provider provider) {
		if (store == null) {
			return;
		}
		List<MatrixStore.MatrixData> list = new ArrayList<>();
		CompoundTag journalTag = BlockJournal.toTag(provider);
		for (Map.Entry<UUID, PlayerSnapshot> e : snapshots.entrySet()) {
			UUID id = e.getKey();
			EntitySnapshot ent = entities.get(id);
			ContainerSnapshot cont = containers.get(id);
			WorldStateSnapshot world = worldState.get(id);
			list.add(new MatrixStore.MatrixData(
					id,
					e.getValue().toTag(provider),
					ent != null ? ent.toTag(provider) : new CompoundTag(),
					world != null ? world.toTag(provider) : new CompoundTag(),
					journalTag,
					loops.getOrDefault(id, 0),
					cont != null ? cont.toTag(provider) : new CompoundTag(),
					burden.getOrDefault(id, 0.0)));
		}
		store.set(list);
	}

	/** Periodic flush (~every 30s while a Matrix is active) for crash/quit safety, plus burden decay. */
	public void tickPersistence(MinecraftServer server) {
		decayBurden();
		if (store == null || snapshots.isEmpty()) {
			return;
		}
		if (++flushTicks >= 600) {
			flushTicks = 0;
			flush(server.registryAccess());
		}
	}

	/** Each tick, ease every Matrix's mental burden back toward zero at the configured rate. */
	private void decayBurden() {
		if (burden.isEmpty()) {
			return;
		}
		double perTick = DomainConfig.get().burdenRecoverPerMinute / 1200.0; // 60s * 20 ticks
		if (perTick <= 0.0) {
			return;
		}
		burden.replaceAll((id, v) -> Math.max(0.0, v - perTick));
	}
}

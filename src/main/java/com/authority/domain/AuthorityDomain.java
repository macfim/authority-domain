package com.authority.domain;

import com.authority.domain.aggressor.AggressorManager;
import com.authority.domain.aggressor.AggressorStore;
import com.authority.domain.command.MatrixCommand;
import com.authority.domain.config.DomainConfig;
import com.authority.domain.enemyread.EnemyReadManager;
import com.authority.domain.enemyread.EnemyReadStore;
import com.authority.domain.journal.EntityReviveJournal;
import com.authority.domain.journal.SpawnJournal;
import com.authority.domain.persist.MatrixStore;
import com.authority.domain.snapshot.SnapshotManager;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.player.Player;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AuthorityDomain implements ModInitializer {
	public static final String MOD_ID = "authority_domain";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/** Holds every player's active Matrix. Static so the command and the death hook share it. */
	public static final SnapshotManager SNAPSHOTS = new SnapshotManager();

	/**
	 * Tracks "Enemy Read" — per-individual-foe knowledge (keyed by entity UUID, not mob type) that grows
	 * across loops and grants combat edges against that specific creature. Static so the damage mixin, the
	 * combat events, the tick loop and the command all share it.
	 */
	public static final EnemyReadManager ENEMY_READ = new EnemyReadManager();

	/**
	 * The canon "Aggressor" side of the Authority: when burden breaks your resolve, the loop's toll inverts onto
	 * the foe's mind (per-foe fracture, surviving the rewind, until it shatters into a vacant husk). The dark
	 * mirror of {@link #ENEMY_READ}. Static so the death hook, the loop restore, and the tick loop all share it.
	 */
	public static final AggressorManager AGGRESSOR = new AggressorManager();

	@Override
	public void onInitialize() {
		LOGGER.info("[Authority: Domain] Initializing - the Domain stirs.");

		DomainConfig.load();
		ModSounds.init();
		SNAPSHOTS.initRadiusFromConfig();

		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				MatrixCommand.register(dispatcher));

		// When the player would die inside an active Domain, veto the death and SCHEDULE the loop
		// for end-of-tick. We keep them alive now (top up health) but DEFER the restore, so any
		// block changes still pending this tick — e.g. a creeper's crater, which is dug AFTER the
		// lethal damage is dealt — are fully journaled before we undo them.
		ServerLivingEntityEvents.ALLOW_DEATH.register((entity, damageSource, damageAmount) -> {
			if (entity instanceof ServerPlayer player) {
				if (SNAPSHOTS.shouldLoop(player)) {
					// Remember what killed us, to whisper it back on the next life.
					SNAPSHOTS.rememberDeath(player, damageSource);
					// Each death teaches: the foe that just killed you grants the biggest chunk of read,
					// so the very loops that punish you are the ones that hand you the edge to win.
					if (DomainConfig.get().enemyRead) {
						Entity killer = damageSource.getEntity();
						if (killer instanceof LivingEntity foe && !(killer instanceof Player)) {
							ENEMY_READ.onDeathTo(player, foe);
						}
					}
					player.setHealth(player.getMaxHealth());
					SNAPSHOTS.markPendingLoop(player);
					return false;
				}
				// A death that is NOT looped is final: beyond the Domain's reach, or loops spent.
				SNAPSHOTS.onRealDeath(player);
			}
			return true;
		});

		// While a Matrix is armed, journal every non-player creature that dies (any dimension) so a
		// loop can revive the ones the cube snapshot misses — e.g. a mob you lured far away and killed.
		// We pass whether the PLAYER caused the kill so the journal can (by default) ignore passive /
		// environmental deaths like a mob farm running beside an armed Matrix.
		ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
			if (EntityReviveJournal.isActive() && !(entity instanceof ServerPlayer)) {
				// "Player-caused" also covers a kill by the player's OWNED creature (a tamed wolf, etc.):
				// the causing entity is the pet, not the player, but you engineered the kill all the same.
				Entity causer = damageSource.getEntity();
				boolean playerCaused = causer instanceof Player
						|| (causer instanceof OwnableEntity owned && owned.getOwner() instanceof Player);
				EntityReviveJournal.recordDeath(entity, playerCaused);
			}
		});

		// Enemy Read — accrue knowledge of a foe whenever you trade blows with it. Independent of any
		// Matrix (you keep what you learn), so it runs off the raw combat events, not the journals.
		// Dealing damage to a foe (and the mastered interrupt/weak-point cues) + weathering a foe's blow.
		ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, damageSource, baseDamage, dealt, blocked) -> {
			if (!DomainConfig.get().enemyRead) {
				return;
			}
			Entity responsible = damageSource.getEntity();
			if (entity instanceof ServerPlayer victim) {
				// The player took a hit: credit read to the foe responsible (the shooter for projectiles).
				if (responsible instanceof LivingEntity foe && !(responsible instanceof Player)) {
					ENEMY_READ.onTookHit(victim, foe);
				}
			} else if (responsible instanceof ServerPlayer attacker && entity instanceof Mob foe) {
				// The player struck a foe: credit read + fire the mastered strike edges (interrupt/cue).
				ENEMY_READ.onDealtDamage(attacker, foe);
			}
		});

		// NB: we deliberately do NOT drop a foe's read when it dies. Inside the Domain a death you then
		// undo by looping revives that foe with the SAME UUID, and its hard-won read must survive the
		// rewind (the creature that keeps killing you should get HARDER to face, never reset). A foe
		// killed for good is harmless — its UUID never returns, so the stale entry is never consulted and
		// simply fades out via decay (with a size cap in EnemyReadManager as a backstop if decay is off).

		// While armed, CLASSIFY every entity arriving in the world. The spawn TAGGING itself happens in
		// ServerLevelAddEntityMixin (the addFreshEntity spawn path — the provable "born after the anchor"
		// signal), which runs before this event fires; so an arrival still untagged here came by a
		// non-spawn path (chunk load, cross-dimension re-add) and is marked KNOWN as pre-existing.
		// Restored cube entities are re-added under the journal's restoring guard, so they get neither.
		ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
			if (SpawnJournal.isActive()) {
				SpawnJournal.onEntityLoad(entity);
			}
		});

		// End of tick — after every explosion/event has finished and been journaled: run any
		// scheduled loop restore; otherwise enforce the Domain leash and keep the world dense.
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			// Single-player only by design (the /matrix command is gated the same way). On an opened-to-LAN
			// world don't run the always-on world-difficulty / Enemy-Read work for connected guests.
			boolean published = server.isPublished();
			for (ServerPlayer player : server.getPlayerList().getPlayers()) {
				try {
					if (SNAPSHOTS.consumePendingLoop(player)) {
						SNAPSHOTS.restore(player);
					} else {
						SNAPSHOTS.tickBoundary(player);
						if (!published) {
							SNAPSHOTS.tickDenserSpawns(player); // harder world, runs with or without a Matrix
							ENEMY_READ.tick(player); // telegraphs + threat priority; runs with or without a Matrix
						}
						// Husk maintenance is WORLD-state correctness, not a per-player feature: a shattered
						// mind is permanent, so it must stay a husk even while the world is opened to LAN
						// (and a guest shouldn't be attacked by a "permanently incapacitated" foe either).
						AGGRESSOR.tick(player);
					}
				} catch (Exception ex) {
					// One player's loop/tick blowing up must never stall the server tick for everyone
					// else (or the next tick). restore() already isolates each phase; this is a backstop.
					LOGGER.error("[Authority: Domain] Tick handling failed for {}.", player.getName().getString(), ex);
				}
			}
			SNAPSHOTS.tickPersistence(server);
			ENEMY_READ.tickPersistence(server); // decay the fast read + periodic save
			AGGRESSOR.tickPersistence(server); // decay foe fracture + periodic save (shattered minds never recover)
		});

		// Persistence: load any saved Matrix on world start, flush on stop so it survives relog.
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			MatrixStore store = server.overworld().getDataStorage().computeIfAbsent(MatrixStore.TYPE);
			SNAPSHOTS.bindStore(store, server.registryAccess());
			// Enemy Read lives in its own SavedData so it can never disturb the Matrix store's codec.
			EnemyReadStore readStore = server.overworld().getDataStorage().computeIfAbsent(EnemyReadStore.TYPE);
			ENEMY_READ.bind(readStore);
			// The Aggressor side likewise lives in its own SavedData (foe fracture + shattered minds).
			AggressorStore aggStore = server.overworld().getDataStorage().computeIfAbsent(AggressorStore.TYPE);
			AGGRESSOR.bind(aggStore);
		});
		// On join (single-player), adopt an orphaned saved Matrix for the current player, so it
		// survives a FULL game restart even if the player's UUID changed between launches.
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
				SNAPSHOTS.onPlayerJoin(server, handler.player));
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			SNAPSHOTS.flush(server.registryAccess());
			ENEMY_READ.flush();
			AGGRESSOR.flush();
		});
	}
}

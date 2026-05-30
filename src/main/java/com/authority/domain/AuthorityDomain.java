package com.authority.domain;

import com.authority.domain.command.MatrixCommand;
import com.authority.domain.snapshot.SnapshotManager;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

import net.minecraft.server.level.ServerPlayer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AuthorityDomain implements ModInitializer {
	public static final String MOD_ID = "authority_domain";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/** Holds every player's active Matrix. Static so the command and the death hook share it. */
	public static final SnapshotManager SNAPSHOTS = new SnapshotManager();

	@Override
	public void onInitialize() {
		LOGGER.info("[Authority: Domain] Initializing - the Witch's blessing stirs.");

		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				MatrixCommand.register(dispatcher));

		// When the player would die inside an active Domain, veto the death and loop them
		// back to the Matrix. Returning false keeps the entity alive; restore() also tops up
		// health so vanilla does not immediately re-kill on the next tick.
		ServerLivingEntityEvents.ALLOW_DEATH.register((entity, damageSource, damageAmount) -> {
			if (entity instanceof ServerPlayer player) {
				if (SNAPSHOTS.shouldLoop(player)) {
					SNAPSHOTS.restore(player);
					return false;
				}
				// A death that is NOT looped is final: it happened beyond the Domain's reach,
				// so the Authority fails and the Matrix dies with the player.
				SNAPSHOTS.onRealDeath(player);
			}
			return true;
		});

		// Each tick, warn players as they cross the Domain boundary (out, where death is
		// final, or back in, where they are anchored again).
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			for (ServerPlayer player : server.getPlayerList().getPlayers()) {
				SNAPSHOTS.tickBoundary(player);
			}
		});
	}
}

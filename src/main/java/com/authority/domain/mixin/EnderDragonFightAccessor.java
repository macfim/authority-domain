package com.authority.domain.mixin;

import java.util.List;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.level.dimension.end.DragonRespawnStage;
import net.minecraft.world.level.dimension.end.EnderDragonFight;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link EnderDragonFight}'s private persistent state so a loop can rewind the boss fight
 * in place — without replacing the instance (which would orphan the live boss bar and desync the
 * {@link net.minecraft.world.level.storage.SavedDataStorage}). The dragon fight is a
 * {@link net.minecraft.world.level.saveddata.SavedData} that no snapshot layer touched, so its
 * bookkeeping (which dragon is "the" dragon, whether it's been killed, the respawn ritual, the
 * gateways/portal) survived every rewind unchanged. Worse, when the mod discards the dragon entity
 * on a loop the fight loses sight of it and, after {@code MAX_TICKS_BEFORE_DRAGON_RESPAWN} (1200
 * ticks), {@code findOrCreateDragon} spawns a fresh full-health replacement — so duplicate dragons
 * accumulate across deaths.
 *
 * <p>{@link com.authority.domain.world.DragonFightSnapshot} copies the CODEC-decoded set-time state
 * back onto the live instance through these accessors and resets {@code ticksSinceDragonSeen} so the
 * fight re-adopts the restored dragon (by matching {@code dragonUUID}) instead of respawning one.
 * {@code origin} is read-only, used to bound the arena entity sweep.
 */
@Mixin(EnderDragonFight.class)
public interface EnderDragonFightAccessor {
	@Accessor("dragonKilled")
	boolean authoritydomain$getDragonKilled();

	@Accessor("dragonKilled")
	void authoritydomain$setDragonKilled(boolean value);

	@Accessor("hasPreviouslyKilledDragon")
	boolean authoritydomain$getHasPreviouslyKilledDragon();

	@Accessor("hasPreviouslyKilledDragon")
	void authoritydomain$setHasPreviouslyKilledDragon(boolean value);

	@Accessor("needsStateScanning")
	boolean authoritydomain$getNeedsStateScanning();

	@Accessor("needsStateScanning")
	void authoritydomain$setNeedsStateScanning(boolean value);

	@Accessor("dragonUUID")
	UUID authoritydomain$getDragonUUID();

	@Accessor("dragonUUID")
	void authoritydomain$setDragonUUID(UUID value);

	@Accessor("exitPortalLocation")
	BlockPos authoritydomain$getExitPortalLocation();

	@Accessor("exitPortalLocation")
	void authoritydomain$setExitPortalLocation(BlockPos value);

	@Accessor("respawnStage")
	DragonRespawnStage authoritydomain$getRespawnStage();

	@Accessor("respawnStage")
	void authoritydomain$setRespawnStage(DragonRespawnStage value);

	@Accessor("respawnTime")
	int authoritydomain$getRespawnTime();

	@Accessor("respawnTime")
	void authoritydomain$setRespawnTime(int value);

	@Accessor("respawnCrystals")
	List<EntityReference<EndCrystal>> authoritydomain$getRespawnCrystals();

	@Accessor("respawnCrystals")
	void authoritydomain$setRespawnCrystals(List<EntityReference<EndCrystal>> value);

	/** {@code final} field — mutate its contents (clear + addAll), never reassign. */
	@Accessor("gateways")
	List<Integer> authoritydomain$getGateways();

	@Accessor("ticksSinceDragonSeen")
	void authoritydomain$setTicksSinceDragonSeen(int value);

	@Accessor("aliveCrystals")
	void authoritydomain$setAliveCrystals(int value);

	@Accessor("origin")
	BlockPos authoritydomain$getOrigin();
}

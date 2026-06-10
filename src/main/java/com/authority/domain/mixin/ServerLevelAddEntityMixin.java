package com.authority.domain.mixin;

import com.authority.domain.journal.SpawnJournal;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Stamps the {@link SpawnJournal} spawn tag on an entity at the moment it COMES INTO BEING — the
 * provable spawn-vs-chunk-reload signal that {@code ServerEntityEvents.ENTITY_LOAD} alone cannot
 * give (that event fires identically for a fresh spawn and for a pre-existing entity whose chunk
 * merely loaded).
 *
 * <p>Every genuine spawn funnels through {@code ServerLevel.addFreshEntity}: natural spawns,
 * spawners, breeding, zombie reinforcements, patrols/raids, mob conversions, item drops, XP orbs,
 * projectiles, primed TNT, lightning — and multi-entity adds reach it once per stack member via
 * {@code ServerLevelAccessor.addFreshEntityWithPassengers} (verified against the 26.1 bytecode:
 * {@code tryAddFreshEntityWithPassengers → addFreshEntityWithPassengers →
 * getSelfAndPassengers().forEach(this::addFreshEntity)}). The pre-existing-arrival paths — chunk
 * loads (the entity manager / {@code addLegacyChunkEntities}), worldgen chunk entities,
 * cross-dimension re-adds ({@code addDuringTeleport}) and {@code addWithUUID} — bypass it, so a
 * tag stamped here means "born after the anchor" with certainty.
 *
 * <p>HEAD injection: the tag is in place BEFORE the add fires {@code ENTITY_LOAD}, so the event
 * hook recognizes the entity as already-classified and can safely treat every UNtagged arrival as
 * pre-existing (mark it KNOWN). Guard order is cheapest-first, matching {@code LevelSetBlockMixin}.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelAddEntityMixin {

	@Inject(
			method = "addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z",
			at = @At("HEAD"))
	private void authority_domain$tagFreshSpawn(Entity entity, CallbackInfoReturnable<Boolean> cir) {
		if (SpawnJournal.isActive()) {
			SpawnJournal.onFreshSpawn(entity);
		}
	}
}

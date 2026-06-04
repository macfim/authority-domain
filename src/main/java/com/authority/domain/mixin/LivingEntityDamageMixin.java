package com.authority.domain.mixin;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Enemy Read's combat edges, applied at the one true server-side damage entrypoint. We modify the
 * {@code amount} argument of {@link LivingEntity#hurtServer} at HEAD (before armor/effects), so a study
 * bonus / weak-point burst scales the player's hit on a foe, and a study resistance softens a foe's hit
 * on the player — both keyed to how well that <i>specific</i> foe type has been read.
 *
 * <p>Mixin note: {@code @ModifyVariable} captures a PREFIX of the target's args after the value param
 * (here {@code ServerLevel}, then {@code DamageSource}) so we can see who is hitting whom. The handler
 * stays pure aside from the read lookup; gains, interrupts and cosmetics live in the event layer.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityDamageMixin {

	@ModifyVariable(
			method = "hurtServer(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/damagesource/DamageSource;F)Z",
			at = @At("HEAD"),
			argsOnly = true,
			ordinal = 0)
	private float authority_domain$readScaleDamage(float amount, ServerLevel level, DamageSource source) {
		if (amount <= 0.0F || !DomainConfig.get().enemyRead) {
			return amount;
		}
		LivingEntity self = (LivingEntity) (Object) this;
		Entity responsible = source.getEntity();

		// Player DEALS damage to a (non-player) foe → study bonus + weak-point burst.
		if (!(self instanceof Player) && responsible instanceof ServerPlayer attacker) {
			return amount * AuthorityDomain.ENEMY_READ.outgoingMultiplier(attacker, self);
		}
		// A (non-player) foe DEALS damage to the player → study resistance.
		if (self instanceof ServerPlayer victim
				&& responsible instanceof LivingEntity foe && !(responsible instanceof Player)) {
			return amount * AuthorityDomain.ENEMY_READ.incomingMultiplier(victim, foe);
		}
		return amount;
	}
}

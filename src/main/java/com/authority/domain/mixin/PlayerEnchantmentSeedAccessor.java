package com.authority.domain.mixin;

import net.minecraft.world.entity.player.Player;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link Player}'s {@code enchantmentSeed} field. The getter is public but there is no public
 * setter, so a loop can't roll the seed back without this accessor — and an enchant performed during the
 * armed window advances the seed, which would otherwise leave the enchanting-table offers diverging from
 * the set-time timeline after a rewind. Targets the base {@code Player} class (the field lives there).
 */
@Mixin(Player.class)
public interface PlayerEnchantmentSeedAccessor {
	@Accessor("enchantmentSeed")
	void authoritydomain$setEnchantmentSeed(int value);
}

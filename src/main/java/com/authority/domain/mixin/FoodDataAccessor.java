package com.authority.domain.mixin;

import net.minecraft.world.food.FoodData;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link FoodData}'s private {@code exhaustionLevel} accumulator and {@code tickTimer}. Neither
 * has a public getter/setter, so a loop can't capture or reset them without this accessor — a leftover
 * exhaustion value would otherwise drain the just-restored saturation a little faster than at set-time,
 * and a mid-cycle {@code tickTimer} would land the first heal/starve tick after a loop at an arbitrary
 * phase instead of the set-time one.
 */
@Mixin(FoodData.class)
public interface FoodDataAccessor {
	@Accessor("exhaustionLevel")
	float authoritydomain$getExhaustion();

	@Accessor("exhaustionLevel")
	void authoritydomain$setExhaustion(float value);

	@Accessor("tickTimer")
	int authoritydomain$getTickTimer();

	@Accessor("tickTimer")
	void authoritydomain$setTickTimer(int value);
}

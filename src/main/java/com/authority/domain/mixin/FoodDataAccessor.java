package com.authority.domain.mixin;

import net.minecraft.world.food.FoodData;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link FoodData}'s private {@code exhaustionLevel} accumulator. It has {@code addExhaustion}
 * but no public getter/setter, so a loop can't capture or reset it without this accessor — and a leftover
 * exhaustion value would otherwise drain the just-restored saturation a little faster than at set-time.
 */
@Mixin(FoodData.class)
public interface FoodDataAccessor {
	@Accessor("exhaustionLevel")
	float authoritydomain$getExhaustion();

	@Accessor("exhaustionLevel")
	void authoritydomain$setExhaustion(float value);
}

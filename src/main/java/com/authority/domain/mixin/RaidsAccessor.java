package com.authority.domain.mixin;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;

import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raids;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link Raids}' private raid table so a loop can re-seat a snapshot-decoded {@link Raid}
 * under its original id. {@code Raids} offers no public way to ADD a raid (only {@code get} /
 * {@code getNearbyRaid} / {@code createOrExtendRaid}, which starts a fresh one), yet the rewind must
 * put the set-time raid back at the id the restored raiders' {@code RaidId} NBT rejoins by.
 * {@code nextId} is exposed with it so the re-seated id can be fenced off from reuse ({@code
 * getUniqueId()} pre-increments, so keeping {@code nextId >= id} keeps future raids collision-free).
 */
@Mixin(Raids.class)
public interface RaidsAccessor {
	@Accessor("raidMap")
	Int2ObjectMap<Raid> authoritydomain$getRaidMap();

	@Accessor("nextId")
	int authoritydomain$getNextId();

	@Accessor("nextId")
	void authoritydomain$setNextId(int value);
}

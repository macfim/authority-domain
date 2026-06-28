package com.authority.domain.util;

import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;

/**
 * Shared, drop-free entity removal for the loop's cleanup paths.
 *
 * <p>{@link Entity#discard()} is {@code final} and routes through {@code remove(RemovalReason.DISCARDED)},
 * and {@code DISCARDED.shouldDestroy()} is {@code true}. A CONTAINER entity — a chest boat
 * ({@code AbstractChestBoat}) or a chest/hopper minecart ({@code AbstractMinecartContainer}) — overrides
 * {@code remove} to dump its <em>entire inventory</em> via {@code Containers.dropContents} whenever
 * {@code shouldDestroy()} is true. So discarding the live chest boat we are about to REPLACE with its
 * set-time copy scatters its contents as item entities on the ground.
 *
 * <p>Those drops are doubly un-catchable by the rest of the loop: they spawn AFTER
 * {@code SpawnJournal.sweep} has already run, and they spawn while the {@code restoring} guard is set (so
 * they are never even tagged as spawned-this-arm). The result is the exact reported bug — a chest boat
 * near your death duplicates its items as dropped entities every loop, because the restored boat carries
 * the same items the discarded one just dropped.
 *
 * <p>Clearing the container before discarding leaves {@code dropContents} nothing to spawn.
 *
 * <p>A second, sibling case of the same bug class: a <em>leashed</em> plain boat or raft. {@code AbstractBoat.remove}
 * runs {@code dropLeash()} when {@code shouldDestroy() && isLeashed()}, spawning a LEAD item — and a plain boat is
 * {@link Leashable} but not a {@link Container}, so the container branch above misses it. (An exhaustive 26.1
 * disassembly of every {@code remove(RemovalReason)} override found only the container vehicles and {@code AbstractBoat}
 * drop on the discard path; ordinary leashed mobs do not.) We pre-empt it with {@link Leashable#removeLeash()}, the
 * no-drop unleash ({@code dropItem=false}), which also clears the leash so the discard's own {@code isLeashed()} check
 * is then false. The set-time copy restores its leash from NBT, so the discarded one's leash is irrelevant beyond this.
 *
 * <p>A non-container, un-leashed entity has no {@code remove}-time drop and is discarded unchanged.
 */
public final class EntityRemoval {

	private EntityRemoval() {
	}

	/**
	 * Discard {@code entity} without spawning its container contents or a leashed-boat's lead as item-entity drops.
	 * Safe for any entity: a non-container, un-leashed entity is simply discarded; a chest boat / chest-or-hopper
	 * minecart is emptied first, and a leashed boat is unleashed (drop-free) first, so {@code remove(DISCARDED)}
	 * finds nothing to scatter.
	 */
	public static void discardWithoutDrops(Entity entity) {
		if (entity instanceof Container container) {
			container.clearContent();
		}
		if (entity instanceof Leashable leashable && leashable.isLeashed()) {
			leashable.removeLeash();
		}
		entity.discard();
	}
}

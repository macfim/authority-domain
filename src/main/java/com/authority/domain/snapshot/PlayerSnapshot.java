package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.network.protocol.game.ClientboundSetExperiencePacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * A captured Matrix: the player's full state plus where/when the Domain is anchored.
 *
 * <p>On a loop this restores position, facing, health, hunger, XP, status effects and the
 * complete inventory (main + armor + ender chest) to exactly the moment the Matrix was set —
 * the authentic Return-by-Death reset. World blocks/mobs are handled by later layers.
 */
public final class PlayerSnapshot {
	/** Armor slots restored via the equipment system (main/off-hand live in the container slots). */
	private static final EquipmentSlot[] ARMOR_SLOTS = {
			EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET };

	// Matrix anchor — read by SnapshotManager to test the Domain boundary.
	public final ResourceKey<Level> dimension;
	public final double x;
	public final double y;
	public final double z;
	public final float yaw;
	public final float pitch;
	public final int radius;

	// Player state captured at the moment the Matrix was set.
	private final float health;
	private final int xpLevel;
	private final int xpTotal;
	private final float xpProgress;
	private final int foodLevel;
	private final float saturation;
	private final List<ItemStack> inventory;
	private final Map<EquipmentSlot, ItemStack> armor;
	private final List<ItemStack> enderChest;
	private final List<MobEffectInstance> effects;

	private PlayerSnapshot(ResourceKey<Level> dimension, double x, double y, double z, float yaw,
			float pitch, int radius, float health, int xpLevel, int xpTotal, float xpProgress,
			int foodLevel, float saturation, List<ItemStack> inventory,
			Map<EquipmentSlot, ItemStack> armor, List<ItemStack> enderChest,
			List<MobEffectInstance> effects) {
		this.dimension = dimension;
		this.x = x;
		this.y = y;
		this.z = z;
		this.yaw = yaw;
		this.pitch = pitch;
		this.radius = radius;
		this.health = health;
		this.xpLevel = xpLevel;
		this.xpTotal = xpTotal;
		this.xpProgress = xpProgress;
		this.foodLevel = foodLevel;
		this.saturation = saturation;
		this.inventory = inventory;
		this.armor = armor;
		this.enderChest = enderChest;
		this.effects = effects;
	}

	/** Snapshot the player's full state at their current position. */
	public static PlayerSnapshot capture(ServerPlayer player, int radius) {
		ServerLevel level = player.level();

		Inventory inv = player.getInventory();
		List<ItemStack> inventory = new ArrayList<>(inv.getContainerSize());
		for (int i = 0; i < inv.getContainerSize(); i++) {
			inventory.add(inv.getItem(i).copy());
		}

		Map<EquipmentSlot, ItemStack> armor = new EnumMap<>(EquipmentSlot.class);
		for (EquipmentSlot slot : ARMOR_SLOTS) {
			armor.put(slot, player.getItemBySlot(slot).copy());
		}

		PlayerEnderChestContainer chest = player.getEnderChestInventory();
		List<ItemStack> enderChest = new ArrayList<>(chest.getContainerSize());
		for (int i = 0; i < chest.getContainerSize(); i++) {
			enderChest.add(chest.getItem(i).copy());
		}

		List<MobEffectInstance> effects = new ArrayList<>();
		for (MobEffectInstance effect : player.getActiveEffects()) {
			effects.add(new MobEffectInstance(effect));
		}

		FoodData food = player.getFoodData();

		return new PlayerSnapshot(
				level.dimension(),
				player.getX(), player.getY(), player.getZ(),
				player.getYRot(), player.getXRot(),
				radius,
				player.getHealth(),
				player.experienceLevel, player.totalExperience, player.experienceProgress,
				food.getFoodLevel(), food.getSaturationLevel(),
				inventory, armor, enderChest, effects);
	}

	/** Loop the player back to this Matrix, restoring their full state. */
	public void restore(ServerPlayer player) {
		ServerLevel level = player.level();

		// Position & facing.
		player.teleportTo(level, x, y, z, Set.of(), yaw, pitch, false);

		// Vitals.
		player.setHealth(health);
		FoodData food = player.getFoodData();
		food.setFoodLevel(foodLevel);
		food.setSaturation(saturation);

		// Experience (public fields; resetSentInfo() below forces a client resync).
		player.experienceLevel = xpLevel;
		player.totalExperience = xpTotal;
		player.experienceProgress = xpProgress;

		// Inventory container slots (hotbar, main, off-hand).
		Inventory inv = player.getInventory();
		int slots = Math.min(inventory.size(), inv.getContainerSize());
		for (int i = 0; i < slots; i++) {
			inv.setItem(i, inventory.get(i).copy());
		}

		// Worn armor.
		for (Map.Entry<EquipmentSlot, ItemStack> entry : armor.entrySet()) {
			player.setItemSlot(entry.getKey(), entry.getValue().copy());
		}

		// Ender chest.
		PlayerEnderChestContainer chest = player.getEnderChestInventory();
		int chestSlots = Math.min(enderChest.size(), chest.getContainerSize());
		for (int i = 0; i < chestSlots; i++) {
			chest.setItem(i, enderChest.get(i).copy());
		}

		// Status effects.
		player.removeAllEffects();
		for (MobEffectInstance effect : effects) {
			player.addEffect(new MobEffectInstance(effect));
		}

		// Reset every lingering action/physics/combat state (fire, eating, riding, momentum,
		// absorption, stuck arrows, hurt/death timers, ...). After teleport + effects.
		resetTransientState(player);

		// Push the restored state to the client. resetSentInfo() resends health/food, but in
		// 26.1 it does NOT resend experience, so the XP packet is sent explicitly.
		player.containerMenu.broadcastFullState();
		player.connection.send(new ClientboundSetExperiencePacket(xpProgress, xpTotal, xpLevel));
		player.resetSentInfo();
	}

	/**
	 * Reset transient action/physics/combat state so a looped player lands perfectly clean — not
	 * still eating, on fire, mid-fall, riding, or carrying leftover absorption/arrows/timers.
	 * Vitals, inventory, effects and position are handled by {@link #restore}. All calls are
	 * javap-verified public on 26.1.2.
	 */
	public static void resetTransientState(ServerPlayer player) {
		// Damage-over-time / environment state.
		player.clearFire();
		player.setTicksFrozen(0);
		player.setAirSupply(player.getMaxAirSupply());
		player.resetFallDistance();

		// Stop any active item use (eating/drinking/blocking/bow-draw). Aborts cleanly — NOT
		// releaseUsingItem(), which would COMPLETE the use.
		player.stopUsingItem();
		if (player.isSleeping()) {
			player.stopSleeping();
		}
		// Close any open container/menu GUI.
		if (player.hasContainerOpen()) {
			player.closeContainer();
		}
		// Dismount any vehicle; stop an elytra glide.
		player.stopRiding();
		if (player.isFallFlying()) {
			player.stopFallFlying();
		}

		// Kill residual momentum — teleport only sets position, not velocity. hurtMarked forces a
		// velocity resync so the zero sticks under the client-authoritative movement model.
		player.setDeltaMovement(Vec3.ZERO);
		player.setKnownMovement(Vec3.ZERO);
		player.hurtMarked = true;

		// Clear absorption hearts, stuck arrows and bee stingers.
		player.setAbsorptionAmount(0.0F);
		player.setArrowCount(0);
		player.setStingerCount(0);
		player.removeArrowTime = 0;
		player.removeStingerTime = 0;

		// Reset hurt / invulnerability / death-animation timers and swing/attack cooldown.
		player.hurtTime = 0;
		player.hurtDuration = 0;
		player.invulnerableTime = 0;
		player.deathTime = 0;
		player.swinging = false;
		player.swingTime = 0;
		player.resetAttackStrengthTicker();

		// End the combat tracker; clear portal cooldown and any in-progress portal teleport.
		player.onLeaveCombat();
		player.setPortalCooldown(0);
		player.portalProcess = null;
	}
}

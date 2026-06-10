package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;
import com.authority.domain.mixin.FoodDataAccessor;
import com.authority.domain.mixin.PlayerEnchantmentSeedAccessor;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundSetExperiencePacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.warden.WardenSpawnTracker;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.item.ItemCooldowns;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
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
	/** Fall distance already accumulated when the Matrix was set — restored so a looped fall keeps it. */
	private final double fallDistance;

	// State added in the loop-completeness pass. Set post-construction (in capture/fromTag) rather than
	// threaded through the already-large constructor, to keep that signature readable.
	/** Active hotbar slot index, so you loop back holding the same item. */
	private int selectedSlot;
	/** Game mode at set-time, so a mid-loop /gamemode is undone. */
	private GameType gameMode = GameType.SURVIVAL;
	/** The five ability flags (fly/mayfly/invuln/instabuild/maybuild) at set-time. */
	private boolean abInvulnerable;
	private boolean abFlying;
	private boolean abMayfly;
	private boolean abInstabuild;
	private boolean abMayBuild;
	/** UUID of the vehicle ridden at set-time (null if none), to re-mount after the loop. */
	private UUID vehicleUuid;
	/** Absorption hearts (golden apple etc.) at set-time — re-applied after the transient reset zeroes them. */
	private float absorption;
	/** Respawn point (bed / charged anchor) at set-time; null = none. Rewinds a spawn set after the anchor. */
	private ServerPlayer.RespawnConfig respawnConfig;
	/** Time-since-rest (phantom-insomnia) counter at set-time, so a night you slept through is undone. */
	private int timeSinceRest;
	/** Hidden food-exhaustion accumulator at set-time, so restored saturation doesn't drain early on a loop. */
	private float exhaustion;
	/** Air-supply bubbles at set-time — re-applied after the transient reset (which would force full air). */
	private int airSupply;
	/** Remaining fire ticks at set-time, so anchoring while on fire loops back still burning, not cleaned. */
	private int fireTicks;
	/** Powder-snow freeze ticks at set-time, likewise restored rather than zeroed by the transient reset. */
	private int freezeTicks;
	/** Hidden food regen/starve cadence timer at set-time, so the first food tick after a loop matches. */
	private int foodTickTimer;
	/** Warden spawn-warning meter (sculk-shrieker level) at set-time, so a loop doesn't carry it forward. */
	private int wardenWarning;
	/**
	 * The entity-capture inflate margin (blocks beyond the cube) used when this Matrix was set. Stored so
	 * the loop's intruder-scan region exactly mirrors what was captured even if {@code /matrix config
	 * entitymargin} is edited live between set and loop — otherwise widening it would delete pre-existing
	 * entities in the new outer ring that were never captured.
	 */
	public int entityMargin;
	/** Creative fly speed (Abilities) at set-time, rewound inside the game-mode/ability block. */
	private float flyingSpeed = 0.05F;
	/** Walk-speed multiplier (Abilities) at set-time, rewound inside the game-mode/ability block. */
	private float walkingSpeed = 0.1F;
	/** Enchanting-table RNG seed at set-time, so post-loop table offers match the anchored timeline. */
	private int enchantmentSeed;
	/** Whether the enchantment seed was captured (older saves lack it — then restore is skipped). */
	private boolean enchantSeedCaptured;

	private PlayerSnapshot(ResourceKey<Level> dimension, double x, double y, double z, float yaw,
			float pitch, int radius, float health, int xpLevel, int xpTotal, float xpProgress,
			int foodLevel, float saturation, List<ItemStack> inventory,
			Map<EquipmentSlot, ItemStack> armor, List<ItemStack> enderChest,
			List<MobEffectInstance> effects, double fallDistance) {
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
		this.fallDistance = fallDistance;
	}

	/** Snapshot the player's full state at their current position. */
	public static PlayerSnapshot capture(ServerPlayer player, int radius, int entityMargin) {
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

		PlayerSnapshot snap = new PlayerSnapshot(
				level.dimension(),
				player.getX(), player.getY(), player.getZ(),
				player.getYRot(), player.getXRot(),
				radius,
				player.getHealth(),
				player.experienceLevel, player.totalExperience, player.experienceProgress,
				food.getFoodLevel(), food.getSaturationLevel(),
				inventory, armor, enderChest, effects,
				player.fallDistance);

		// Extra state (set post-construction).
		snap.selectedSlot = inv.getSelectedSlot();
		snap.gameMode = player.gameMode.getGameModeForPlayer();
		Abilities ab = player.getAbilities();
		snap.abInvulnerable = ab.invulnerable;
		snap.abFlying = ab.flying;
		snap.abMayfly = ab.mayfly;
		snap.abInstabuild = ab.instabuild;
		snap.abMayBuild = ab.mayBuild;
		Entity vehicle = player.getVehicle();
		snap.vehicleUuid = vehicle != null ? vehicle.getUUID() : null;
		snap.absorption = player.getAbsorptionAmount();
		snap.respawnConfig = player.getRespawnConfig();
		snap.timeSinceRest = player.getStats().getValue(Stats.CUSTOM.get(Stats.TIME_SINCE_REST));
		snap.exhaustion = ((FoodDataAccessor) (Object) food).authoritydomain$getExhaustion();
		snap.airSupply = player.getAirSupply();
		snap.fireTicks = player.getRemainingFireTicks();
		snap.freezeTicks = player.getTicksFrozen();
		snap.foodTickTimer = ((FoodDataAccessor) (Object) food).authoritydomain$getTickTimer();
		snap.wardenWarning = player.getWardenSpawnTracker().map(WardenSpawnTracker::getWarningLevel).orElse(0);
		snap.entityMargin = Math.max(0, entityMargin);
		snap.flyingSpeed = ab.getFlyingSpeed();
		snap.walkingSpeed = ab.getWalkingSpeed();
		snap.enchantmentSeed = player.getEnchantmentSeed();
		snap.enchantSeedCaptured = true;
		return snap;
	}

	/** Loop the player back to this Matrix, restoring their full state. */
	public void restore(ServerPlayer player) {
		// Resolve the ANCHOR dimension, not the player's current one — a cross-dimension loop (died in
		// the Nether/End with dimension travel on) must teleport back to the overworld anchor, not drop
		// the player at the anchor's coordinates inside whatever dimension they died in.
		net.minecraft.server.MinecraftServer server = player.level().getServer();
		ServerLevel level = server != null ? server.getLevel(dimension) : player.level();
		if (level == null) {
			level = player.level();
		}

		// Dismount BEFORE teleporting. Teleporting a still-mounted player (especially across dimensions) can
		// strand a half-mounted state; resetTransientState also dismounts but runs later, so do it up front
		// for a clean move. The set-time vehicle is re-mounted near the end of restore.
		player.stopRiding();
		// Position & facing (teleportTo with a target level handles a cross-dimension move).
		player.teleportTo(level, x, y, z, Set.of(), yaw, pitch, false);

		// Vitals — food now; HEALTH is restored AFTER the status effects below, so any set-time Health
		// Boost has already raised max health and setHealth won't clip the boosted hearts.
		FoodData food = player.getFoodData();
		food.setFoodLevel(foodLevel);
		food.setSaturation(saturation);
		// Reset the hidden exhaustion accumulator too, so the restored saturation doesn't drain early.
		((FoodDataAccessor) (Object) food).authoritydomain$setExhaustion(exhaustion);

		// Experience (public fields; resetSentInfo() below forces a client resync).
		player.experienceLevel = xpLevel;
		player.totalExperience = xpTotal;
		player.experienceProgress = xpProgress;

		// Clear any item carried on the cursor of an open container BEFORE overwriting the inventory. A
		// chest/barrel screen does NOT pause single-player, so you can die with a stack on the cursor; the
		// later closeContainer() (in resetTransientState) would otherwise stuff that stack back into the
		// rewound inventory — duping it, since the source container's contents are restored separately.
		// The carried copy must simply vanish on the rewind.
		player.containerMenu.setCarried(ItemStack.EMPTY);
		player.inventoryMenu.setCarried(ItemStack.EMPTY);
		// Close any open menu BEFORE overwriting the inventory, for the same reason: closing a crafting
		// table / anvil / enchanting screen returns its input slots to the player inventory. Done here,
		// those returns land in the PRE-rewind inventory and are overwritten below; left to the later
		// closeContainer() (in resetTransientState), they were stuffed into the rewound inventory —
		// duping them, since the same items are also restored by this snapshot or the container layer.
		if (player.hasContainerOpen()) {
			player.closeContainer();
		}

		// Inventory container slots (hotbar, main, off-hand).
		Inventory inv = player.getInventory();
		int slots = Math.min(inventory.size(), inv.getContainerSize());
		for (int i = 0; i < slots; i++) {
			inv.setItem(i, inventory.get(i).copy());
		}
		// Clear any trailing live slots the (possibly shorter) snapshot didn't cover, so an inventory that
		// grew since the Matrix was set doesn't keep post-anchor items in the extra slots after a loop.
		for (int i = slots; i < inv.getContainerSize(); i++) {
			inv.setItem(i, ItemStack.EMPTY);
		}
		inv.setSelectedSlot(selectedSlot); // loop back holding the same item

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
		// Health LAST among vitals: any Health Boost among the effects above has now raised max health,
		// so restoring to the set-time value no longer clips the boosted hearts the player had at set-time.
		player.setHealth(health);

		// Game mode + abilities: undo a mid-loop /gamemode or granted flight.
		if (DomainConfig.get().rewindGameMode) {
			player.setGameMode(gameMode);
			Abilities ab = player.getAbilities();
			ab.invulnerable = abInvulnerable;
			ab.flying = abFlying;
			ab.mayfly = abMayfly;
			ab.instabuild = abInstabuild;
			ab.mayBuild = abMayBuild;
			ab.setFlyingSpeed(flyingSpeed);
			ab.setWalkingSpeed(walkingSpeed);
			player.onUpdateAbilities(); // resync the client
		}

		// Reset every lingering action/physics/combat state (fire, eating, riding, momentum,
		// absorption, stuck arrows, hurt/death timers, ...). After teleport + effects.
		resetTransientState(player);

		// Faithful time-loop: re-apply the fall distance you'd already built up when the Matrix was
		// set (resetTransientState zeroed it). So if you set the Matrix 150 blocks into a 200-block
		// drop, looping back still lands for the FULL 200 blocks — not just the 50 below the Matrix.
		player.fallDistance = fallDistance;

		// Absorption hearts you had when the Matrix was set: resetTransientState zeroed them (to strip
		// absorption GAINED mid-loop), so re-apply the genuine set-time value here, like fall distance.
		player.setAbsorptionAmount(absorption);

		// Air / fire / freeze and the hidden food-tick timer: resetTransientState above forced these to a
		// CLEAN slate (full air, no fire, no freeze), which is wrong for a faithful loop — anchoring while
		// drowning / on fire / freezing should loop back into that state, exactly as fall distance and
		// absorption do. Re-apply the set-time values here, after the reset.
		if (DomainConfig.get().rewindPlayerExtras) {
			player.setAirSupply(airSupply);
			player.setRemainingFireTicks(fireTicks);
			player.setTicksFrozen(freezeTicks);
			((FoodDataAccessor) (Object) player.getFoodData()).authoritydomain$setTickTimer(foodTickTimer);
		}
		// Warden spawn-warning meter: roll the sculk-shrieker level back so a Warden can't be summoned on a
		// timeline that no longer happened. The tracker is Optional; ifPresent makes it a safe no-op.
		if (DomainConfig.get().rewindWardenWarning) {
			final int warning = wardenWarning;
			player.getWardenSpawnTracker().ifPresent(t -> t.setWarningLevel(warning));
		}
		// Enchantment seed: roll the enchanting-table RNG back so post-loop offers match the anchored
		// timeline. Skipped for older saves that never captured it (enchantSeedCaptured == false).
		if (enchantSeedCaptured && DomainConfig.get().rewindEnchantmentSeed) {
			((PlayerEnchantmentSeedAccessor) (Object) player).authoritydomain$setEnchantmentSeed(enchantmentSeed);
		}

		// Respawn point: undo a bed/anchor set AFTER the Matrix was anchored (a null config = no spawn at
		// anchor time, so clear it too). Gated; best-effort so it can never disrupt the loop.
		if (DomainConfig.get().rewindSpawnPoint) {
			try {
				player.setRespawnPosition(respawnConfig, false);
			} catch (Exception ignored) {
				// respawn-point restore is a nicety; a failure must not strand the rest of the loop
			}
		}

		// Time-since-rest (phantom insomnia): rewind it too, so a night you SLEPT through during the armed
		// window comes back as the unrested night it was at the anchor — the phantoms are due again.
		player.getStats().setValue(player, Stats.CUSTOM.get(Stats.TIME_SINCE_REST), timeSinceRest);

		// Re-mount the vehicle you anchored on. resetTransientState above dismounted you, and the
		// EntitySnapshot layer (which ran before the player restore) re-created the vehicle with its
		// original UUID, so look it up and climb back on. Best-effort: silently skips if it's gone.
		if (DomainConfig.get().rewindMount && vehicleUuid != null) {
			Entity vehicle = level.getEntity(vehicleUuid);
			if (vehicle != null && !vehicle.isRemoved()) {
				player.startRiding(vehicle); // you rode it at set-time, so the un-forced mount succeeds
			}
		}

		// Push the restored state to the client. resetSentInfo() resends health/food, but in
		// 26.1 it does NOT resend experience, so the XP packet is sent explicitly.
		player.containerMenu.broadcastFullState();
		player.connection.send(new ClientboundSetExperiencePacket(xpProgress, xpTotal, xpLevel));
		// The held hotbar slot is client-authoritative: setSelectedSlot above moved inv.selected on the
		// SERVER, but the client still highlights — and places/uses from — whatever slot it held when the
		// loop fired (the death is vetoed, so no respawn packet resyncs it). Without this the HUD shows one
		// slot while a placed block comes from another until the player scrolls. Force the client to match.
		player.connection.send(new ClientboundSetHeldSlotPacket(selectedSlot));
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

		// Clear item-use cooldowns so a redo doesn't inherit a cooldown from a life that no longer
		// happened (ender pearl / chorus fruit / shield / goat horn). ItemCooldowns has no bulk reset,
		// so clear by the cooldown group of every item the player holds — the whole re-usable surface.
		if (DomainConfig.get().resetItemCooldowns) {
			ItemCooldowns cooldowns = player.getCooldowns();
			Inventory inv = player.getInventory();
			for (int i = 0; i < inv.getContainerSize(); i++) {
				ItemStack stack = inv.getItem(i);
				if (stack.isEmpty()) {
					continue;
				}
				Identifier group = cooldowns.getCooldownGroup(stack);
				if (group != null) {
					cooldowns.removeCooldown(group);
				}
			}
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	public CompoundTag toTag(HolderLookup.Provider provider) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
			out.store("dimension", Level.RESOURCE_KEY_CODEC, dimension);
			out.putDouble("x", x);
			out.putDouble("y", y);
			out.putDouble("z", z);
			out.putFloat("yaw", yaw);
			out.putFloat("pitch", pitch);
			out.putInt("radius", radius);
			out.putFloat("health", health);
			out.putInt("xpLevel", xpLevel);
			out.putInt("xpTotal", xpTotal);
			out.putFloat("xpProgress", xpProgress);
			out.putInt("food", foodLevel);
			out.putFloat("saturation", saturation);
			out.putDouble("fallDistance", fallDistance);
			out.putInt("selectedSlot", selectedSlot);
			out.putInt("gameMode", gameMode.getId());
			out.putBoolean("abInvulnerable", abInvulnerable);
			out.putBoolean("abFlying", abFlying);
			out.putBoolean("abMayfly", abMayfly);
			out.putBoolean("abInstabuild", abInstabuild);
			out.putBoolean("abMayBuild", abMayBuild);
			if (vehicleUuid != null) {
				out.putString("vehicle", vehicleUuid.toString());
			}
			out.putFloat("absorption", absorption);
			out.putFloat("exhaustion", exhaustion);
			out.putInt("timeSinceRest", timeSinceRest);
			out.putInt("airSupply", airSupply);
			out.putInt("fireTicks", fireTicks);
			out.putInt("freezeTicks", freezeTicks);
			out.putInt("foodTickTimer", foodTickTimer);
			out.putInt("wardenWarning", wardenWarning);
			out.putInt("entityMargin", entityMargin);
			out.putFloat("flyingSpeed", flyingSpeed);
			out.putFloat("walkingSpeed", walkingSpeed);
			out.putInt("enchantmentSeed", enchantmentSeed);
			out.putBoolean("enchantSeedCaptured", enchantSeedCaptured);
			if (respawnConfig != null) {
				out.store("respawn", ServerPlayer.RespawnConfig.CODEC, respawnConfig);
			}
			out.store("inventory", ItemStack.OPTIONAL_CODEC.listOf(), inventory);
			List<ItemStack> armorList = new ArrayList<>();
			for (EquipmentSlot slot : ARMOR_SLOTS) {
				armorList.add(armor.getOrDefault(slot, ItemStack.EMPTY));
			}
			out.store("armor", ItemStack.OPTIONAL_CODEC.listOf(), armorList);
			out.store("enderChest", ItemStack.OPTIONAL_CODEC.listOf(), enderChest);
			out.store("effects", MobEffectInstance.CODEC.listOf(), effects);
			return out.buildResult();
		}
	}

	public static PlayerSnapshot fromTag(HolderLookup.Provider provider, CompoundTag tag) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			ValueInput in = TagValueInput.create(reporter, provider, tag);
			ResourceKey<Level> dimension =
					in.read("dimension", Level.RESOURCE_KEY_CODEC).orElse(Level.OVERWORLD);
			double x = in.getDoubleOr("x", 0);
			double y = in.getDoubleOr("y", 0);
			double z = in.getDoubleOr("z", 0);
			float yaw = in.getFloatOr("yaw", 0);
			float pitch = in.getFloatOr("pitch", 0);
			int radius = in.getIntOr("radius", SnapshotManager.DEFAULT_RADIUS);
			float health = in.getFloatOr("health", 20);
			int xpLevel = in.getIntOr("xpLevel", 0);
			int xpTotal = in.getIntOr("xpTotal", 0);
			float xpProgress = in.getFloatOr("xpProgress", 0);
			int food = in.getIntOr("food", 20);
			float saturation = in.getFloatOr("saturation", 5);
			double fallDistance = in.getDoubleOr("fallDistance", 0);
			List<ItemStack> inventory =
					new ArrayList<>(in.read("inventory", ItemStack.OPTIONAL_CODEC.listOf()).orElse(List.of()));
			List<ItemStack> armorList =
					in.read("armor", ItemStack.OPTIONAL_CODEC.listOf()).orElse(List.of());
			Map<EquipmentSlot, ItemStack> armor = new EnumMap<>(EquipmentSlot.class);
			for (int idx = 0; idx < ARMOR_SLOTS.length; idx++) {
				armor.put(ARMOR_SLOTS[idx], idx < armorList.size() ? armorList.get(idx) : ItemStack.EMPTY);
			}
			List<ItemStack> enderChest =
					new ArrayList<>(in.read("enderChest", ItemStack.OPTIONAL_CODEC.listOf()).orElse(List.of()));
			List<MobEffectInstance> effects =
					new ArrayList<>(in.read("effects", MobEffectInstance.CODEC.listOf()).orElse(List.of()));
			PlayerSnapshot snap = new PlayerSnapshot(dimension, x, y, z, yaw, pitch, radius, health,
					xpLevel, xpTotal, xpProgress, food, saturation, inventory, armor, enderChest, effects,
					fallDistance);
			snap.selectedSlot = in.getIntOr("selectedSlot", 0);
			snap.gameMode = GameType.byId(in.getIntOr("gameMode", GameType.SURVIVAL.getId()));
			snap.abInvulnerable = in.getBooleanOr("abInvulnerable", false);
			snap.abFlying = in.getBooleanOr("abFlying", false);
			snap.abMayfly = in.getBooleanOr("abMayfly", false);
			snap.abInstabuild = in.getBooleanOr("abInstabuild", false);
			snap.abMayBuild = in.getBooleanOr("abMayBuild", true);
			String veh = in.getStringOr("vehicle", "");
			if (!veh.isEmpty()) {
				try {
					snap.vehicleUuid = UUID.fromString(veh);
				} catch (IllegalArgumentException ignored) {
					// a malformed vehicle UUID just means no re-mount; not worth failing the load
				}
			}
			snap.absorption = in.getFloatOr("absorption", 0.0F);
			snap.exhaustion = in.getFloatOr("exhaustion", 0.0F);
			snap.timeSinceRest = in.getIntOr("timeSinceRest", 0);
			// New optional fields (older saves lack them): air defaults to full (300), the rest to a clean
			// slate — exactly the pre-fix behaviour. entityMargin defaults to 0: a genuinely pre-margin save
			// captured entities at the PLAIN cube (no inflate), so the loop's intruder-scan must match that
			// (a live-config default would widen the scan past the captured region and delete never-captured
			// outer-ring entities). Every margin-aware save writes the tag unconditionally, so 0 only ever
			// applies to true pre-margin saves.
			snap.airSupply = in.getIntOr("airSupply", 300);
			snap.fireTicks = in.getIntOr("fireTicks", 0);
			snap.freezeTicks = in.getIntOr("freezeTicks", 0);
			snap.foodTickTimer = in.getIntOr("foodTickTimer", 0);
			snap.wardenWarning = in.getIntOr("wardenWarning", 0);
			snap.entityMargin = in.getIntOr("entityMargin", 0);
			snap.flyingSpeed = in.getFloatOr("flyingSpeed", 0.05F);
			snap.walkingSpeed = in.getFloatOr("walkingSpeed", 0.1F);
			snap.enchantmentSeed = in.getIntOr("enchantmentSeed", 0);
			snap.enchantSeedCaptured = in.getBooleanOr("enchantSeedCaptured", false);
			snap.respawnConfig = in.read("respawn", ServerPlayer.RespawnConfig.CODEC).orElse(null);
			return snap;
		}
	}
}

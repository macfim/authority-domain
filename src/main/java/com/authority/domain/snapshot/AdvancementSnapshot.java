package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.authority.domain.AuthorityDomain;
import com.mojang.serialization.Codec;

import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;

/**
 * The advancements the player had already earned when the Matrix was set. On a loop, any advancement
 * earned SINCE then is revoked — so the redo rewinds the achievements you popped too, not just blocks
 * and mobs. The ones you already had are left untouched.
 */
public final class AdvancementSnapshot {
	private final Set<String> earned; // advancement ids that were done at set-time

	private AdvancementSnapshot(Set<String> earned) {
		this.earned = earned;
	}

	/** Record which advancements are already complete right now. */
	public static AdvancementSnapshot capture(ServerPlayer player) {
		Set<String> earned = new HashSet<>();
		MinecraftServer server = player.level().getServer();
		if (server != null) {
			PlayerAdvancements adv = player.getAdvancements();
			for (AdvancementHolder h : server.getAdvancements().getAllAdvancements()) {
				if (adv.getOrStartProgress(h).isDone()) {
					earned.add(h.id().toString());
				}
			}
		}
		return new AdvancementSnapshot(earned);
	}

	/** Revoke every advancement the player completed since the Matrix was set. */
	public void restore(ServerPlayer player) {
		MinecraftServer server = player.level().getServer();
		if (server == null) {
			return;
		}
		PlayerAdvancements adv = player.getAdvancements();
		for (AdvancementHolder h : server.getAdvancements().getAllAdvancements()) {
			if (earned.contains(h.id().toString())) {
				continue; // had it when the Matrix was set — keep it
			}
			AdvancementProgress progress = adv.getOrStartProgress(h);
			if (!progress.isDone()) {
				continue; // not earned during this loop
			}
			// Revoke every completed criterion so the advancement un-pops.
			List<String> done = new ArrayList<>();
			progress.getCompletedCriteria().forEach(done::add);
			for (String criterion : done) {
				adv.revoke(h, criterion);
			}
		}
	}

	public CompoundTag toTag(HolderLookup.Provider provider) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
			out.store("earned", Codec.STRING.listOf(), new ArrayList<>(earned));
			return out.buildResult();
		}
	}

	public static AdvancementSnapshot fromTag(HolderLookup.Provider provider, CompoundTag tag) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			ValueInput in = TagValueInput.create(reporter, provider, tag);
			return new AdvancementSnapshot(
					new HashSet<>(in.read("earned", Codec.STRING.listOf()).orElse(List.of())));
		}
	}
}

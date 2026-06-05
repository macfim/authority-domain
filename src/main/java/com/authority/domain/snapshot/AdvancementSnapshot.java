package com.authority.domain.snapshot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
 * The advancement progress the player had when the Matrix was set. On a loop, only progress earned SINCE
 * then is rewound; what you already had is left untouched.
 *
 * <p>Captured PER CRITERION, not per whole advancement: a multi-criterion advancement (Adventuring Time,
 * A Balanced Diet, Monsters Hunted, …) whose LAST criterion is completed during the armed window must
 * lose only that one criterion on a loop, never the dozens you'd already banked at the anchor. Restore
 * revokes exactly the criteria that are complete now but were not at set-time.
 *
 * <p>Recipe-unlock "advancements" ({@code recipes/...}) are deliberately excluded from both capture and
 * restore — rewinding them would silently RE-LOCK crafting recipes the player has discovered, which is a
 * UI regression, not a meaningful achievement to undo.
 */
public final class AdvancementSnapshot {
	/** advancement id -> the criteria already complete at set-time (recipe advancements excluded). */
	private final Map<String, Set<String>> completedCriteria;
	/**
	 * Back-compat: advancement ids that an OLD save recorded (per-whole-advancement "earned" list, before
	 * the per-criterion format). These were fully done at the old anchor, so they are skipped entirely on
	 * restore — never converted to a partial revoke that could wipe a pre-existing advancement on upgrade.
	 */
	private final Set<String> legacyEarned;

	private AdvancementSnapshot(Map<String, Set<String>> completedCriteria, Set<String> legacyEarned) {
		this.completedCriteria = completedCriteria;
		this.legacyEarned = legacyEarned;
	}

	/** Recipe-unlock advancement (its loss would re-lock a crafting recipe, not undo an achievement). */
	private static boolean isRecipe(AdvancementHolder h) {
		return h.id().getPath().startsWith("recipes/");
	}

	/** Record which criteria of each (non-recipe) advancement are already complete right now. */
	public static AdvancementSnapshot capture(ServerPlayer player) {
		Map<String, Set<String>> completed = new HashMap<>();
		MinecraftServer server = player.level().getServer();
		if (server != null) {
			PlayerAdvancements adv = player.getAdvancements();
			for (AdvancementHolder h : server.getAdvancements().getAllAdvancements()) {
				if (isRecipe(h)) {
					continue;
				}
				AdvancementProgress progress = adv.getOrStartProgress(h);
				Set<String> done = new HashSet<>();
				progress.getCompletedCriteria().forEach(done::add);
				if (!done.isEmpty()) {
					completed.put(h.id().toString(), done);
				}
			}
		}
		return new AdvancementSnapshot(completed, Set.of());
	}

	/** Revoke only the criteria the player completed since the Matrix was set. */
	public void restore(ServerPlayer player) {
		MinecraftServer server = player.level().getServer();
		if (server == null) {
			return;
		}
		PlayerAdvancements adv = player.getAdvancements();
		for (AdvancementHolder h : server.getAdvancements().getAllAdvancements()) {
			if (isRecipe(h)) {
				continue; // never re-lock a discovered recipe
			}
			String id = h.id().toString();
			if (legacyEarned.contains(id)) {
				continue; // old-format save: this was fully earned at the anchor — keep it whole
			}
			AdvancementProgress progress = adv.getOrStartProgress(h);
			Set<String> atCapture = completedCriteria.getOrDefault(id, Set.of());
			// Snapshot the now-complete criteria first; revoke() mutates the progress as we go.
			List<String> nowDone = new ArrayList<>();
			progress.getCompletedCriteria().forEach(nowDone::add);
			for (String criterion : nowDone) {
				if (!atCapture.contains(criterion)) {
					adv.revoke(h, criterion); // completed during the armed window — undo just this criterion
				}
			}
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	private static final Codec<Map<String, List<String>>> COMPLETED_CODEC =
			Codec.unboundedMap(Codec.STRING, Codec.STRING.listOf());

	public CompoundTag toTag(HolderLookup.Provider provider) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
			Map<String, List<String>> asLists = new HashMap<>();
			completedCriteria.forEach((k, v) -> asLists.put(k, new ArrayList<>(v)));
			out.store("completed", COMPLETED_CODEC, asLists);
			return out.buildResult();
		}
	}

	public static AdvancementSnapshot fromTag(HolderLookup.Provider provider, CompoundTag tag) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			ValueInput in = TagValueInput.create(reporter, provider, tag);
			Map<String, Set<String>> completed = new HashMap<>();
			in.read("completed", COMPLETED_CODEC).orElse(Map.of())
					.forEach((k, v) -> completed.put(k, new HashSet<>(v)));
			// Back-compat: an OLD save wrote a flat "earned" list of whole-advancement ids. Carry it as the
			// legacy set so those advancements are preserved (not partially revoked) on the next loop.
			Set<String> legacy = new HashSet<>(in.read("earned", Codec.STRING.listOf()).orElse(List.of()));
			return new AdvancementSnapshot(completed, legacy);
		}
	}
}

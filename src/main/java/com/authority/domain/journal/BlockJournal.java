package com.authority.domain.journal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.authority.domain.AuthorityDomain;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;

/**
 * The "time travel" change journal for blocks. While a Matrix is active, the first time any
 * position changes (via the {@code Level.setBlock} mixin) its ORIGINAL state — and block-entity
 * NBT, if any — is recorded. On a loop the journal undoes exactly those changes, anywhere in the
 * anchor dimension, then clears (staying armed so the next loop tracks afresh).
 *
 * <p>Single-player: one global journal, mutated only on the server thread. World generation does
 * NOT route through {@code Level.setBlock} (it writes ProtoChunk via WorldGenRegion), so it is
 * structurally excluded from journaling.
 */
public final class BlockJournal {
	/** Restore without neighbour cascades, drops, or block-entity side effects, but notify clients. */
	private static final int RESTORE_FLAGS =
			Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE
					| Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

	/** Hard cap on distinct journaled positions (first-change-wins keeps it ~1 per position). */
	private static final int BLOCK_CAP = 200_000;

	/** One journaled position: the state to revert to, and its block-entity NBT (or null). */
	public record Entry(BlockState original, CompoundTag blockEntityNbt) {
	}

	/** Persistence form of one journaled position. */
	private record SavedBlock(BlockPos pos, BlockState state, Optional<CompoundTag> be) {
		static final Codec<SavedBlock> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				BlockPos.CODEC.fieldOf("pos").forGetter(SavedBlock::pos),
				BlockState.CODEC.fieldOf("state").forGetter(SavedBlock::state),
				CompoundTag.CODEC.optionalFieldOf("be").forGetter(SavedBlock::be))
				.apply(instance, SavedBlock::new));
	}

	private static final Map<BlockPos, Entry> JOURNAL = new HashMap<>();
	private static volatile boolean active = false;
	private static boolean restoring = false;
	private static ResourceKey<Level> anchorDim = null;
	private static boolean warnedCap = false;

	private BlockJournal() {
	}

	public static boolean isActive() {
		return active;
	}

	public static boolean isRestoring() {
		return restoring;
	}

	/** Begin journaling for a Matrix anchored in {@code dimension}. */
	public static void arm(ResourceKey<Level> dimension) {
		JOURNAL.clear();
		anchorDim = dimension;
		warnedCap = false;
		active = true;
	}

	public static void disarm() {
		active = false;
		anchorDim = null;
		JOURNAL.clear();
	}

	/**
	 * Record the ORIGINAL state at {@code pos} the first time it is about to change. Called from
	 * the mixin HEAD, so the level still holds the pre-change state.
	 */
	public static void recordOriginal(ServerLevel level, BlockPos pos) {
		if (anchorDim != null && !level.dimension().equals(anchorDim)) {
			return; // only the Matrix's own dimension is rewound (v1)
		}
		if (JOURNAL.size() >= BLOCK_CAP) {
			if (!warnedCap) {
				warnedCap = true;
				AuthorityDomain.LOGGER.warn(
						"[Authority: Domain] Block journal reached {} positions; further changes won't rewind. Use /matrix clear and set a fresh Matrix.",
						BLOCK_CAP);
			}
			return;
		}
		BlockPos key = pos.immutable();
		if (JOURNAL.containsKey(key)) {
			return; // first-change-wins
		}
		BlockState original = level.getBlockState(key);
		CompoundTag beNbt = null;
		BlockEntity be = level.getBlockEntity(key);
		if (be != null) {
			beNbt = be.saveWithFullMetadata(level.registryAccess());
		}
		JOURNAL.put(key, new Entry(original, beNbt));
	}

	/** Undo every recorded change: states first, then block-entity contents. Clears the log after. */
	public static void restore(ServerLevel level) {
		if (JOURNAL.isEmpty()) {
			return;
		}
		restoring = true;
		try {
			// Pass 1: block states (recreates the correct empty block entity of the right type).
			for (Map.Entry<BlockPos, Entry> e : JOURNAL.entrySet()) {
				BlockPos pos = e.getKey();
				BlockState target = e.getValue().original();
				if (!level.getBlockState(pos).equals(target)) {
					level.setBlock(pos, target, RESTORE_FLAGS);
				}
			}
			// Pass 2: refill block-entity contents.
			HolderLookup.Provider provider = level.registryAccess();
			try (ProblemReporter.ScopedCollector reporter =
					new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
				for (Map.Entry<BlockPos, Entry> e : JOURNAL.entrySet()) {
					CompoundTag nbt = e.getValue().blockEntityNbt();
					if (nbt == null) {
						continue;
					}
					BlockPos pos = e.getKey();
					if (!level.isLoaded(pos)) {
						continue;
					}
					BlockEntity be = level.getBlockEntity(pos);
					if (be == null) {
						continue; // restored block is no longer a block entity; state already correct
					}
					be.loadWithComponents(TagValueInput.create(reporter, provider, nbt));
					be.setChanged();
				}
			}
		} finally {
			restoring = false;
		}
		// Loop again from the same checkpoint: clear the log but stay armed.
		JOURNAL.clear();
	}

	// ---- persistence ----------------------------------------------------------------------

	/** Serialize the whole journal (entries + anchor dimension + armed flag) for SavedData. */
	public static CompoundTag toTag(HolderLookup.Provider provider) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
			out.putBoolean("active", active);
			if (anchorDim != null) {
				out.store("dim", Level.RESOURCE_KEY_CODEC, anchorDim);
			}
			List<SavedBlock> list = new ArrayList<>(JOURNAL.size());
			for (Map.Entry<BlockPos, Entry> e : JOURNAL.entrySet()) {
				list.add(new SavedBlock(e.getKey(), e.getValue().original(),
						Optional.ofNullable(e.getValue().blockEntityNbt())));
			}
			out.store("blocks", SavedBlock.CODEC.listOf(), list);
			return out.buildResult();
		}
	}

	/** Repopulate the journal from a saved tag (on world load). */
	public static void loadFrom(HolderLookup.Provider provider, CompoundTag tag) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			ValueInput in = TagValueInput.create(reporter, provider, tag);
			JOURNAL.clear();
			warnedCap = false;
			active = in.getBooleanOr("active", false);
			anchorDim = in.read("dim", Level.RESOURCE_KEY_CODEC).orElse(null);
			for (SavedBlock sb : in.read("blocks", SavedBlock.CODEC.listOf()).orElse(List.of())) {
				JOURNAL.put(sb.pos().immutable(), new Entry(sb.state(), sb.be().orElse(null)));
			}
		}
	}
}

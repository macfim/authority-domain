package com.authority.domain.journal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;

/**
 * The "time travel" change journal for blocks. While a Matrix is active, the first time any
 * position changes (via the {@code Level.setBlock} mixin) its ORIGINAL state — and block-entity
 * NBT, if any — is recorded, keyed by dimension. On a loop the journal undoes exactly those
 * changes <em>in every dimension</em>, then clears (staying armed so the next loop tracks afresh).
 *
 * <p>Multi-dimension (v2): a journal per {@link ResourceKey} dimension, so changes you make in the
 * Nether/End while a Matrix is set are reverted too — not just the anchor dimension. World
 * generation does NOT route through {@code Level.setBlock} (it writes ProtoChunk via
 * WorldGenRegion), so it is structurally excluded from journaling.
 *
 * <p><b>Single-player only.</b> The journal is a static singleton, so it models exactly one armed
 * Matrix at a time. {@code MatrixStore} persists one copy of it; in a hypothetical multi-player
 * setup the last-loaded player's journal would clobber the others. {@code SnapshotManager.bindStore}
 * guards against that.
 */
public final class BlockJournal {
	/**
	 * Restore without neighbour cascades, drops, block-entity side effects, or onPlace side effects —
	 * but notify clients. SKIP_ON_PLACE matters: without it each restored block runs its onPlace hook
	 * mid-restore, so a carved pumpkin completing a golem pattern ASSEMBLES the golem (consuming the
	 * just-restored blocks), a sponge re-absorbs restored water, etc. — all while journaling is
	 * suppressed, permanently mutating the rewound world.
	 */
	private static final int RESTORE_FLAGS =
			Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS
					| Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS | Block.UPDATE_SKIP_ON_PLACE;

	/**
	 * Current cap, read from config (clamped to a sane minimum so a tiny value can't break protection).
	 * Public for /matrix diagnose.
	 */
	public static int cap() {
		return Math.max(1_000, DomainConfig.get().blockJournalCap);
	}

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

	/** Persistence form of one dimension's journal. */
	private record SavedDim(ResourceKey<Level> dim, List<SavedBlock> blocks) {
		static final Codec<SavedDim> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Level.RESOURCE_KEY_CODEC.fieldOf("dim").forGetter(SavedDim::dim),
				SavedBlock.CODEC.listOf().fieldOf("blocks").forGetter(SavedDim::blocks))
				.apply(instance, SavedDim::new));
	}

	/** dimension -> (position -> original state). */
	private static final Map<ResourceKey<Level>, Map<BlockPos, Entry>> JOURNALS = new HashMap<>();
	private static volatile boolean active = false;
	// Volatile to match its documented contract as a guard flag read from the setBlock mixin. All writes
	// (restoreAll) and reads currently happen on the server thread, so this is defence-in-depth, not a
	// current correctness requirement — but it keeps the "static volatiles" guarantee honest.
	private static volatile boolean restoring = false;
	private static boolean warnedCap = false;
	/**
	 * Sticky flag: a loop ran while the cap was hit, so that rewind reverted only the first {@link #cap()}
	 * positions and the world is now permanently desynced from the checkpoint. Stays set (keeping the in-game
	 * "memory full — re-set Matrix" warning visible) until a fresh {@code /matrix set}, since {@code warnedCap}
	 * itself is cleared by the restore.
	 */
	private static boolean lastRewindPartial = false;

	/**
	 * Cached serialized form + a dirty flag. The periodic ~30s flush re-serializes the whole store; on
	 * a large journal that re-builds up to {@link #cap()} entries on the main thread every flush.
	 * We only rebuild the tag when the journal actually changed, so an idle armed Matrix costs nothing.
	 */
	private static boolean dirty = true;
	private static CompoundTag cachedTag = null;

	private BlockJournal() {
	}

	public static boolean isActive() {
		return active;
	}

	public static boolean isRestoring() {
		return restoring;
	}

	/**
	 * True while the journal is dropping changes at its cap, OR a past loop rewound only partially because
	 * of the cap — either way the player should re-anchor, so the warning stays up until a fresh /matrix set.
	 */
	public static boolean isCapReached() {
		return warnedCap || lastRewindPartial;
	}

	/** Begin journaling block changes in EVERY dimension until the loop or /matrix clear. */
	public static void arm() {
		JOURNALS.clear();
		warnedCap = false;
		lastRewindPartial = false; // a fresh anchor clears any "last rewind was incomplete" warning
		active = true;
		dirty = true;
	}

	public static void disarm() {
		active = false;
		JOURNALS.clear();
		warnedCap = false;
		// Clear the sticky "last rewind was partial (cap hit)" flag too, so /matrix clear fully resets the
		// journal's degraded-protection state instead of leaking a stale FULL warning into the next session.
		lastRewindPartial = false;
		dirty = true;
	}

	private static int totalSize() {
		int n = 0;
		for (Map<BlockPos, Entry> m : JOURNALS.values()) {
			n += m.size();
		}
		return n;
	}

	/** Distinct positions currently journaled across all dimensions (for /matrix diagnose). */
	public static int journaledCount() {
		return totalSize();
	}

	/**
	 * Record the ORIGINAL state at {@code pos} the first time it is about to change. Called from
	 * the mixin HEAD, so the level still holds the pre-change state. Records in whatever dimension
	 * the change happens.
	 */
	public static void recordOriginal(ServerLevel level, BlockPos pos) {
		if (!active) {
			return;
		}
		if (totalSize() >= cap()) {
			if (!warnedCap) {
				warnedCap = true;
				AuthorityDomain.LOGGER.warn(
						"[Authority: Domain] Block journal reached {} positions; further changes won't rewind. Use /matrix clear and set a fresh Matrix.",
						cap());
			}
			return;
		}
		Map<BlockPos, Entry> map = JOURNALS.computeIfAbsent(level.dimension(), k -> new HashMap<>());
		BlockPos key = pos.immutable();
		if (map.containsKey(key)) {
			return; // first-change-wins
		}
		BlockState original = level.getBlockState(key);
		CompoundTag beNbt = null;
		BlockEntity be = level.getBlockEntity(key);
		if (be != null) {
			beNbt = be.saveWithFullMetadata(level.registryAccess());
		}
		map.put(key, new Entry(original, beNbt));
		dirty = true;
	}

	/** Undo every recorded change in every dimension, then clear the log (staying armed). */
	public static void restoreAll(MinecraftServer server) {
		if (JOURNALS.isEmpty()) {
			return;
		}
		restoring = true;
		try {
			for (Map.Entry<ResourceKey<Level>, Map<BlockPos, Entry>> dimEntry : JOURNALS.entrySet()) {
				ServerLevel level = server.getLevel(dimEntry.getKey());
				if (level == null) {
					// A dimension with journaled changes is no longer loaded (e.g. left it mid-loop):
					// those changes can't be reverted on this restore. Surface it instead of silently
					// dropping them.
					AuthorityDomain.LOGGER.warn(
							"[Authority: Domain] Dimension {} has journaled changes but is not loaded; "
									+ "those changes won't rewind on this loop.",
							dimEntry.getKey());
					continue;
				}
				restoreLevel(level, dimEntry.getValue());
			}
		} finally {
			restoring = false;
			// Clear the log in the finally so a dimension restore that throws can't leave a stale journal
			// that re-reverts on the next loop (or keeps counting toward the cap). We loop again from the
			// same checkpoint, so the journal is cleared but the Matrix stays armed for the next death.
			if (warnedCap) {
				lastRewindPartial = true; // this rewind only reverted up to the cap — keep warning the player
			}
			JOURNALS.clear();
			warnedCap = false;
			dirty = true;
		}
	}

	/** Restore one dimension's journal: block states first, then block-entity contents. */
	private static void restoreLevel(ServerLevel level, Map<BlockPos, Entry> map) {
		for (Map.Entry<BlockPos, Entry> e : map.entrySet()) {
			BlockPos pos = e.getKey();
			BlockState target = e.getValue().original();
			if (!level.getBlockState(pos).equals(target)) {
				level.setBlock(pos, target, RESTORE_FLAGS);
			}
		}
		// Clear the scheduled block-tick / fluid-tick queues at the reverted positions. A fluid/redstone/crop
		// tick queued by the undone timeline would otherwise fire a tick AFTER the end-of-tick restore and
		// re-mutate the geometry we just rolled back (flowing water re-spreading from a reverted position, a
		// repeater/observer re-pulsing a reverted block). Scoped to EXACTLY the journaled positions, gated by config.
		if (DomainConfig.get().rewindBlockTicks && !map.isEmpty()) {
			clearScheduledTicks(level, map.keySet());
		}
		HolderLookup.Provider provider = level.registryAccess();
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			for (Map.Entry<BlockPos, Entry> e : map.entrySet()) {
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
				// setChanged only marks the chunk disk-dirty; also push the block-entity payload to clients
				// so reverted sign text / lectern page / decorated-pot contents don't render stale until the
				// chunk reloads.
				level.getChunkSource().blockChanged(pos);
				// Re-evaluate adjacent comparators reading this block-entity's fill level (same reason as
				// ContainerSnapshot — the wholesale NBT reload bypasses the vanilla comparator-update path).
				if (DomainConfig.get().rewindComparatorUpdates) {
					level.updateNeighbourForOutputSignal(pos, level.getBlockState(pos).getBlock());
				}
			}
		}
	}

	/**
	 * Clear both scheduled-tick queues at EXACTLY the journaled positions (a 1-block box each), so a
	 * fluid/redstone/crop tick queued by the undone timeline can't re-fire on a reverted block — without
	 * touching ticks at untouched positions that merely fall inside the journal's bounding hull (clearing
	 * by the hull would, e.g., freeze a free-running redstone clock the player never altered).
	 */
	private static void clearScheduledTicks(ServerLevel level, Set<BlockPos> positions) {
		for (BlockPos pos : positions) {
			BoundingBox single = new BoundingBox(pos);
			level.getBlockTicks().clearArea(single);
			level.getFluidTicks().clearArea(single);
		}
	}

	// ---- persistence ----------------------------------------------------------------------

	/** Serialize the whole multi-dimension journal (entries per dimension + armed flag). */
	public static CompoundTag toTag(HolderLookup.Provider provider) {
		if (!dirty && cachedTag != null) {
			return cachedTag;
		}
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			TagValueOutput out = TagValueOutput.createWithContext(reporter, provider);
			out.putBoolean("active", active);
			// Persist the sticky "last rewind was partial (cap hit)" flag so the in-game "memory full —
			// re-set Matrix" warning survives a relog instead of silently vanishing while the world stays
			// desynced past the cap.
			out.putBoolean("lastRewindPartial", lastRewindPartial);
			List<SavedDim> dims = new ArrayList<>();
			for (Map.Entry<ResourceKey<Level>, Map<BlockPos, Entry>> dimEntry : JOURNALS.entrySet()) {
				List<SavedBlock> list = new ArrayList<>(dimEntry.getValue().size());
				for (Map.Entry<BlockPos, Entry> e : dimEntry.getValue().entrySet()) {
					list.add(new SavedBlock(e.getKey(), e.getValue().original(),
							Optional.ofNullable(e.getValue().blockEntityNbt())));
				}
				dims.add(new SavedDim(dimEntry.getKey(), list));
			}
			out.store("dims", SavedDim.CODEC.listOf(), dims);
			cachedTag = out.buildResult();
			dirty = false;
			return cachedTag;
		}
	}

	/** Repopulate the journal from a saved tag (on world load). Tolerant of an empty/old tag. */
	public static void loadFrom(HolderLookup.Provider provider, CompoundTag tag) {
		try (ProblemReporter.ScopedCollector reporter =
				new ProblemReporter.ScopedCollector(AuthorityDomain.LOGGER)) {
			ValueInput in = TagValueInput.create(reporter, provider, tag);
			JOURNALS.clear();
			warnedCap = false;
			active = in.getBooleanOr("active", false);
			lastRewindPartial = in.getBooleanOr("lastRewindPartial", false);
			for (SavedDim sd : in.read("dims", SavedDim.CODEC.listOf()).orElse(List.of())) {
				Map<BlockPos, Entry> map = JOURNALS.computeIfAbsent(sd.dim(), k -> new HashMap<>());
				for (SavedBlock sb : sd.blocks()) {
					map.put(sb.pos().immutable(), new Entry(sb.state(), sb.be().orElse(null)));
				}
			}
			dirty = true;
			cachedTag = null;
		}
	}
}

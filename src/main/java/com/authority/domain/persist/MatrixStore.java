package com.authority.domain.persist;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * Persists each player's Matrix across quit/relog. Stored in the overworld's data storage
 * (data/authority_domain/matrix.dat). Each entry holds the four already-serialized snapshot tags;
 * the registry-aware codecs inside them are handled when the snapshots build their own tags, so
 * the store itself only needs the opaque {@link CompoundTag} codec.
 */
public final class MatrixStore extends SavedData {

	/**
	 * Current on-disk schema version, written into every {@link MatrixData}. Saves written before
	 * this field existed read back as {@code 0}. Bump this when the meaning of a stored field changes
	 * (not merely when one is added — new fields use {@code optionalFieldOf}), and branch on it in
	 * {@code SnapshotManager.bindStore} to migrate or to refuse a newer-than-known save gracefully.
	 */
	public static final int CURRENT_SCHEMA = 1;

	/** One player's serialized Matrix: the snapshot tags + loop count + mental burden + owning UUID. */
	public record MatrixData(UUID owner, CompoundTag player, CompoundTag entities, CompoundTag world,
			CompoundTag journal, int loops, CompoundTag containers, double burden, CompoundTag advancements,
			CompoundTag raids, long armId, boolean pendingLoop, int schemaVersion, CompoundTag dragonFight) {
		static final Codec<MatrixData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				UUIDUtil.STRING_CODEC.fieldOf("owner").forGetter(MatrixData::owner),
				// "player" stays required: a Matrix with no player anchor is meaningless, so a missing
				// or corrupt player tag should drop just that Matrix (caught in bindStore) rather than
				// load a bogus one at the world origin.
				CompoundTag.CODEC.fieldOf("player").forGetter(MatrixData::player),
				// The remaining layers degrade gracefully: an empty tag means "nothing to rewind there",
				// and each layer's fromTag tolerates an empty tag, so a partially-corrupt save still loads.
				CompoundTag.CODEC.optionalFieldOf("entities", new CompoundTag()).forGetter(MatrixData::entities),
				CompoundTag.CODEC.optionalFieldOf("world", new CompoundTag()).forGetter(MatrixData::world),
				CompoundTag.CODEC.optionalFieldOf("journal", new CompoundTag()).forGetter(MatrixData::journal),
				// optionalFieldOf keeps older saves (written before these fields existed) loadable.
				Codec.INT.optionalFieldOf("loops", 0).forGetter(MatrixData::loops),
				CompoundTag.CODEC.optionalFieldOf("containers", new CompoundTag()).forGetter(MatrixData::containers),
				Codec.DOUBLE.optionalFieldOf("burden", 0.0).forGetter(MatrixData::burden),
				CompoundTag.CODEC.optionalFieldOf("advancements", new CompoundTag()).forGetter(MatrixData::advancements),
				CompoundTag.CODEC.optionalFieldOf("raids", new CompoundTag()).forGetter(MatrixData::raids),
				// The spawn-prune nonce; older saves (and pre-nonce ones) default to 0.
				Codec.LONG.optionalFieldOf("armId", 0L).forGetter(MatrixData::armId),
				// A loop scheduled by a death veto but not yet run (crash/quit between the veto and the
				// end-of-tick rewind). Persisted so it replays on relog instead of erasing the death for free.
				Codec.BOOL.optionalFieldOf("pendingLoop", false).forGetter(MatrixData::pendingLoop),
				Codec.INT.optionalFieldOf("schemaVersion", 0).forGetter(MatrixData::schemaVersion),
				// The End boss-fight layer; older saves default to an empty (absent) tag.
				CompoundTag.CODEC.optionalFieldOf("dragonFight", new CompoundTag()).forGetter(MatrixData::dragonFight))
				.apply(instance, MatrixData::new));
	}

	private static final Codec<MatrixStore> CODEC =
			MatrixData.CODEC.listOf().xmap(list -> new MatrixStore(list), store -> store.matrices);

	public static final SavedDataType<MatrixStore> TYPE = new SavedDataType<>(
			Identifier.fromNamespaceAndPath("authority_domain", "matrix"),
			MatrixStore::new,
			CODEC,
			DataFixTypes.LEVEL);

	private List<MatrixData> matrices;

	public MatrixStore() {
		this.matrices = new ArrayList<>();
	}

	private MatrixStore(List<MatrixData> matrices) {
		this.matrices = new ArrayList<>(matrices);
	}

	public List<MatrixData> matrices() {
		return matrices;
	}

	public void set(List<MatrixData> matrices) {
		this.matrices = new ArrayList<>(matrices);
		setDirty();
	}
}

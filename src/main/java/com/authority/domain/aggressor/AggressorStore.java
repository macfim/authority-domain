package com.authority.domain.aggressor;

import com.mojang.serialization.Codec;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * Persists the "Aggressor of the Domain" state across quit/relog, in its OWN file
 * ({@code data/authority_domain/aggressor.dat}) — deliberately separate from the Matrix store (so it
 * can never disturb that store's carefully back-compatible codec) and from the Enemy-Read store, mirroring
 * the same isolation principle. The state survives even when no Matrix is set: a foe's worsening
 * mind-fracture, and the permanent ruin of one whose mind has shattered, are properties of the creature,
 * not of any single armed Domain.
 *
 * <p>The payload is one opaque {@link CompoundTag} owned by {@link AggressorManager}: a {@code fracture}
 * sub-tag mapping each foe's UUID to its current (decaying) fracture value, and a {@code broken} sub-tag
 * listing the UUIDs whose minds have shattered for good. Both are keyed PER INDIVIDUAL FOE by UUID, so a
 * rewind-restored creature (same UUID) is recognised as the same tormentor across loops. Single-player, so
 * the maps aren't partitioned per player — which also sidesteps the dev-UUID churn the Matrix store defends
 * against.
 */
public final class AggressorStore extends SavedData {

	private static final Codec<AggressorStore> CODEC =
			CompoundTag.CODEC.xmap(AggressorStore::new, store -> store.data);

	public static final SavedDataType<AggressorStore> TYPE = new SavedDataType<>(
			Identifier.fromNamespaceAndPath("authority_domain", "aggressor"),
			AggressorStore::new,
			CODEC,
			DataFixTypes.LEVEL);

	private CompoundTag data;

	public AggressorStore() {
		this.data = new CompoundTag();
	}

	private AggressorStore(CompoundTag data) {
		this.data = data != null ? data : new CompoundTag();
	}

	public CompoundTag data() {
		return data;
	}

	public void setData(CompoundTag data) {
		this.data = data != null ? data : new CompoundTag();
		setDirty();
	}
}

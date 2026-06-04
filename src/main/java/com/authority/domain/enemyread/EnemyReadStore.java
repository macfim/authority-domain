package com.authority.domain.enemyread;

import com.mojang.serialization.Codec;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * Persists the player's Enemy-Read knowledge across quit/relog, in its OWN file
 * ({@code data/authority_domain/enemy_read.dat}) — deliberately separate from the Matrix store so it
 * can never disturb that store's carefully back-compatible codec, and so knowledge survives even when
 * no Matrix is set (you keep what you've learned regardless of whether a Domain is armed).
 *
 * <p>The payload is one opaque {@link CompoundTag} owned by {@link EnemyReadManager} (an {@code active}
 * sub-tag of fast-fading per-fight read and a {@code library} sub-tag of the glacial lifetime tally).
 * Because the mod is single-player, the read is global (not UUID-keyed) — which also sidesteps the
 * dev-UUID churn trap that the Matrix store has to defend against with adoption logic.
 */
public final class EnemyReadStore extends SavedData {

	private static final Codec<EnemyReadStore> CODEC =
			CompoundTag.CODEC.xmap(EnemyReadStore::new, store -> store.data);

	public static final SavedDataType<EnemyReadStore> TYPE = new SavedDataType<>(
			Identifier.fromNamespaceAndPath("authority_domain", "enemy_read"),
			EnemyReadStore::new,
			CODEC,
			DataFixTypes.LEVEL);

	private CompoundTag data;

	public EnemyReadStore() {
		this.data = new CompoundTag();
	}

	private EnemyReadStore(CompoundTag data) {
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

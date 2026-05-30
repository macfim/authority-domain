package com.authority.domain.mixin;

import com.authority.domain.journal.BlockJournal;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Records the original block (and block-entity NBT) at every position gameplay/redstone/fluids are
 * about to change, the first time each changes while a Matrix is active. Targets the 4-arg
 * {@code setBlock} that the 3-arg form delegates to, so a single hook catches every server write.
 * World generation writes through WorldGenRegion/ProtoChunk, never {@code Level.setBlock}, so it is
 * structurally excluded.
 */
@Mixin(Level.class)
public abstract class LevelSetBlockMixin {

	@Inject(
			method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
			at = @At("HEAD"))
	private void authority_domain$journalBeforeSetBlock(BlockPos pos, BlockState newState, int flags,
			int recursionLeft, CallbackInfoReturnable<Boolean> cir) {
		// Cheapest gates first (volatile reads), then the type check.
		if (!BlockJournal.isActive() || BlockJournal.isRestoring()) {
			return;
		}
		if (((Object) this) instanceof ServerLevel level && !level.isClientSide()) {
			BlockJournal.recordOriginal(level, pos);
		}
	}
}

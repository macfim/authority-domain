package com.authority.domain.command;

import com.authority.domain.AuthorityDomain;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * Registers {@code /matrix set|clear|status}. The Matrix is set by a spoken command
 * (no item), matching Aldebaran's "say a word" activation.
 */
public final class MatrixCommand {
	private MatrixCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("matrix")
				.then(Commands.literal("set").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					AuthorityDomain.SNAPSHOTS.capture(player);
					ctx.getSource().sendSuccess(
							() -> Component.literal("§dMatrix set. §7The Domain is anchored to this moment."),
							false);
					return 1;
				}))
				.then(Commands.literal("clear").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					AuthorityDomain.SNAPSHOTS.clear(player);
					ctx.getSource().sendSuccess(
							() -> Component.literal("§7The Domain collapses. No checkpoint remains."),
							false);
					return 1;
				}))
				.then(Commands.literal("status").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					ctx.getSource().sendSuccess(
							() -> Component.literal(AuthorityDomain.SNAPSHOTS.status(player)),
							false);
					return 1;
				}))
				.then(Commands.literal("radius")
						.then(Commands.argument("blocks", IntegerArgumentType.integer(8, 256))
								.executes(ctx -> {
									int blocks = IntegerArgumentType.getInteger(ctx, "blocks");
									AuthorityDomain.SNAPSHOTS.setRadius(blocks);
									ctx.getSource().sendSuccess(() -> Component.literal(
											"§dDomain radius set to §f" + blocks
													+ "§d. §7Applies to your next /matrix set."),
											false);
									return 1;
								}))));
	}
}

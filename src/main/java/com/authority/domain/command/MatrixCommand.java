package com.authority.domain.command;

import java.util.Locale;

import com.authority.domain.AuthorityDomain;
import com.authority.domain.config.DomainConfig;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * Registers {@code /matrix set|clear|status|radius|config}. The Matrix is set by a spoken command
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
				.then(Commands.literal("show").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					if (AuthorityDomain.SNAPSHOTS.showBoundary(player)) {
						ctx.getSource().sendSuccess(() -> Component.literal(
								"§dThe Domain's edge shimmers into view."), false);
						return 1;
					}
					ctx.getSource().sendFailure(Component.literal(
							"§cNo Matrix set — there is no Domain to reveal."));
					return 0;
				}))
				.then(Commands.literal("radius")
						.then(Commands.argument("blocks", IntegerArgumentType.integer(8, 256))
								.executes(ctx -> {
									int blocks = IntegerArgumentType.getInteger(ctx, "blocks");
									AuthorityDomain.SNAPSHOTS.setRadius(blocks);
									DomainConfig.get().defaultRadius = blocks;
									DomainConfig.save();
									ctx.getSource().sendSuccess(() -> Component.literal(
											"§dDomain radius set to §f" + blocks
													+ "§d. §7Applies to your next /matrix set."),
											false);
									return 1;
								})))
				.then(Commands.literal("config")
						.executes(ctx -> printConfig(ctx.getSource()))
						.then(Commands.argument("key", StringArgumentType.word())
								.then(Commands.argument("value", StringArgumentType.word())
										.executes(ctx -> applyConfig(ctx.getSource(),
												StringArgumentType.getString(ctx, "key"),
												StringArgumentType.getString(ctx, "value")))))));
	}

	private static boolean parseBool(String v) {
		return v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("on")
				|| v.equalsIgnoreCase("yes");
	}

	private static int applyConfig(CommandSourceStack src, String key, String value) {
		DomainConfig c = DomainConfig.get();
		try {
			switch (key.toLowerCase(Locale.ROOT)) {
				case "toll" -> c.rewindToll = parseBool(value);
				case "darknessafter" -> c.tollDarknessAfterLoops = Integer.parseInt(value);
				case "burdenrecover" -> c.burdenRecoverPerMinute = Double.parseDouble(value);
				case "xptoll" -> c.xpTollLevels = Integer.parseInt(value);
				case "dimtravel" -> c.allowDimensionTravel = parseBool(value);
				case "rewindtime" -> c.rewindTime = parseBool(value);
				case "rewindweather" -> c.rewindWeather = parseBool(value);
				case "rewindentities" -> c.rewindEntities = parseBool(value);
				case "rewindcontainers" -> c.rewindContainers = parseBool(value);
				case "rewindblocks" -> c.rewindBlocks = parseBool(value);
				case "boundary" -> c.boundaryParticles = parseBool(value);
				case "warndistance" -> c.boundaryWarnDistance = Integer.parseInt(value);
				case "aura" -> c.armedAura = parseBool(value);
				case "loopcue" -> c.loopCue = parseBool(value);
				case "deathmemory" -> c.rememberDeathCause = parseBool(value);
				case "radius" -> {
					c.defaultRadius = Integer.parseInt(value);
					AuthorityDomain.SNAPSHOTS.setRadius(c.defaultRadius);
				}
				default -> {
					src.sendFailure(Component.literal(
							"§cUnknown setting '" + key + "'. Type §f/matrix config§c to list them."));
					return 0;
				}
			}
		} catch (NumberFormatException e) {
			src.sendFailure(Component.literal("§c'" + value + "' is not a valid number for '" + key + "'."));
			return 0;
		}
		DomainConfig.save();
		src.sendSuccess(() -> Component.literal("§d" + key + " §7= §f" + value + "§7  (saved)."), false);
		return 1;
	}

	private static int printConfig(CommandSourceStack src) {
		DomainConfig c = DomainConfig.get();
		String msg = "§dAuthority: Domain §7— /matrix config <key> <value>:\n"
				+ "§7 toll=§f" + c.rewindToll + " §7darknessAfter=§f" + c.tollDarknessAfterLoops
				+ " §7burdenRecover=§f" + c.burdenRecoverPerMinute + " §7xpToll=§f" + c.xpTollLevels + "\n"
				+ "§7 dimTravel=§f" + c.allowDimensionTravel
				+ " §7rewind:§ftime=" + c.rewindTime + "§7,§fweather=" + c.rewindWeather
				+ "§7,§fentities=" + c.rewindEntities + "§7,§fcontainers=" + c.rewindContainers
				+ "§7,§fblocks=" + c.rewindBlocks + "\n"
				+ "§7 boundary=§f" + c.boundaryParticles + " §7warnDistance=§f" + c.boundaryWarnDistance
				+ " §7aura=§f" + c.armedAura + " §7loopCue=§f" + c.loopCue
				+ " §7deathMemory=§f" + c.rememberDeathCause + " §7radius=§f" + c.defaultRadius;
		src.sendSuccess(() -> Component.literal(msg), false);
		return 1;
	}
}

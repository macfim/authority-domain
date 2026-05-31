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
					player.sendSystemMessage(Component.literal("§dMatrix set"), true);
					return 1;
				}))
				.then(Commands.literal("clear").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					AuthorityDomain.SNAPSHOTS.clear(player);
					player.sendSystemMessage(Component.literal("§7Matrix cleared"), true);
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
						player.sendSystemMessage(Component.literal("§dShowing Domain edge"), true);
						return 1;
					}
					player.sendSystemMessage(Component.literal("§cNo Matrix set"), true);
					return 0;
				}))
				.then(Commands.literal("radius")
						.then(Commands.argument("blocks", IntegerArgumentType.integer(8, 256))
								.executes(ctx -> {
									ServerPlayer player = ctx.getSource().getPlayerOrException();
									int blocks = IntegerArgumentType.getInteger(ctx, "blocks");
									AuthorityDomain.SNAPSHOTS.setRadius(blocks);
									DomainConfig.get().defaultRadius = blocks;
									DomainConfig.save();
									player.sendSystemMessage(
											Component.literal("§dRadius §f" + blocks), true);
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
				case "loopcue" -> c.loopCue = parseBool(value);
				case "deathmemory" -> c.rememberDeathCause = parseBool(value);
				case "trial" -> c.domainTrial = parseBool(value);
				case "strongermobs" -> c.trialStrongerMobs = parseBool(value);
				case "mobstrength" -> c.trialMobStrength = Math.max(0, Math.min(5, Integer.parseInt(value)));
				case "extraspawns" -> c.trialExtraSpawns = parseBool(value);
				case "maxmobs" -> c.trialMaxMobs = Math.max(0, Math.min(200, Integer.parseInt(value)));
				case "allowcreepers" -> c.trialAllowCreepers = parseBool(value);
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
				+ " §7loopCue=§f" + c.loopCue
				+ " §7deathMemory=§f" + c.rememberDeathCause + " §7radius=§f" + c.defaultRadius + "\n"
				+ "§7 trial=§f" + c.domainTrial + " §7strongerMobs=§f" + c.trialStrongerMobs
				+ " §7mobStrength=§f" + c.trialMobStrength + " §7extraSpawns=§f" + c.trialExtraSpawns
				+ " §7maxMobs=§f" + c.trialMaxMobs + " §7allowCreepers=§f" + c.trialAllowCreepers;
		src.sendSuccess(() -> Component.literal(msg), false);
		return 1;
	}
}

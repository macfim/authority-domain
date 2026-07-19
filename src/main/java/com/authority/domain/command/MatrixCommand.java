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
 * Registers {@code /matrix set|redefine|clear|status|show|history|diagnose|read|radius|preset|config}.
 * The Matrix is set by a spoken command (no item), matching Aldebaran's "say a word" activation — and
 * {@code set} / {@code redefine} mirror its two halves: open the Domain, then move the checkpoint inside it.
 */
public final class MatrixCommand {
	private MatrixCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("matrix")
				// Single-player only by design. The loop's journals/config are static, world-global singletons,
				// so on a world Opened to LAN a guest could disarm the host's Matrix or rewrite the shared
				// config. Gate the whole command tree to a NON-published (pure local) world: this preserves
				// normal single-player use (even without cheats, where it runs at permission 0) and refuses
				// the command entirely once the world is published, where the mod is unsupported anyway.
				.requires(src -> src.getServer() != null && !src.getServer().isPublished())
				.then(Commands.literal("set").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					AuthorityDomain.SNAPSHOTS.capture(player);
					player.sendSystemMessage(Component.translatable(DomainConfig.get().flavorText
							? "authority_domain.set.flavor"
							: "authority_domain.set.plain"), true);
					return 1;
				}))
				// Move the checkpoint forward without ever standing unprotected — the "Matrix Redefinition"
				// half of the activation. Refuses from outside the Domain, where anchoring is a fresh set.
				.then(Commands.literal("redefine").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					return switch (AuthorityDomain.SNAPSHOTS.redefine(player)) {
						case OK -> {
							player.sendSystemMessage(Component.translatable(DomainConfig.get().flavorText
									? "authority_domain.redefine.flavor"
									: "authority_domain.redefine.plain"), true);
							yield 1;
						}
						case NO_MATRIX -> {
							player.sendSystemMessage(
									Component.translatable("authority_domain.redefine.no_matrix"), true);
							yield 0;
						}
						case OUTSIDE -> {
							player.sendSystemMessage(
									Component.translatable("authority_domain.redefine.outside"), true);
							yield 0;
						}
					};
				}))
				.then(Commands.literal("clear").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					AuthorityDomain.SNAPSHOTS.clear(player);
					player.sendSystemMessage(Component.translatable(DomainConfig.get().flavorText
							? "authority_domain.clear.flavor"
							: "authority_domain.clear.plain"), true);
					return 1;
				}))
				.then(Commands.literal("status").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					ctx.getSource().sendSuccess(
							() -> Component.literal(AuthorityDomain.SNAPSHOTS.status(player)),
							false);
					return 1;
				}))
				.then(Commands.literal("history").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					ctx.getSource().sendSuccess(
							() -> Component.literal(AuthorityDomain.SNAPSHOTS.history(player)),
							false);
					return 1;
				}))
				.then(Commands.literal("diagnose").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					ctx.getSource().sendSuccess(
							() -> Component.literal(AuthorityDomain.SNAPSHOTS.diagnose(player)),
							false);
					return 1;
				}))
				.then(Commands.literal("read").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					ctx.getSource().sendSuccess(
							() -> Component.literal(AuthorityDomain.ENEMY_READ.report(player)),
							false);
					return 1;
				}))
				.then(Commands.literal("show").executes(ctx -> {
					ServerPlayer player = ctx.getSource().getPlayerOrException();
					if (AuthorityDomain.SNAPSHOTS.showBoundary(player)) {
						player.sendSystemMessage(Component.translatable("authority_domain.show"), true);
						return 1;
					}
					player.sendSystemMessage(Component.translatable("authority_domain.no_matrix"), true);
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
											Component.translatable("authority_domain.radius", blocks), true);
									return 1;
								})))
				.then(Commands.literal("preset")
						.then(Commands.argument("name", StringArgumentType.word())
								.executes(ctx -> applyPreset(ctx.getSource(),
										StringArgumentType.getString(ctx, "name")))))
				.then(Commands.literal("config")
						.executes(ctx -> printConfig(ctx.getSource()))
						.then(Commands.argument("key", StringArgumentType.word())
								.then(Commands.argument("value", StringArgumentType.word())
										.executes(ctx -> applyConfig(ctx.getSource(),
												StringArgumentType.getString(ctx, "key"),
												StringArgumentType.getString(ctx, "value")))))));
	}

	/**
	 * Strict boolean parse: accepts the known true/false tokens and otherwise throws (routed to the same
	 * "not a valid value" failure as a bad number), so a typo like {@code ture} or {@code enable} is
	 * rejected instead of silently coercing to {@code false} and reporting success.
	 */
	private static boolean parseBool(String v) {
		if (v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("on") || v.equalsIgnoreCase("yes")) {
			return true;
		}
		if (v.equalsIgnoreCase("false") || v.equals("0") || v.equalsIgnoreCase("off") || v.equalsIgnoreCase("no")) {
			return false;
		}
		throw new NumberFormatException(v); // caught in applyConfig -> config.nan failure
	}

	/**
	 * Parse a finite double or throw. {@code Double.parseDouble} accepts the literals {@code "NaN"} and
	 * {@code "Infinity"} without error; left unchecked these poison burden/read (e.g. NaN slips every
	 * {@code Math.max(0, …)} clamp and the {@code <= 0} decay guard, sticking forever and persisting to
	 * disk). Reject non-finite values up front, routing them to the existing config.nan failure.
	 */
	private static double parseFinite(String v) {
		double d = Double.parseDouble(v);
		if (!Double.isFinite(d)) {
			throw new NumberFormatException(v);
		}
		return d;
	}

	/**
	 * Apply one of the curated difficulty presets. Each communicates an intended experience without the
	 * player having to learn 20-odd keys; every value stays overridable afterwards with /matrix config.
	 */
	private static int applyPreset(CommandSourceStack src, String name) {
		DomainConfig c = DomainConfig.get();
		switch (name.toLowerCase(Locale.ROOT)) {
			case "easy" -> {
				// Sandbox the loop: rewind everything, but no pressure — learn the mechanics in peace.
				c.rewindToll = false;
				c.xpTollLevels = 0;
				c.tollIntensifyEvery = 0;
				c.denserSpawns = false;
				c.strongerMobs = false;
				c.burdenRecoverPerMinute = 0.15;
				// No pressure means no broken resolve — the Aggressor side stays dormant (it needs the toll
				// anyway), so its memory price never comes due either.
				c.aggressorSide = false;
				c.aggressorAmnesia = false;
				// Learning is generous and lingers: knowledge fades slowly so a fight stays "solved" a while.
				c.enemyRead = true;
				c.enemyReadDecayPerMinute = 3.0;
			}
			case "lore" -> {
				// The intended Re:Zero experience: burden accumulates across a world's LIFETIME of returns —
				// disorientation only around 10,000 deaths, dread at 15,000 — and the world bites back. Canon
				// scale: Al endures hundreds of millions of iterations, and the recoil is what accrues over all
				// of them, so the weight forgets in days (0.05/min) rather than minutes.
				c.rewindToll = true;
				c.tollNauseaAfterLoops = 10_000;
				c.tollDarknessAfterLoops = 15_000;
				c.burdenRecoverPerMinute = 0.05;
				c.xpTollLevels = 0;
				c.tollIntensifyEvery = 5_000;
				c.tollMaxAmplifier = 2;
				// At the very top of the burden curve (past dread), resolve breaks and the Domain turns on the foe.
				c.aggressorSide = true;
				c.aggressorBurdenThreshold = 20_000;
				c.aggressorReliefWhileActive = true;
				// …and it pays the canon price: the side holding the initiative keeps no memory of the
				// loops, so while it holds, Enemy Read stops growing.
				c.aggressorAmnesia = true;
				// Canon has Al looping deliberately to REST — an inverted redo actively eases the weight,
				// leaving you teetering on the breaking point rather than pinned far past it.
				c.aggressorBurdenEasePerLoop = 1.0;
				// A practised Aggressor takes several minds at once (late Arc 9).
				c.aggressorGroup = true;
				c.aggressorGroupRadius = 12;
				c.aggressorGroupMax = 4;
				c.denserSpawns = true;
				c.strongerMobs = true;
				c.mobStrength = 1;
				c.boundaryWarnDistance = 8;
				// The Authority learns the foe across loops — the intended "the loop makes me win" arc.
				c.enemyRead = true;
				c.enemyReadDecayPerMinute = 6.0;
			}
			case "hardcore" -> {
				// Every death costs and the toll comes sooner — disorientation by ~5,000 deaths, dread by
				// ~8,000 — the foes you anchor on punish carelessness, and burden barely eases at all.
				c.rewindToll = true;
				c.tollNauseaAfterLoops = 5_000;
				c.tollDarknessAfterLoops = 8_000;
				c.burdenRecoverPerMinute = 0.01;
				c.xpTollLevels = 2;
				c.tollIntensifyEvery = 3_000;
				c.tollMaxAmplifier = 2;
				// Relentless pressure breaks resolve sooner — the Aggressor side flips earlier in a hardcore run.
				c.aggressorSide = true;
				c.aggressorBurdenThreshold = 13_000;
				c.aggressorReliefWhileActive = true;
				c.aggressorAmnesia = true;
				c.aggressorBurdenEasePerLoop = 0.25; // the respite is stingier here
				c.aggressorGroup = true;
				c.aggressorGroupRadius = 12;
				c.aggressorGroupMax = 4;
				c.denserSpawns = true;
				c.strongerMobs = true;
				c.mobStrength = 3;
				c.boundaryWarnDistance = 4;
				// Knowledge is still your lifeline, but it's harder-won and fades faster between fights.
				c.enemyRead = true;
				c.enemyReadDecayPerMinute = 9.0;
			}
			default -> {
				src.sendFailure(Component.translatable("authority_domain.preset.unknown", name));
				return 0;
			}
		}
		AuthorityDomain.SNAPSHOTS.setRadius(c.defaultRadius);
		DomainConfig.save();
		src.sendSuccess(() -> Component.translatable(
				"authority_domain.preset.applied", name.toLowerCase(Locale.ROOT)), false);
		return 1;
	}

	private static int applyConfig(CommandSourceStack src, String key, String value) {
		DomainConfig c = DomainConfig.get();
		try {
			switch (key.toLowerCase(Locale.ROOT)) {
				case "toll" -> c.rewindToll = parseBool(value);
				case "nauseaafter" -> c.tollNauseaAfterLoops = Math.max(0, Math.min(1_000_000, Integer.parseInt(value)));
				case "darknessafter" -> c.tollDarknessAfterLoops = Math.max(0, Math.min(1_000_000, Integer.parseInt(value)));
				case "burdenrecover" -> c.burdenRecoverPerMinute = Math.max(0.0, parseFinite(value));
				case "xptoll" -> c.xpTollLevels = Math.max(0, Math.min(1000, Integer.parseInt(value)));
				case "accessibletoll" -> c.accessibleToll = parseBool(value);
				case "tollintensify" -> c.tollIntensifyEvery = Math.max(0, Integer.parseInt(value));
				case "tollmaxamp" -> c.tollMaxAmplifier = Math.max(0, Math.min(4, Integer.parseInt(value)));
				case "aggressor" -> c.aggressorSide = parseBool(value);
				case "aggressorthreshold" -> c.aggressorBurdenThreshold = Math.max(1, Math.min(1_000_000, Integer.parseInt(value)));
				case "aggressorgain" -> c.aggressorFracturePerLoop = Math.max(0.0, parseFinite(value));
				case "aggressorshatter" -> c.aggressorFractureToShatter = Math.max(0.5, parseFinite(value));
				case "aggressordecay" -> c.aggressorFractureDecayPerMinute = Math.max(0.0, parseFinite(value));
				case "aggressorrelief" -> c.aggressorReliefWhileActive = parseBool(value);
				case "aggressorease" -> c.aggressorBurdenEasePerLoop = Math.max(0.0, parseFinite(value));
				case "aggressoramnesia" -> c.aggressorAmnesia = parseBool(value);
				case "aggressorgroup" -> c.aggressorGroup = parseBool(value);
				case "aggressorgroupradius" -> c.aggressorGroupRadius = Math.max(0, Math.min(128, Integer.parseInt(value)));
				case "aggressorgroupmax" -> c.aggressorGroupMax = Math.max(0, Math.min(64, Integer.parseInt(value)));
				case "aggressorbosses" -> c.aggressorImmuneBosses = parseBool(value);
				case "aggressorcues" -> c.aggressorCues = parseBool(value);
				case "dimtravel" -> c.allowDimensionTravel = parseBool(value);
				case "rewindtime" -> c.rewindTime = parseBool(value);
				case "rewindweather" -> c.rewindWeather = parseBool(value);
				case "rewindentities" -> c.rewindEntities = parseBool(value);
				case "rewindcontainers" -> c.rewindContainers = parseBool(value);
				case "rewindblocks" -> c.rewindBlocks = parseBool(value);
				case "blockjournalcap" -> c.blockJournalCap = Math.max(1_000, Math.min(5_000_000, Integer.parseInt(value)));
				case "collapseonjournalfull" -> c.collapseMatrixOnJournalFull = parseBool(value);
				case "rewindblockticks" -> c.rewindBlockTicks = parseBool(value);
				case "comparatorupdates" -> c.rewindComparatorUpdates = parseBool(value);
				case "boundary" -> c.boundaryParticles = parseBool(value);
				case "warndistance" -> c.boundaryWarnDistance = Math.max(0, Math.min(256, Integer.parseInt(value)));
				case "loopcue" -> c.loopCue = parseBool(value);
				case "loopcueheartbeat" -> c.loopCueHeartbeat = parseBool(value);
				case "loopcuecustom" -> c.loopCueCustom = parseBool(value);
				case "flavortext" -> c.flavorText = parseBool(value);
				case "finalreturn" -> c.finalReturnText = parseBool(value);
				case "flushonloop" -> c.flushOnLoop = parseBool(value);
				case "deathmemory" -> c.rememberDeathCause = parseBool(value);
				case "showloopcount" -> c.showLoopCount = parseBool(value);
				case "rewindadvancements" -> c.rewindAdvancements = parseBool(value);
				case "loophistory" -> c.loopHistory = parseBool(value);
				case "loophistorymax" -> c.loopHistoryMax = Math.max(1, Math.min(200, Integer.parseInt(value)));
				case "reviveplayerkills" -> c.reviveOnlyPlayerKills = parseBool(value);
				case "revivecap" -> c.reviveJournalCap = Math.max(1, Math.min(4096, Integer.parseInt(value)));
				case "entitymargin" -> c.entityMargin = Math.max(0, Math.min(64, Integer.parseInt(value)));
				case "pacifyhunters" -> c.pacifyHuntersOnLoop = parseBool(value);
				case "pacifymargin" -> c.pacifyHuntersMargin = Math.max(0, Math.min(128, Integer.parseInt(value)));
				case "pacifysparesrestored" -> c.pacifySparesRestoredFoes = parseBool(value);
				case "resetcooldowns" -> c.resetItemCooldowns = parseBool(value);
				case "rewindgamemode" -> c.rewindGameMode = parseBool(value);
				case "rewindmount" -> c.rewindMount = parseBool(value);
				case "rewindplayerextras" -> c.rewindPlayerExtras = parseBool(value);
				case "rewindwardenwarning" -> c.rewindWardenWarning = parseBool(value);
				case "rewindenchantseed" -> c.rewindEnchantmentSeed = parseBool(value);
				case "rewindspawnpoint" -> c.rewindSpawnPoint = parseBool(value);
				case "rewindraids" -> c.rewindRaids = parseBool(value);
				case "rewinddragonfight" -> c.rewindDragonFight = parseBool(value);
				case "prunespawned" -> c.pruneSpawnedEntities = parseBool(value);
				case "pruneprotectedspawns" -> c.pruneProtectedSpawns = parseBool(value);
				case "denserspawns" -> c.denserSpawns = parseBool(value);
				case "maxmobs" -> c.denserSpawnsMax = Math.max(0, Math.min(100, Integer.parseInt(value)));
				case "allowcreepers" -> c.denserSpawnsCreepers = parseBool(value);
				case "strongermobs" -> c.strongerMobs = parseBool(value);
				case "mobstrength" -> c.mobStrength = Math.max(0, Math.min(5, Integer.parseInt(value)));
				case "enemyread" -> c.enemyRead = parseBool(value);
				case "readgainhit" -> c.enemyReadGainHit = Math.max(0.0, parseFinite(value));
				case "readgainsurvive" -> c.enemyReadGainSurvive = Math.max(0.0, parseFinite(value));
				case "readgaindeath" -> c.enemyReadGainDeath = Math.max(0.0, parseFinite(value));
				case "readsoftcap" -> c.enemyReadSoftCap = Math.max(0.0, parseFinite(value));
				case "readdecay" -> c.enemyReadDecayPerMinute = Math.max(0.0, parseFinite(value));
				case "readobservedat" -> c.enemyReadObservedAt = Math.max(0.0, parseFinite(value));
				case "readstudiedat" -> c.enemyReadStudiedAt = Math.max(0.0, parseFinite(value));
				case "readmasteredat" -> c.enemyReadMasteredAt = Math.max(0.0, parseFinite(value));
				case "readdamagebonus" -> c.enemyReadDamageBonusMax = Math.max(0.0, parseFinite(value));
				case "readresist" -> c.enemyReadResistMax = Math.max(0.0, Math.min(0.95, parseFinite(value)));
				case "readweakpoint" -> c.enemyReadWeakPointBonus = Math.max(0.0, parseFinite(value));
				case "readinterrupt" -> c.enemyReadInterrupt = parseBool(value);
				case "readtelegraph" -> c.enemyReadTelegraph = parseBool(value);
				case "readthreatglow" -> c.enemyReadThreatGlow = parseBool(value);
				case "readscanrange" -> c.enemyReadScanRange = Math.max(4, Math.min(128, Integer.parseInt(value)));
				case "radius" -> {
					c.defaultRadius = Math.max(8, Math.min(256, Integer.parseInt(value)));
					AuthorityDomain.SNAPSHOTS.setRadius(c.defaultRadius);
				}
				default -> {
					src.sendFailure(Component.translatable("authority_domain.config.unknown", key));
					return 0;
				}
			}
		} catch (NumberFormatException e) {
			src.sendFailure(Component.translatable("authority_domain.config.nan", value, key));
			return 0;
		}
		DomainConfig.save();
		src.sendSuccess(() -> Component.translatable("authority_domain.config.saved", key, value), false);
		return 1;
	}

	private static int printConfig(CommandSourceStack src) {
		DomainConfig c = DomainConfig.get();
		String msg = "§dAuthority: Domain §7— /matrix config <key> <value>  (or /matrix preset <easy|lore|hardcore>):\n"
				+ "§7 toll=§f" + c.rewindToll + " §7nauseaAfter=§f" + c.tollNauseaAfterLoops
				+ " §7darknessAfter=§f" + c.tollDarknessAfterLoops
				+ " §7burdenRecover=§f" + c.burdenRecoverPerMinute + " §7xpToll=§f" + c.xpTollLevels
				+ " §7accessibleToll=§f" + c.accessibleToll
				+ " §7tollIntensify=§f" + c.tollIntensifyEvery + " §7tollMaxAmp=§f" + c.tollMaxAmplifier + "\n"
				+ "§7 aggressor=§f" + c.aggressorSide + " §7aggressorThreshold=§f" + c.aggressorBurdenThreshold
				+ " §7aggressorGain=§f" + c.aggressorFracturePerLoop + " §7aggressorShatter=§f" + c.aggressorFractureToShatter
				+ " §7aggressorDecay=§f" + c.aggressorFractureDecayPerMinute + " §7aggressorRelief=§f" + c.aggressorReliefWhileActive
				+ " §7aggressorEase=§f" + c.aggressorBurdenEasePerLoop
				+ " §7aggressorAmnesia=§f" + c.aggressorAmnesia
				+ " §7aggressorGroup=§f" + c.aggressorGroup
				+ " §7aggressorGroupRadius=§f" + c.aggressorGroupRadius
				+ " §7aggressorGroupMax=§f" + c.aggressorGroupMax
				+ " §7aggressorBosses=§f" + c.aggressorImmuneBosses
				+ " §7aggressorCues=§f" + c.aggressorCues + "\n"
				+ "§7 dimTravel=§f" + c.allowDimensionTravel
				+ " §7rewind:§ftime=" + c.rewindTime + "§7,§fweather=" + c.rewindWeather
				+ "§7,§fentities=" + c.rewindEntities + "§7,§fcontainers=" + c.rewindContainers
				+ "§7,§fblocks=" + c.rewindBlocks + "§7,§fblockTicks=" + c.rewindBlockTicks
				+ "§7,§fcomparators=" + c.rewindComparatorUpdates
				+ " §7blockJournalCap=§f" + c.blockJournalCap
				+ " §7collapseOnJournalFull=§f" + c.collapseMatrixOnJournalFull + "\n"
				+ "§7 boundary=§f" + c.boundaryParticles + " §7warnDistance=§f" + c.boundaryWarnDistance
				+ " §7loopCue=§f" + c.loopCue + " §7loopCueHeartbeat=§f" + c.loopCueHeartbeat
				+ " §7loopCueCustom=§f" + c.loopCueCustom
				+ " §7flavorText=§f" + c.flavorText + " §7deathMemory=§f" + c.rememberDeathCause
				+ " §7finalReturn=§f" + c.finalReturnText + " §7flushOnLoop=§f" + c.flushOnLoop + "\n"
				+ "§7 showLoopCount=§f" + c.showLoopCount + " §7rewindAdvancements=§f" + c.rewindAdvancements
				+ " §7loopHistory=§f" + c.loopHistory + " §7loopHistoryMax=§f" + c.loopHistoryMax
				+ " §7radius=§f" + c.defaultRadius + "\n"
				+ "§7 revivePlayerKills=§f" + c.reviveOnlyPlayerKills + " §7reviveCap=§f" + c.reviveJournalCap
				+ " §7entityMargin=§f" + c.entityMargin
				+ " §7pacifyHunters=§f" + c.pacifyHuntersOnLoop + " §7pacifyMargin=§f" + c.pacifyHuntersMargin
				+ " §7pacifySparesRestored=§f" + c.pacifySparesRestoredFoes + "\n"
				+ "§7 resetCooldowns=§f" + c.resetItemCooldowns + " §7rewindGameMode=§f" + c.rewindGameMode
				+ " §7rewindMount=§f" + c.rewindMount + " §7rewindRaids=§f" + c.rewindRaids
				+ " §7rewindDragonFight=§f" + c.rewindDragonFight
				+ " §7rewindSpawnPoint=§f" + c.rewindSpawnPoint
				+ " §7pruneSpawned=§f" + c.pruneSpawnedEntities
				+ " §7pruneProtectedSpawns=§f" + c.pruneProtectedSpawns
				+ " §7playerExtras=§f" + c.rewindPlayerExtras + " §7wardenWarning=§f" + c.rewindWardenWarning
				+ " §7enchantSeed=§f" + c.rewindEnchantmentSeed + "\n"
				+ "§7 denserSpawns=§f" + c.denserSpawns + " §7maxMobs=§f" + c.denserSpawnsMax
				+ " §7allowCreepers=§f" + c.denserSpawnsCreepers
				+ " §7strongerMobs=§f" + c.strongerMobs + " §7mobStrength=§f" + c.mobStrength + "\n"
				+ "§7 enemyRead=§f" + c.enemyRead
				+ " §7readGain(hit/survive/death)=§f" + c.enemyReadGainHit + "/" + c.enemyReadGainSurvive
				+ "/" + c.enemyReadGainDeath
				+ " §7readSoftCap=§f" + c.enemyReadSoftCap + " §7readDecay=§f" + c.enemyReadDecayPerMinute + "\n"
				+ "§7 readTiers(observed/studied/mastered)=§f" + c.enemyReadObservedAt + "/" + c.enemyReadStudiedAt
				+ "/" + c.enemyReadMasteredAt + "\n"
				+ "§7 readDamageBonus=§f" + c.enemyReadDamageBonusMax + " §7readResist=§f" + c.enemyReadResistMax
				+ " §7readWeakPoint=§f" + c.enemyReadWeakPointBonus + " §7readInterrupt=§f" + c.enemyReadInterrupt
				+ " §7readTelegraph=§f" + c.enemyReadTelegraph + " §7readThreatGlow=§f" + c.enemyReadThreatGlow
				+ " §7readScanRange=§f" + c.enemyReadScanRange;
		src.sendSuccess(() -> Component.literal(msg), false);
		return 1;
	}
}

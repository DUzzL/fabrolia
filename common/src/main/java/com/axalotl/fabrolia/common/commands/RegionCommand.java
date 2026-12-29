package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.config.OptimizationStatuses;
import com.axalotl.fabrolia.common.config.OptimizationStatuses.Feature;
import com.axalotl.fabrolia.common.platform.PlatformPermission;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.CrossDimLinks;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandClock;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandMetrics;
import com.axalotl.fabrolia.common.regions.IslandRegistry.PIsland;
import com.axalotl.fabrolia.common.regions.IslandTickUnit;
import com.axalotl.fabrolia.common.regions.MainClock;
import com.axalotl.fabrolia.common.regions.MainFallbackStats;
import com.axalotl.fabrolia.common.regions.Region;
import com.axalotl.fabrolia.common.regions.RegionGrid;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.TemporalControl;
import com.axalotl.fabrolia.common.regions.TickInspector;
import com.axalotl.fabrolia.common.regions.TpsHud;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.FloatArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.LongArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static com.axalotl.fabrolia.common.commands.FabroliaCommand.prefix;
import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

/** {@code /fabrolia regions} commands for region threading, island inspection, pacing, and diagnostics. */
public final class RegionCommand {

    private RegionCommand() {}

    /** Fault-injection subcommands under {@code regions debug} require {@code -Dfabrolia.debugCommands=true}. */
    private static final boolean DEBUG_COMMANDS = Boolean.getBoolean("fabrolia.debugCommands");

    public static LiteralArgumentBuilder<CommandSourceStack> register(LiteralArgumentBuilder<CommandSourceStack> root) {
        // Keep first-level completion readable: diagnostic commands live under "debug".
        LiteralArgumentBuilder<CommandSourceStack> regionsCmd = literal("regions")
                .requires(PlatformPermission.require("command.regions", 0))
                .executes(ctx -> { summary(ctx.getSource()); return 1; });
        regionsCmd.then(literal("list").executes(ctx -> islandList(ctx.getSource())));
        regionsCmd.then(literal("here").executes(ctx -> islandHere(ctx.getSource(), null)));
        regionsCmd.then(literal("player").requires(PlatformPermission.require("command.regions.player", 2))
                .then(argument("target", EntityArgument.player())
                        .executes(ctx -> islandHere(ctx.getSource(), EntityArgument.getPlayer(ctx, "target")))));
        LiteralArgumentBuilder<CommandSourceStack> topCmd = literal("top")
                .executes(ctx -> islandTop(ctx.getSource(), 10, "mspt", false))
                .then(literal("verbose").requires(PlatformPermission.require("command.regions.toggle", 4))
                        .executes(ctx -> islandTop(ctx.getSource(), 10, "mspt", true))
                        .then(argument("count", IntegerArgument.integer(1, 100))
                                .executes(ctx -> islandTop(ctx.getSource(),
                                        IntegerArgument.getInteger(ctx, "count"), "mspt", true))))
                .then(argument("count", IntegerArgument.integer(1, 100))
                        .executes(ctx -> islandTop(ctx.getSource(),
                                IntegerArgument.getInteger(ctx, "count"), "mspt", false))
                        .then(argument("sort", StringArgument.word())
                                .suggests(SuggestionProviders.serverOnly((_, _, b) -> {
                                    b.suggest("mspt"); b.suggest("maxmspt"); b.suggest("lag"); b.suggest("tps");
                                    return b.buildFuture();
                                }))
                                .executes(ctx -> islandTop(ctx.getSource(),
                                        IntegerArgument.getInteger(ctx, "count"),
                                        StringArgument.getString(ctx, "sort"), false))));
        regionsCmd.then(topCmd);
        regionsCmd.then(literal("ticks").requires(PlatformPermission.require("command.regions.toggle", 4))
                .then(literal("inspect").then(argument("pos", BlockPosArgument.blockPos())
                        .executes(ctx -> {
                            var pos = BlockPosArgument.getLoadedBlockPos(ctx, "pos");
                            send(ctx, "", TickInspector.inspect(ctx.getSource().getLevel(), pos), false);
                            return 1;
                        })))
                .then(literal("status").then(argument("chunkX", IntegerArgument.integer())
                        .then(argument("chunkZ", IntegerArgument.integer())
                        .executes(ctx -> {
                            send(ctx, "", TickInspector.status(ctx.getSource().getLevel(),
                                    IntegerArgument.getInteger(ctx, "chunkX"),
                                    IntegerArgument.getInteger(ctx, "chunkZ")), false);
                            return 1;
                        }))))
                .then(literal("rebuild").then(argument("chunkX", IntegerArgument.integer())
                        .then(argument("chunkZ", IntegerArgument.integer())
                        .executes(ctx -> {
                            send(ctx, "", TickInspector.rebuild(ctx.getSource().getLevel(),
                                    IntegerArgument.getInteger(ctx, "chunkX"),
                                    IntegerArgument.getInteger(ctx, "chunkZ")), false);
                            return 1;
                        }))))
                .then(literal("scan").then(argument("chunkX", IntegerArgument.integer())
                        .then(argument("chunkZ", IntegerArgument.integer())
                        .then(argument("radius", IntegerArgument.integer(1, 16))
                        .executes(ctx -> {
                            send(ctx, "", TickInspector.scan(ctx.getSource().getLevel(),
                                    IntegerArgument.getInteger(ctx, "chunkX"),
                                    IntegerArgument.getInteger(ctx, "chunkZ"),
                                    IntegerArgument.getInteger(ctx, "radius")), false);
                            return 1;
                        })))))
                .then(literal("clear-stale")
                        // Bare forms are dry runs; only an explicit trailing 'confirm' removes entries.
                        .then(literal("chunkhere")
                                .executes(ctx -> clearStaleChunkHere(ctx, false, true))
                                .then(literal("confirm").executes(ctx -> clearStaleChunkHere(ctx, false, false)))
                                .then(literal("fire")
                                        .executes(ctx -> clearStaleChunkHere(ctx, true, true))
                                        .then(literal("confirm").executes(ctx -> clearStaleChunkHere(ctx, true, false))))
                                .then(literal("dry").executes(ctx -> clearStaleChunkHere(ctx, false, true))))
                        .then(argument("pos", BlockPosArgument.blockPos())
                        .executes(ctx -> {
                            var pos = BlockPosArgument.getLoadedBlockPos(ctx, "pos");
                            send(ctx, "", TickInspector.clearStale(ctx.getSource().getLevel(), pos, false), false);
                            return 1;
                        })
                        .then(literal("confirm").executes(ctx -> {
                            var pos = BlockPosArgument.getLoadedBlockPos(ctx, "pos");
                            send(ctx, "", TickInspector.clearStale(ctx.getSource().getLevel(), pos, true), false);
                            return 1;
                        }))))
                .then(literal("reschedule").then(argument("pos", BlockPosArgument.blockPos())
                        .executes(ctx -> {
                            var pos = BlockPosArgument.getLoadedBlockPos(ctx, "pos");
                            send(ctx, "", TickInspector.reschedule(ctx.getSource().getLevel(), pos, 1), false);
                            return 1;
                        })
                        .then(argument("delay", IntegerArgument.integer(1, 72000))
                        .executes(ctx -> {
                            var pos = BlockPosArgument.getLoadedBlockPos(ctx, "pos");
                            send(ctx, "", TickInspector.reschedule(ctx.getSource().getLevel(), pos,
                                    IntegerArgument.getInteger(ctx, "delay")), false);
                            return 1;
                        })))));

        regionsCmd.then(literal("crossdim").requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> {
                    send(ctx, "", CrossDimLinks.status(), false);
                    return 1;
                })
                .then(literal("on").executes(ctx -> {
                    if (!FabroliaConfig.fabroliaCrossDimCoupling) {
                        FabroliaConfig.fabroliaCrossDimCoupling = true;
                        FabroliaCommand.saveConfig(ctx.getSource());
                        OptimizationStatuses.changedBy(Feature.CROSS_DIMENSION, true, ctx.getSource().getTextName());
                    }
                    send(ctx, "crossdim coupling: ",
                            "ON — linked Overworld↔Nether islands share one deadline anchor + rate "
                            + "(links form at the next rebuild pass)", false);
                    return 1;
                }))
                .then(literal("off").executes(ctx -> {
                    if (FabroliaConfig.fabroliaCrossDimCoupling) {
                        FabroliaConfig.fabroliaCrossDimCoupling = false;
                        FabroliaCommand.saveConfig(ctx.getSource());
                        OptimizationStatuses.changedBy(Feature.CROSS_DIMENSION, false, ctx.getSource().getTextName());
                    }
                    send(ctx, "crossdim coupling: ",
                            "off — islands pace independently; existing links drop at the next tick", false);
                    return 1;
                })));

        // Each island reads this setting once before draining its region queues.
        regionsCmd.then(literal("islandentities").requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> {
                    send(ctx, "", "See /fabrolia status for island entity calculations.", false);
                    return 1;
                })
                .then(literal("vanilla").executes(ctx -> {
                    if (FabroliaConfig.islandEntityParallel) {
                        FabroliaConfig.islandEntityParallel = false;
                        FabroliaCommand.saveConfig(ctx.getSource());
                        OptimizationStatuses.changedBy(Feature.ENTITY_CALCULATIONS, false, ctx.getSource().getTextName());
                    }
                    send(ctx, "island entity phase: ",
                            "vanilla — each island ticks its entities in one serial pass "
                            + "in insertion order (from its next unit)", true);
                    return 1;
                }))
                .then(literal("parallel").executes(ctx -> {
                    if (!FabroliaConfig.islandEntityParallel) {
                        FabroliaConfig.islandEntityParallel = true;
                        FabroliaCommand.saveConfig(ctx.getSource());
                        OptimizationStatuses.changedBy(Feature.ENTITY_CALCULATIONS, true, ctx.getSource().getTextName());
                    }
                    send(ctx, "island entity phase: ",
                            "parallel — split dense calculations, keep vanilla tick order "
                            + "(from the next unit)", true);
                    return 1;
                })));

        regionsCmd.then(literal("islandcrowd").requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> {
                    send(ctx, "Mob turn details: ", MobTurn.statistics().stripLeading(), false);
                    return 1;
                })
                .then(literal("on").executes(ctx -> {
                    if (!FabroliaConfig.islandCrowdParallel) {
                        FabroliaConfig.islandCrowdParallel = true;
                        FabroliaCommand.saveConfig(ctx.getSource());
                        OptimizationStatuses.changedBy(Feature.PARALLEL_MOBS, true, ctx.getSource().getTextName());
                    }
                    send(ctx, "island crowd: ", "on after restart", true);
                    return 1;
                }))
                .then(literal("off").executes(ctx -> {
                    if (FabroliaConfig.islandCrowdParallel) {
                        FabroliaConfig.islandCrowdParallel = false;
                        FabroliaCommand.saveConfig(ctx.getSource());
                        OptimizationStatuses.changedBy(Feature.PARALLEL_MOBS, false, ctx.getSource().getTextName());
                    }
                    send(ctx, "island crowd: ", "off after restart", true);
                    return 1;
                })));

        regionsCmd.then(literal("playerticks")
                .requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> {
                    send(ctx, "regional player entity ticks v2: ",
                            RegionalPlayerEntityTicksV2.status(ctx.getSource().getServer()), false);
                    return 1;
                })
                .then(literal("on").executes(ctx -> setPlayerEntityTicks(ctx, true)))
                .then(literal("off").executes(ctx -> setPlayerEntityTicks(ctx, false))));
        LiteralArgumentBuilder<CommandSourceStack> coherenceCmd = literal("coherence")
                .requires(PlatformPermission.require("command.regions.toggle", 4))
                .then(literal("add").executes(ctx -> {
                    var src = ctx.getSource();
                    var rs = RegionScheduler.forLevel(src.getLevel());
                    if (rs == null || !rs.asyncActive) {
                        src.sendFailure(Component.literal("async islands not active here"));
                        return 0;
                    }
                    long ck = ChunkPos.pack(((int) src.getPosition().x) >> 4, ((int) src.getPosition().z) >> 4);
                    var island = rs.islandOwnerOfChunk(ck);
                    if (island == null) {
                        src.sendFailure(Component.literal("no island owns this position"));
                        return 0;
                    }
                    if (TemporalControl.isCoherent(rs, island)) {
                        src.sendFailure(Component.literal("island#" + island.id + " already coherence-pinned"));
                        return 0;
                    }
                    TemporalControl.addCoherentSession(rs, island,
                            "coherence@" + ((int) src.getPosition().x) + "," + ((int) src.getPosition().z));
                    src.sendSuccess(() -> Component.literal(
                            "island#" + island.id + " pinned to the global tick phase (rate/sprint inert here)"), true);
                    return 1;
                }))
                .then(literal("remove").executes(ctx -> {
                    var src = ctx.getSource();
                    var rs = RegionScheduler.forLevel(src.getLevel());
                    if (rs == null) {
                        src.sendFailure(Component.literal("async islands not active here"));
                        return 0;
                    }
                    long ck = ChunkPos.pack(((int) src.getPosition().x) >> 4, ((int) src.getPosition().z) >> 4);
                    var island = rs.islandOwnerOfChunk(ck);
                    if (island == null) {
                        src.sendFailure(Component.literal("no island owns this position"));
                        return 0;
                    }
                    boolean removed = rs.temporalSessions.removeIf(sn -> sn.coherent
                            && TemporalControl.intersects(sn.cells, island.cells));
                    boolean r0 = removed;
                    src.sendSuccess(() -> Component.literal(
                            r0 ? "coherence pin removed for island#" + island.id : "no pin here"), true);
                    return removed ? 1 : 0;
                }))
                .then(literal("list").executes(ctx -> {
                    var src = ctx.getSource();
                    var rs = RegionScheduler.forLevel(src.getLevel());
                    if (rs == null) {
                        src.sendFailure(Component.literal("async islands not active here"));
                        return 0;
                    }
                    StringBuilder sb = new StringBuilder("coherence pins:");
                    int n = 0;
                    for (var sn : rs.temporalSessions) {
                        if (!sn.coherent) continue;
                        n++;
                        sb.append("\n  session#").append(sn.id).append(' ').append(sn.label);
                        for (var isl : rs.islandRegistry.islands()) {
                            if (TemporalControl.intersects(sn.cells, isl.cells)) {
                                long drift = IslandClock.wallTime(src.getLevel()) - isl.logicalTick;
                                sb.append(" -> island#").append(isl.id).append(" drift=").append(drift);
                            }
                        }
                    }
                    if (n == 0) sb.append(" none");
                    String out = sb.toString();
                    src.sendSuccess(() -> Component.literal(out), false);
                    return n;
                }));
        regionsCmd.then(coherenceCmd);

        regionsCmd.then(literal("rate").requires(PlatformPermission.require("command.regions.toggle", 4))
                .then(literal("here").then(argument("tps", FloatArgument.floatArg(0.1f, 10000f))
                        .executes(ctx -> islandRateHere(ctx.getSource(), FloatArgument.getFloat(ctx, "tps")))))
                .then(literal("player").then(argument("name", StringArgument.word())
                        .then(argument("tps", FloatArgument.floatArg(0.1f, 10000f))
                        .executes(ctx -> applyRate(ctx.getSource(),
                                islandByPlayer(ctx.getSource(), StringArgument.getString(ctx, "name")),
                                FloatArgument.getFloat(ctx, "tps"))))))
                .then(literal("handle").then(argument("handle", StringArgument.word())
                        .then(argument("tps", FloatArgument.floatArg(0.1f, 10000f))
                        .executes(ctx -> applyRate(ctx.getSource(),
                                IslandMetrics.byHandle(StringArgument.getString(ctx, "handle")),
                                FloatArgument.getFloat(ctx, "tps"))))))
                .then(literal("id").then(argument("dim", StringArgument.word())
                        .then(argument("id", LongArgument.longArg(0))
                        .then(argument("gen", LongArgument.longArg(0))
                        .then(argument("tps", FloatArgument.floatArg(0.1f, 10000f))
                        .executes(ctx -> applyRate(ctx.getSource(), islandById(ctx.getSource(),
                                StringArgument.getString(ctx, "dim"),
                                LongArgument.getLong(ctx, "id"),
                                LongArgument.getLong(ctx, "gen")),
                                FloatArgument.getFloat(ctx, "tps")))))))));
        regionsCmd.then(literal("sprint").requires(PlatformPermission.require("command.regions.toggle", 4))
                .then(literal("here").then(argument("ticks", LongArgument.longArg(1, 1000000))
                        .executes(ctx -> islandSprintHere(ctx.getSource(), LongArgument.getLong(ctx, "ticks")))))
                .then(literal("player").then(argument("name", StringArgument.word())
                        .then(argument("ticks", LongArgument.longArg(1, 1000000))
                        .executes(ctx -> applySprint(ctx.getSource(),
                                islandByPlayer(ctx.getSource(), StringArgument.getString(ctx, "name")),
                                LongArgument.getLong(ctx, "ticks"))))))
                .then(literal("handle").then(argument("handle", StringArgument.word())
                        .then(argument("ticks", LongArgument.longArg(1, 1000000))
                        .executes(ctx -> applySprint(ctx.getSource(),
                                IslandMetrics.byHandle(StringArgument.getString(ctx, "handle")),
                                LongArgument.getLong(ctx, "ticks"))))))
                .then(literal("id").then(argument("dim", StringArgument.word())
                        .then(argument("id", LongArgument.longArg(0))
                        .then(argument("gen", LongArgument.longArg(0))
                        .then(argument("ticks", LongArgument.longArg(1, 1000000))
                        .executes(ctx -> applySprint(ctx.getSource(), islandById(ctx.getSource(),
                                StringArgument.getString(ctx, "dim"),
                                LongArgument.getLong(ctx, "id"),
                                LongArgument.getLong(ctx, "gen")),
                                LongArgument.getLong(ctx, "ticks")))))))));
        regionsCmd.then(literal("name").requires(PlatformPermission.require("command.regions.toggle", 4))
                .then(literal("here").then(argument("alias", StringArgument.word())
                        .executes(ctx -> {
                            final ServerPlayer pl;
                            try {
                                pl = ctx.getSource().getPlayerOrException();
                            } catch (CommandSyntaxException e) {
                                send(ctx, "name: ", "player required", false);
                                return 0;
                            }
                            var rsN = RegionScheduler.forLevel(pl.level());
                            var islN = rsN == null ? null : rsN.islandOwnerOfChunk(pl.chunkPosition().pack());
                            if (islN == null) { send(ctx, "name: ", "no island here", false); return 0; }
                            islN.alias = StringArgument.getString(ctx, "alias");
                            islN.labelCache = null;
                            send(ctx, "name: ", islN.alias + " [" + IslandMetrics.handle(rsN, islN) + "]", false);
                            return 1;
                        })))
                .then(literal("clear").then(literal("here").executes(ctx -> {
                    final ServerPlayer pl;
                    try {
                        pl = ctx.getSource().getPlayerOrException();
                    } catch (CommandSyntaxException e) {
                        send(ctx, "name: ", "player required", false);
                        return 0;
                    }
                    var rsN = RegionScheduler.forLevel(pl.level());
                    var islN = rsN == null ? null : rsN.islandOwnerOfChunk(pl.chunkPosition().pack());
                    if (islN != null) { islN.alias = null; islN.labelCache = null; }
                    send(ctx, "name: ", "cleared", false);
                    return 1;
                }))));
        // Atomically reserves per-player pack slots on chunk-pass approval so parallel passes
        // keep overshoot to ~1 pack without rejecting individual candidates inside a pack.
        regionsCmd.then(literal("localcapreserve")
                .requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> { localCapReserveReport(ctx); return 1; })
                .then(literal("on").executes(ctx -> {
                    FabroliaConfig.fabroliaSpawnLocalCapReservation = true;
                    FabroliaCommand.saveConfig(ctx.getSource());
                    localCapReserveReport(ctx);
                    return 1;
                }))
                .then(literal("off").executes(ctx -> {
                    FabroliaConfig.fabroliaSpawnLocalCapReservation = false;
                    FabroliaCommand.saveConfig(ctx.getSource());
                    localCapReserveReport(ctx);
                    return 1;
                })));
        regionsCmd.then(literal("tps").executes(ctx -> {
            final ServerPlayer player;
            try {
                player = ctx.getSource().getPlayerOrException();
            } catch (CommandSyntaxException e) {
                send(ctx, "tps hud: ", "player required", false);
                return 0;
            }
            boolean on = TpsHud.toggle(player);
            send(ctx, "TPS display: ",
                    on ? "on: Main and island TPS now show above your hotbar (run again to hide)"
                       : "off", false);
            return 1;
        }));
        regionsCmd.then(literal("on").requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> { setEnabled(ctx.getSource(), () -> true); return 1; }));
        regionsCmd.then(literal("off").requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> { setEnabled(ctx.getSource(), () -> false); return 1; }));
        regionsCmd.then(literal("toggle").requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> {
                    setEnabled(ctx.getSource(), () -> !FabroliaConfig.enableRegionThreading);
                    return 1;
                }));
        LiteralArgumentBuilder<CommandSourceStack> dbg = literal("debug")
                .requires(PlatformPermission.require("command.regions.toggle", 4));
        dbg.then(literal("islandsummary").executes(ctx -> { islands(ctx.getSource()); return 1; }));
        dbg.then(literal("islandsraw").requires(PlatformPermission.require("command.regions", 0))
                .executes(ctx -> {
                    var server = ctx.getSource().getServer();
                    StringBuilder sb = new StringBuilder();
                    for (ServerLevel lvl : server.getAllLevels()) {
                        var rs = RegionScheduler.forLevel(lvl);
                        if (rs == null) continue;
                        long gt = lvl.getGameTime();
                        var list = new ArrayList<>(rs.islandRegistry.islands());
                        IdentityHashMap<Object, Long> costK = new IdentityHashMap<>();
                        for (var p2 : list) costK.put(p2, p2.costNanos);
                        list.sort((a, b) -> Long.compare(costK.get(b), costK.get(a)));
                        for (var p2 : list) {
                            long ents = 0;
                            var itc = p2.cells.iterator();
                            while (itc.hasNext()) {
                                var r = rs.regionizer().peekByGridKey(itc.nextLong());
                                if (r != null) ents += r.entityCount.get();
                            }
                            sb.append(String.format(
                                    "%s island#%d cells=%d ent=%d cost=%.2fms %sTPS=%.1f logical=%d offset=%d lag=%.1fms miss=%d age=%d%n",
                                    lvl.dimension().identifier(), p2.id, p2.cells.size(), ents,
                                    p2.costNanos / 1e6, rs.asyncActive ? "" : "shadow", p2.shadowTps(), p2.logicalTick,
                                    gt - p2.logicalTick, p2.lagNanos / 1e6, p2.missedDeadlines, gt - p2.bornGameTime));
                        }
                        for (var ev : rs.islandRegistry.recentEvents()) {
                            sb.append(String.format("  [t=%d] %s #%d %s cells=%d (%s)%n",
                                    ev.gameTime(), ev.type(), ev.survivorId(),
                                    Arrays.toString(ev.otherIds()), ev.cells(), ev.reason()));
                        }
                    }
                    String out = sb.length() == 0 ? "islands: region scheduler inactive" : sb.toString();
                    send(ctx, "", out, false);
                    LoggerFactory.getLogger("fabrolia").info("ISLANDS\n" + out);
                    return 1;
                }));
        if (DEBUG_COMMANDS) dbg.then(literal("wedgemain").requires(PlatformPermission.require("command.regions", 2))
                .then(argument("ms", IntegerArgument.integer(1, 120000))
                        .executes(ctx -> {
                            int ms = IntegerArgument.getInteger(ctx, "ms");
                            // Schedule behind the command so the park runs after CommandsMixin releases the fence.
                            MinecraftServer server = ctx.getSource().getServer();
                            RegionScheduler.runSuccessBodyIfHealthy(() ->
                                    server.schedule(new TickTask(
                                            server.getTickCount(),
                                            () -> fabrolia$runWedgeMainTask(ms))));
                            return 1;
                        })));
        if (DEBUG_COMMANDS) dbg.then(literal("softcutlate").requires(PlatformPermission.require("command.regions", 2))
                .then(Commands.argument("target", EntityArgument.player())
                        // Arms a lifecycle mutation between a player's early and late halves
                        // (AsyncIslandPlayerTicks.runLate).
                        .executes(ctx -> armSoftCutLate(ctx, "worker"))
                        .then(Commands.argument("mode", StringArgument.word())
                                .executes(ctx -> armSoftCutLate(ctx, StringArgument.getString(ctx, "mode"))))));
        dbg.then(literal("fallbacks").requires(PlatformPermission.require("command.regions.toggle", 4))
                .executes(ctx -> {
                    ctx.getSource().sendSystemMessage(fallbackReport());
                    return 1;
                })
                .then(literal("reset").executes(ctx -> {
                    MainFallbackStats.resetAll();
                    send(ctx, "main fallback counters: ", "reset", false);
                    return 1;
                })));
        dbg.then(literal("cmdstats").requires(PlatformPermission.require("command.regions", 0))
                .executes(ctx -> {
                    String out = IslandCommands.stats();
                    send(ctx, "", out, false);
                    LoggerFactory.getLogger("fabrolia").info("CMDSTATS " + out);
                    return 1;
                }));
        regionsCmd.then(OrderIdCommands.register(dbg, DEBUG_COMMANDS));
        return root.then(regionsCmd);
    }

    private static int clearStaleChunkHere(CommandContext<CommandSourceStack> ctx, boolean fire, boolean dry) {
        var src = ctx.getSource();
        int cx = (int) Math.floor(src.getPosition().x) >> 4;
        int cz = (int) Math.floor(src.getPosition().z) >> 4;
        send(ctx, "", TickInspector.clearStaleChunk(src.getLevel(), cx, cz, fire, dry), false);
        return 1;
    }

    /** Reports local-cap reservation state and each level's spawnable-chunk count. */
    private static void localCapReserveReport(CommandContext<CommandSourceStack> ctx) {
        send(ctx, "local mob-cap pack reservation: ",
                FabroliaConfig.fabroliaSpawnLocalCapReservation
                        ? "ON — chunk-pass approval atomically reserves the pack's slots; packs "
                          + "complete like vanilla, parallel overshoot ≈ cap + one pack"
                        : "off (vanilla plain approval) — packs complete, but parallel chunk "
                          + "passes can overshoot the local cap again (task #32 cod runaway)",
                false);
        StringBuilder sb = new StringBuilder(120);
        var server = ctx.getSource().getServer();
        for (ServerLevel sl : server.getAllLevels()) {
            int spawnable;
            try {
                spawnable = sl.getChunkSource().chunkMap.getDistanceManager().getNaturalSpawnChunkCount();
            } catch (Throwable t) {
                spawnable = -1;
            }
            sb.append(sb.isEmpty() ? "" : "\n").append("  ").append(sl.dimension().identifier())
              .append(": spawnableChunks=").append(spawnable);
            if (spawnable >= 0) {
                // Vanilla scales every category cap by chunks/289.
                sb.append(" (cap scale x").append(String.format(Locale.ROOT, "%.2f",
                        spawnable / 289.0)).append(')');
            }
        }
        send(ctx, "spawnable chunks: ", sb.toString(), false);
    }

    private static int armSoftCutLate(CommandContext<CommandSourceStack> ctx, String mode)
            throws CommandSyntaxException {
        ServerPlayer target = EntityArgument.getPlayer(ctx, "target");
        AsyncIslandPlayerTicks.armDebugSoftCutBeforeLate(target, mode);
        send(ctx, "", "softcutlate " + mode + " armed for " + target.getScoreboardName(), false);
        LoggerFactory.getLogger("fabrolia").warn(
                "[softcutlate] {} armed for {} (debug injector)", mode, target.getScoreboardName());
        return 1;
    }

    private static void send(CommandContext<CommandSourceStack> ctx, String head, String highlight, boolean broadcast) {
        MutableComponent message = prefix.copy()
                .append(Component.literal(head).withStyle(ChatFormatting.WHITE))
                .append(Component.literal(highlight).withStyle(ChatFormatting.GREEN));
        if (broadcast) {
            ctx.getSource().sendSuccess(() -> message, true);
        } else {
            // sendSuccess is dropped for players while sendCommandFeedback is false.
            ctx.getSource().sendSystemMessage(message);
        }
    }

    /** Per-dimension island counts and largest islands. */
    private static void islands(CommandSourceStack src) {
        if (!RegionScheduler.isActive()) {
            src.sendSuccess(() -> prefix.copy()
                    .append(Component.literal("Region scheduler dormant").withStyle(ChatFormatting.GRAY)), false);
            return;
        }
        MinecraftServer server = src.getServer();
        MutableComponent msg = prefix.copy().append(Component.literal("Islands:").withStyle(ChatFormatting.WHITE));
        for (ServerLevel lvl : server.getAllLevels()) {
            RegionizedServer rs = RegionScheduler.forLevel(lvl);
            if (rs == null) continue;
            List<RegionizedServer.Island> islands = rs.islands();
            if (islands.isEmpty()) continue;
            long singletons = islands.stream().filter(i -> i.members().size() == 1).count();
            msg.append(Component.literal("\n " + lvl.dimension().identifier() + ": ")
                            .withStyle(ChatFormatting.AQUA))
               .append(Component.literal(islands.size() + " islands (" + singletons + " singleton)")
                            .withStyle(ChatFormatting.WHITE));
            final int CHUNKS_PER_REGION_MAX = 1 << (2 * RegionGrid.DEFAULT_SHIFT);
            islands.stream()
                    .sorted(Comparator.comparingLong(RegionizedServer.Island::entityLoad).reversed())
                    .limit(5)
                    .forEach(i -> {
                        // Display-only cap: fullChunkCount can drift upward across region recreates.
                        int chunks = 0;
                        for (Region r : i.members()) {
                            chunks += Math.min(CHUNKS_PER_REGION_MAX, Math.max(0, r.fullChunkCount.get()));
                        }
                        final int fc = chunks;
                        msg.append(Component.literal(
                                "\n  #" + i.id() + ": " + i.members().size() + " regions, "
                                        + fc + " chunks, " + i.entityLoad() + " entities")
                                .withStyle(ChatFormatting.GRAY));
                    });
        }
        msg.append(Component.literal("\n separation: Chebyshev>=3 regions (>=16-chunk void)")
                .withStyle(ChatFormatting.DARK_GRAY));
        src.sendSuccess(() -> msg, false);
    }

    private static final int FALLBACK_TOP = 10;

    /** {@code regions debug fallbacks}: Main handoffs, fallbacks, fences and waits by cause. */
    private static MutableComponent fallbackReport() {
        InfoText out = InfoText.titled("Main fallbacks by cause");
        fallbackSection(out, "Island-to-Main handoffs", MainFallbackStats.HANDOFFS);
        fallbackSection(out, "Main entity-tick fallbacks", MainFallbackStats.FALLBACKS);
        fallbackSection(out, "All-island fences", MainFallbackStats.FENCES);
        waitSection(out, "Main wait: all-island fences (quiesceAllExcept)",
                MainFallbackStats.FENCE_WAITS, true);
        waitSection(out, "Main wait: contended island claims (mainClaim)",
                MainFallbackStats.CLAIM_WAITS, false);
        waitSection(out, "Main wait: blocking island-bucket drains (waitForRemaining)",
                MainFallbackStats.BUCKET_WAITS, false);
        waitSection(out, "Island stops: standing Main service requests (request until served)",
                MainFallbackStats.SERVICE_STOPS, false);
        List<String> mods = ForeignMainWork.known();
        out.section("Code of other mods that changes the world on Main (" + mods.size() + ")");
        if (mods.isEmpty()) out.note("none");
        for (String mod : mods) out.line(InfoText.text(mod, ChatFormatting.GRAY));
        out.note("Wait = time Main spent blocked in the call, including the services it ran"
                + " while spinning; a fence's hold = time it kept every island stopped."
                + " An island stop is time an island stayed stopped at a unit boundary for Main."
                + " Sections can nest: do not add them up.");
        out.note("Not covered: pool pause (pauseExactTurnAndAwait), per-level quiesceAllIslands,"
                + " domain-rebase and sprint claim waits.");
        out.note("Counted over the last " + String.format(Locale.ROOT, "%.0f",
                MainFallbackStats.windowNanos() / 1e9) + " s (since start or the last reset);"
                + " top " + FALLBACK_TOP + " per section.");
        out.more("/fabrolia regions debug fallbacks reset");
        return out.build();
    }

    private static void waitSection(InfoText out, String name, MainFallbackStats.WaitLedger ledger,
                                    boolean hold) {
        String totals = InfoText.count(ledger.events()) + ", wait " + ms(ledger.waitNanos())
                + (hold ? ", hold " + ms(ledger.holdNanos()) : "");
        out.section(name + " (" + totals + ")");
        List<MainFallbackStats.WaitEntry> top = ledger.top(FALLBACK_TOP);
        if (top.isEmpty()) {
            out.note("none");
            return;
        }
        for (MainFallbackStats.WaitEntry e : top) {
            out.line(InfoText.text(e.caller(), ChatFormatting.GRAY));
            out.detail(InfoText.text(InfoText.count(e.events()) + "x, wait " + ms(e.waitNanos())
                    + " (avg " + ms(e.waitNanos() / e.events()) + ", max " + ms(e.maxWaitNanos()) + ")"
                    + (hold ? ", hold " + ms(e.holdNanos()) : ""), ChatFormatting.WHITE));
        }
    }

    private static String ms(long nanos) {
        return String.format(Locale.ROOT, "%.1f ms", nanos / 1e6);
    }

    private static void fallbackSection(InfoText out, String name,
                                        MainFallbackStats.CauseCounter counter) {
        out.section(name + " (" + InfoText.count(counter.total()) + ")");
        List<MainFallbackStats.Entry> top = counter.top(FALLBACK_TOP, MainFallbackStats::describe);
        if (top.isEmpty()) {
            out.note("none");
            return;
        }
        for (MainFallbackStats.Entry e : top) {
            out.line(e.cause(), InfoText.text(InfoText.count(e.count()), ChatFormatting.WHITE));
        }
    }

    private static void summary(CommandSourceStack src) {
        MinecraftServer server = src.getServer();
        boolean active = RegionScheduler.isActive();
        InfoText out = InfoText.titled("Fabrolia region details");
        out.line("Main thread", mainTick(server));
        if (!active) {
            out.note("No regional scheduler details to show.");
            out.more("/fabrolia status", "/fabrolia regions on");
            src.sendSystemMessage(out.build());
            return;
        }
        out.line("Scheduler", InfoText.text(RegionScheduler.workerActivity(), ChatFormatting.WHITE));

        int islands = 0, lagging = 0, stalled = 0;
        RegionizedServer slowestLevel = null;
        PIsland slowest = null;
        long slowestNanos = -1;
        long totalRegions = 0, totalEntities = 0;
        out.section("Dimensions");
        for (ServerLevel lvl : server.getAllLevels()) {
            RegionizedServer rs = RegionScheduler.forLevel(lvl);
            if (rs == null) continue;
            List<Region> regions = rs.snapshot();
            long entities = 0;
            for (Region r : regions) entities += r.entityCount.get();
            int levelIslands = 0;
            if (rs.asyncActive) {
                for (var p : rs.islandRegistry.islands()) {
                    levelIslands++;
                    switch (IslandMetrics.state(rs, p)) {
                        case LAGGING -> lagging++;
                        case STALLED -> stalled++;
                        default -> { }
                    }
                    long ema = p.emaUnitNanos;
                    if (ema > slowestNanos) {
                        slowestNanos = ema;
                        slowest = p;
                        slowestLevel = rs;
                    }
                }
            }
            islands += levelIslands;
            totalRegions += regions.size();
            totalEntities += entities;
            out.line(InfoText.join(
                    InfoText.text(InfoText.dimension(lvl.dimension()), InfoText.dimensionColor(lvl.dimension())),
                    InfoText.text(InfoText.plural(levelIslands, "island", "islands"), ChatFormatting.WHITE),
                    InfoText.text(InfoText.plural(regions.size(), "region", "regions"), ChatFormatting.WHITE),
                    InfoText.text(InfoText.plural(entities, "entity", "entities"), ChatFormatting.WHITE)));
        }
        out.line("Total", InfoText.join(
                InfoText.text(InfoText.plural(totalRegions, "region", "regions"), ChatFormatting.WHITE),
                InfoText.text(InfoText.plural(totalEntities, "entity", "entities"), ChatFormatting.WHITE)));

        if (RegionScheduler.anyAsyncActive()) {
            out.section("Islands");
            out.line("Count", InfoText.join(
                    InfoText.text(InfoText.count(islands), ChatFormatting.WHITE),
                    InfoText.text(lagging + " lagging", lagging > 0 ? ChatFormatting.YELLOW : ChatFormatting.GREEN),
                    InfoText.text(stalled + " stalled", stalled > 0 ? ChatFormatting.RED : ChatFormatting.GREEN)));
            if (slowest != null) {
                out.line("Slowest", islandName(IslandNames.forSender(src), slowestLevel, slowest));
                out.detail(islandFigures(slowestLevel, slowest));
            }
        }
        out.more("/fabrolia regions top", "/fabrolia regions list", "/fabrolia stats entity");
        src.sendSystemMessage(out.build());
    }

    private static MutableComponent mainTick(MinecraftServer server) {
        var rate = server.tickRateManager();
        return InfoText.join(
                InfoText.tps(TpsHud.mainTpsValue(), rate.tickrate()),
                InfoText.mspt(server.getAverageTickTimeNanos() / 1_000_000.0,
                        rate.millisecondsPerTick(), ""));
    }

    private static MutableComponent islandName(IslandNames names, RegionizedServer rs, PIsland p) {
        MutableComponent name = InfoText.hover(
                InfoText.text(names.label(rs, p), ChatFormatting.WHITE),
                "handle " + IslandMetrics.handle(rs, p) + " · island #" + p.id + " gen " + p.gen
                        + clockNote(rs, p));
        return name.append(InfoText.text(" (" + InfoText.dimension(rs.level.dimension()) + ")",
                InfoText.dimensionColor(rs.level.dimension())));
    }

    private static String clockNote(RegionizedServer rs, PIsland p) {
        long behind = IslandMetrics.ticksBehind(rs, p);
        return behind > 0
                ? "\nIsland clock: " + InfoText.plural(behind, "tick", "ticks") + " behind the world clock"
                  + "\n(ticks lost to past slow moments; not current lag)"
                : "";
    }

    private static MutableComponent islandTps(RegionizedServer rs, PIsland p) {
        return IslandMetrics.state(rs, p) == IslandMetrics.State.PAUSED
                ? InfoText.text("paused", ChatFormatting.GRAY)
                : InfoText.tps(IslandMetrics.actualTps(p), IslandMetrics.targetTps(rs, p));
    }

    private static int islandHere(CommandSourceStack src, ServerPlayer target) {
        ServerPlayer pl = target;
        if (pl == null) {
            try {
                pl = src.getPlayerOrException();
            } catch (CommandSyntaxException e) {
                src.sendFailure(prefix.copy().append(Component.literal(
                        "Run this as a player, or use /fabrolia regions player <name>")
                        .withStyle(ChatFormatting.RED)));
                return 0;
            }
        }
        MinecraftServer server = src.getServer();
        ServerLevel lvl = pl.level();
        InfoText out = InfoText.titled(target == null ? "TPS where you are"
                : "TPS where " + pl.getName().getString() + " is");
        RegionizedServer rs = RegionScheduler.forLevel(lvl);
        boolean async = rs != null && rs.asyncActive;
        var isl = async ? rs.islandOwnerOfChunk(pl.chunkPosition().pack()) : null;
        if (isl == null) {
            out.line("Ticked by", InfoText.join(
                    InfoText.text("main thread", ChatFormatting.WHITE),
                    InfoText.text(InfoText.dimension(lvl.dimension()), InfoText.dimensionColor(lvl.dimension()))));
            out.line("TPS here", mainTick(server));
            out.note(async
                    ? "No island owns this spot, so the main thread ticks it at Main TPS."
                    : "Async islands are off: the whole dimension ticks at Main TPS.");
        } else {
            IslandNames names = IslandNames.forSender(src);
            out.line("Island", islandName(names, rs, isl));
            out.line("TPS here", islandFigures(rs, isl));
            List<ServerPlayer> players = names.players(rs, isl);
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < players.size() && i < 8; i++) {
                if (i > 0) list.append(", ");
                list.append(players.get(i).getName().getString());
            }
            if (players.size() > 8) list.append(" +").append(players.size() - 8);
            out.line("Players on it", InfoText.text(list.isEmpty() ? "none" : list.toString(),
                    ChatFormatting.WHITE));
            String coupling = IslandMetrics.couplingSummary(isl);
            if (coupling != null) {
                out.line("Portal link", InfoText.text(coupling, ChatFormatting.WHITE));
            }
            out.line("Main thread", mainTick(server));
            out.note("This island ticks on its own thread: its TPS is the speed of everything here");
            out.note("(farms, redstone, mobs). Main TPS covers the rest and the global systems.");
        }
        out.more("/fabrolia regions tps", "/fabrolia regions top");
        src.sendSystemMessage(out.build());
        return 1;
    }

    private static MutableComponent islandFigures(RegionizedServer rs, PIsland p) {
        double budgetMs = 1000.0 / IslandMetrics.targetTps(rs, p);
        MutableComponent out = InfoText.join(
                InfoText.state(IslandMetrics.state(rs, p)),
                islandTps(rs, p),
                InfoText.mspt(p.emaUnitNanos / 1_000_000.0, budgetMs, " avg"),
                InfoText.mspt(p.maxUnitNanos / 1_000_000.0, budgetMs, " max"),
                InfoText.text(InfoText.plural(p.cells.size(), "cell", "cells"), ChatFormatting.GRAY));
        String tag = IslandMetrics.pacingTag(rs, p);
        if (tag != null) {
            out.append(InfoText.text(" · " + tag, ChatFormatting.LIGHT_PURPLE));
        }
        return out;
    }

    /** Physical-Main debug task: released log is a separate stage so peer failures surface first. */
    private static void fabrolia$runWedgeMainTask(int ms) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            LoggerFactory.getLogger("fabrolia").warn(
                    "[wedgemain] parking main for {} ms (debug injector)", ms);
            long until = System.nanoTime() + ms * 1_000_000L;
            while (System.nanoTime() < until) {
                LockSupport.parkNanos(20_000L);
            }
        });
        RegionScheduler.runSuccessBodyIfHealthy(() ->
                LoggerFactory.getLogger("fabrolia").warn("[wedgemain] released"));
    }

    // ------------------------------------------------------------------
    // runtime toggle for the master region-threading switch
    // ------------------------------------------------------------------

    /** Runtime toggle, persisted to config. Target is read on execution so two toggles in one tick both run. */
    private static void setEnabled(CommandSourceStack src, BooleanSupplier target) {
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(src.getServer())) {
            src.sendFailure(prefix.copy().append(Component.literal(
                    "Region threading may only be changed on the server thread")
                    .withStyle(ChatFormatting.RED)));
            return;
        }
        if (ParallelProcessor.serverStopping(src.getServer())) {
            src.sendFailure(prefix.copy().append(Component.literal(
                    "Region threading cannot change during server shutdown").withStyle(ChatFormatting.RED)));
            return;
        }
        if (!RegionalPlayerEntityTicksV2.schedulerLifecycleTransitionAllowed(src.getServer())) {
            src.sendFailure(prefix.copy().append(Component.literal(
                    "Region threading cannot change inside an open server-tick phase; retry next tick")
                    .withStyle(ChatFormatting.RED)));
            return;
        }
        // Only a player reads a deferred reply; RCON has already flushed, so send non-player results to server log.
        CommandSourceStack later = src.getPlayer() != null ? src : src.withSource(src.getServer());
        if (RegionScheduler.deferLifecycleTransitionFromCurrentBody(
                src.getServer(), () -> setEnabled(later, target))) {
            // Defer until this command's ExternalPermit retires so stop() does not deadlock waiting for itself.
            if (later != src) {
                src.sendSuccess(() -> prefix.copy().append(Component.literal(
                        "Region threading switches at the end of this tick; the server log has the result")
                        .withStyle(ChatFormatting.GRAY)), false);
            }
            return;
        }
        boolean enable = target.getAsBoolean();
        if (enable && FabroliaConfig.disabled) {
            // Workers would start with every Fabrolia guard switched off.
            src.sendFailure(prefix.copy().append(Component.literal(
                    "Fabrolia is disabled; run /fabrolia config toggle first")
                    .withStyle(ChatFormatting.RED)));
            return;
        }
        boolean previous = FabroliaConfig.enableRegionThreading;
        if (previous == enable) {
            MutableComponent msg = prefix.copy().append(Component.literal(
                    "Region threading already " + (enable ? "ON" : "OFF"))
                    .withStyle(ChatFormatting.YELLOW));
            src.sendSuccess(() -> msg, false);
            return;
        }

        FabroliaConfig.enableRegionThreading = enable;
        FabroliaCommand.saveConfig(src);

        Throwable transitionFailure = null;
        try {
            if (enable) {
                RegionScheduler.start(src.getServer());
                if (!RegionScheduler.isActive()) {
                    throw new IllegalStateException(
                            "region scheduler start returned without an active runtime");
                }
            } else {
                RegionalPlayerEntityTicksV2.setEnabled(src.getServer(), false);
                RegionScheduler.stop();
                if (RegionScheduler.isActive()) {
                    throw new IllegalStateException(
                            "region scheduler stop returned with an active runtime");
                }
            }
        } catch (Throwable failure) {
            // Select the winning failure before fallible config rollback runs.
            transitionFailure = RegionScheduler.publishFatalAndSelectWinner(failure);
        }
        if (transitionFailure != null) {
            // Roll back persisted config only; do not retry or undo a failed runtime transition.
            FabroliaConfig.enableRegionThreading = previous;
            try {
                PlatformUtils.saveConfig();
            } catch (Throwable rollbackFailure) {
                transitionFailure = FailStops.mergeFailure(transitionFailure, rollbackFailure);
            }
            IslandCommands.publishAndPropagate(transitionFailure);
            throw new AssertionError("fatal region transition publication returned");
        }

        OptimizationStatuses.changedBy(Feature.REGIONS, enable, src.getTextName());
        boolean nowActive = RegionScheduler.isActive();
        MutableComponent ok = prefix.copy()
                .append(Component.literal("Region threading ").withStyle(ChatFormatting.WHITE))
                .append(Component.literal(enable ? "ENABLED" : "DISABLED")
                        .withStyle(enable ? ChatFormatting.GREEN : ChatFormatting.GOLD))
                .append(Component.literal(" — scheduler " + (nowActive ? "active" : "dormant")
                        + " (next tick takes effect)").withStyle(ChatFormatting.GRAY));
        src.sendSuccess(() -> ok, true);
    }

    private static int islandList(CommandSourceStack src) {
        InfoText out = InfoText.titled("Islands");
        IslandNames names = IslandNames.forSender(src);
        int n = 0;
        for (ServerLevel lvl : src.getServer().getAllLevels()) {
            var rs = RegionScheduler.forLevel(lvl);
            if (rs == null || !rs.asyncActive) continue;
            var islands = sortedIslands(rs, "mspt");
            if (islands.isEmpty()) continue;
            out.section(InfoText.dimension(lvl.dimension()) + " (" + islands.size() + ")");
            for (var p2 : islands) {
                out.line(islandName(names, rs, p2).append(InfoText.text(" · ", ChatFormatting.DARK_GRAY))
                        .append(InfoText.hover(islandTps(rs, p2), islandFigures(rs, p2).getString()))
                        .append(InfoText.text(" · ", ChatFormatting.DARK_GRAY))
                        .append(InfoText.mspt(p2.emaUnitNanos / 1_000_000.0,
                                1000.0 / IslandMetrics.targetTps(rs, p2), " avg")));
                n++;
            }
            // A session is named after its island, with the players on it.
            String pacing = names.everything() ? pacingSessions(rs) : null;
            if (pacing != null) out.note(pacing);
        }
        if (n == 0) {
            out.line(InfoText.text("No async islands are running (async islands off?).", ChatFormatting.GRAY));
            out.more("/fabrolia regions");
        } else {
            out.note("Hover a name for its handle, the TPS for all figures.");
            out.more(withRawRows(src, "/fabrolia regions top"));
        }
        src.sendSystemMessage(out.build());
        return n;
    }

    private static String[] withRawRows(CommandSourceStack src, String command) {
        return PlatformPermission.check(src, "command.regions.toggle", 4)
                ? new String[]{command, "/fabrolia regions top verbose"} : new String[]{command};
    }

    /** Snapshot keys before sorting: live volatile fields violate TimSort's comparator contract. */
    private static List<PIsland> sortedIslands(RegionizedServer rs, String sort) {
        var list = new ArrayList<>(rs.islandRegistry.islands());
        IdentityHashMap<Object, Long> key = new IdentityHashMap<>();
        for (var p2 : list) key.put(p2, sortKey(p2, sort));
        boolean asc = "tps".equals(sort); // lowest tps first = the problems
        list.sort((a, b) -> asc ? Long.compare(key.get(a), key.get(b))
                : Long.compare(key.get(b), key.get(a)));
        return list;
    }

    private static long sortKey(PIsland p2, String sort) {
        return switch (sort) {
            case "maxmspt" -> p2.maxUnitNanos;
            case "lag" -> p2.lagNanos;
            case "tps" -> {
                // Unmeasured islands sort last rather than as 0 TPS.
                double tps = IslandMetrics.actualTps(p2);
                yield Double.isNaN(tps) ? Long.MAX_VALUE : (long) (tps * 1000);
            }
            default -> p2.emaUnitNanos; // mspt
        };
    }

    private static String pacingSessions(RegionizedServer rs) {
        StringBuilder sb = new StringBuilder();
        for (var sn : rs.temporalSessions) {
            sb.append(sb.isEmpty() ? "Pacing sessions: " : "; ").append(sn.label);
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static int setPlayerEntityTicks(CommandContext<CommandSourceStack> ctx, boolean turningOn) {
        MinecraftServer server = ctx.getSource().getServer();
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            send(ctx, "regional player entity ticks v2: ",
                    "REFUSED — mode transitions may only run on the server thread", false);
            return 0;
        }
        // An island may be parked mid-player-tick here and cannot yield ownership.
        if (!RegionalPlayerEntityTicksV2.schedulerLifecycleTransitionAllowed(server)
                || IslandCommands.inRoutedBatch()) {
            send(ctx, "regional player entity ticks v2: ",
                    "REFUSED — not inside a running server tick; retry next tick", false);
            return 0;
        }
        boolean previousPreference = FabroliaConfig.enablePlayerTickActor;
        String refusal = turningOn ? RegionalPlayerEntityTicksV2.refusalReason(server) : null;
        if (refusal != null) {
            send(ctx, "regional player entity ticks v2: ", "REFUSED — " + refusal, false);
            return 0;
        }

        FabroliaConfig.enablePlayerTickActor = turningOn;
        FabroliaCommand.saveConfig(ctx.getSource());

        Throwable transitionFailure = null;
        try {
            if (!RegionalPlayerEntityTicksV2.setEnabled(server, turningOn)) {
                throw new IllegalStateException(
                        "player-tick runtime refused after its prerequisites were validated");
            }
        } catch (Throwable failure) {
            // Select the winning failure before fallible config rollback runs.
            transitionFailure = RegionScheduler.publishFatalAndSelectWinner(failure);
        }
        if (transitionFailure != null) {
            // Restore persisted preference only; do not retry or undo a partial ownership transition.
            FabroliaConfig.enablePlayerTickActor = previousPreference;
            try {
                PlatformUtils.saveConfig();
            } catch (Throwable cleanup) {
                transitionFailure = FailStops.mergeFailure(transitionFailure, cleanup);
            }
            IslandCommands.publishAndPropagate(transitionFailure);
            throw new AssertionError("fatal player transition publication returned");
        }
        if (previousPreference != turningOn) {
            OptimizationStatuses.changedBy(Feature.PLAYER_TICKS, turningOn, ctx.getSource().getTextName());
        } else {
            OptimizationStatuses.refresh();
        }
        send(ctx, "regional player entity ticks: ", turningOn
                ? "ON — supported real players and exact Carpet fake players are owned by their autonomous island; "
                  + "island-safe packets, entity tick and real listener/tickPlayer use the island FIFO; block use runs on Main; "
                  + "saved and restored automatically after restart"
                : "off — island player ownership is disabled; "
                  + "players return to MAIN_SYNC at the next safe boundary; saved for restart",
                true);
        return 1;
    }

    private static int islandTop(CommandSourceStack src, int count, String sort, boolean verbose) {
        if (!Set.of("mspt", "maxmspt", "lag", "tps").contains(sort)) {
            src.sendFailure(prefix.copy().append(Component.literal(
                    "Unknown sort '" + sort + "': use mspt, maxmspt, lag or tps").withStyle(ChatFormatting.RED)));
            return 0;
        }
        ArrayList<Object[]> rows = new ArrayList<>();
        for (ServerLevel lvl : src.getServer().getAllLevels()) {
            var rs = RegionScheduler.forLevel(lvl);
            if (rs == null || !rs.asyncActive) continue;
            for (var p2 : rs.islandRegistry.islands()) rows.add(new Object[]{rs, p2});
        }
        if (rows.isEmpty()) {
            InfoText none = InfoText.titled("Islands")
                    .line(InfoText.text("No async islands are running (async islands off?).", ChatFormatting.GRAY))
                    .more("/fabrolia regions");
            src.sendSystemMessage(none.build());
            return 0;
        }
        // Snapshot keys before sorting so live volatile updates cannot violate TimSort.
        IdentityHashMap<Object, Long> key = new IdentityHashMap<>();
        for (Object[] row : rows) key.put(row, sortKey((PIsland) row[1], sort));
        boolean asc = "tps".equals(sort); // lowest tps first = the problems
        rows.sort((a, b) -> asc ? Long.compare(key.get(a), key.get(b))
                : Long.compare(key.get(b), key.get(a)));
        int shown = Math.min(count, rows.size());
        if (verbose) {
            // Plain machine-parsed rows (" L=", "island#id/gen", "[handle]").
            for (int rank = 1; rank <= shown; rank++) {
                Object[] row = rows.get(rank - 1);
                src.sendSystemMessage(Component.literal(IslandMetrics.row(
                        (RegionizedServer) row[0], (PIsland) row[1], rank)));
            }
            return shown;
        }
        String by = switch (sort) {
            case "maxmspt" -> "max MSPT";
            case "lag" -> "lag";
            case "tps" -> "lowest TPS";
            default -> "average MSPT";
        };
        InfoText out = InfoText.titled("Top " + shown + " of " + rows.size() + " islands by " + by);
        IslandNames names = IslandNames.forSender(src);
        boolean anyLagging = false;
        for (int rank = 1; rank <= shown; rank++) {
            Object[] row = rows.get(rank - 1);
            var rs = (RegionizedServer) row[0];
            var p2 = (PIsland) row[1];
            anyLagging |= IslandMetrics.state(rs, p2) == IslandMetrics.State.LAGGING;
            out.line(InfoText.text(rank + ". ", ChatFormatting.GRAY).append(islandName(names, rs, p2)));
            out.detail(islandFigures(rs, p2));
        }
        out.note("Healthy = within 10 % of its target TPS (20); Lagging = below that.");
        if (anyLagging) {
            out.note("A lagging island slows only itself: everything on it runs at its TPS.");
        }
        out.more(withRawRows(src, "/fabrolia regions top 10 tps"));
        src.sendSystemMessage(out.build());
        return shown;
    }

    public static int tickRateIslandHere(CommandContext<CommandSourceStack> ctx) {
        return islandRateHere(ctx.getSource(), FloatArgument.getFloat(ctx, "tps"));
    }

    public static int tickSprintIslandHere(CommandContext<CommandSourceStack> ctx) {
        return islandSprintHere(ctx.getSource(), LongArgument.getLong(ctx, "ticks"));
    }

    private static Object[] islandByPlayer(CommandSourceStack src, String name) {
        var pl = src.getServer().getPlayerList().getPlayerByName(name);
        if (pl == null || !(pl.level() instanceof ServerLevel lvl)) return null;
        var rs = RegionScheduler.forLevel(lvl);
        var isl = rs == null ? null : rs.islandOwnerOfChunk(pl.chunkPosition().pack());
        return isl == null ? null : new Object[]{rs, isl};
    }

    private static Object[] islandById(CommandSourceStack src, String dim, long id, long gen) {
        for (ServerLevel lvl : src.getServer().getAllLevels()) {
            if (!lvl.dimension().identifier().toString().equals(dim)
                    && !lvl.dimension().identifier().getPath().equals(dim)) continue;
            var rs = RegionScheduler.forLevel(lvl);
            if (rs == null || !rs.asyncActive) continue; // async off: pacing here would race main's sync tick
            for (var p2 : rs.islandRegistry.islands()) {
                if (p2.id == id && p2.gen == gen) return new Object[]{rs, p2};
            }
        }
        return null;
    }

    private static int applyRate(CommandSourceStack src, Object[] t, float tps) {
        if (t != null && !((RegionizedServer) t[0]).asyncActive) {
            src.sendFailure(Component.literal(
                    "Island rate unavailable with a shared clock; /tick rate changes the whole server."));
            return 0;
        }
        if (t == null) { src.sendSystemMessage(Component.literal("island not found (id reused? use handle from island list)")); return 0; }
        var rs = (RegionizedServer) t[0];
        var isl = (PIsland) t[1];
        long oldEff = TemporalControl.effectiveTargetNanos(rs, isl);
        long genBefore = isl.pacingGen;
        long[] replaced = TemporalControl.replaceRateSessions(rs, isl);
        var sess = TemporalControl.addRateSession(rs, isl, tps, "rate:" + IslandMetrics.label(rs, isl));
        long newEff = TemporalControl.effectiveTargetNanos(rs, isl);
        String label = IslandMetrics.label(rs, isl);
        String handle = IslandMetrics.handle(rs, isl);
        // MainClock caps island rate at Main's rate; report when the requested rate exceeds it.
        float mainTps = src.getServer().tickRateManager().tickrate();
        String cap = MainClock.ENABLED && tps > mainTps
                ? String.format(Locale.ROOT,
                        " | capped at the server's %.1f tps: islands never run ahead of the server's tick", mainTps)
                : "";
        src.sendSystemMessage(Component.literal(String.format(Locale.ROOT,
                "%s [%s] island#%d/gen%d: rate request %.1f tps | effective %.1f -> %.1f tps | %s -> session#%d | pacingGen %d -> %d%s",
                label, handle, isl.id, isl.gen, tps,
                1.0e9 / oldEff, 1.0e9 / newEff,
                replaced.length == 0 ? "new" : "replaced session#" + Arrays.toString(replaced),
                sess.id, genBefore, isl.pacingGen, cap)));
        TemporalControl.awaitCommit(rs, isl, src, "rate " + tps + " on " + label + " [" + handle + "]");
        return 1;
    }

    private static int applySprint(CommandSourceStack src, Object[] t, long ticks) {
        if (t != null && !((RegionizedServer) t[0]).asyncActive) {
            src.sendFailure(Component.literal(
                    "Island sprint unavailable with a shared clock; /tick sprint advances the whole server."));
            return 0;
        }
        if (t == null) { src.sendSystemMessage(Component.literal("island not found (id reused? use handle from island list)")); return 0; }
        var rs = (RegionizedServer) t[0];
        var isl = (PIsland) t[1];
        long genBefore = isl.pacingGen;
        var sess = TemporalControl.addSprintSession(rs, isl, ticks, "sprint:" + IslandMetrics.label(rs, isl));
        IslandTickUnit.submitUnit(rs, isl);
        String label = IslandMetrics.label(rs, isl);
        String handle = IslandMetrics.handle(rs, isl);
        src.sendSystemMessage(Component.literal(
                label + " [" + handle + "] island#" + isl.id + "/gen" + isl.gen + ": sprint "
                + ticks + " ticks (session#" + sess.id + ", pacingGen " + genBefore + " -> " + isl.pacingGen + ")"));
        TemporalControl.awaitCommit(rs, isl, src, "sprint " + ticks + " on " + label + " [" + handle + "]");
        return 1;
    }

    /** The sender's {scheduler, island}, or null after telling them why there is none. */
    private static Object[] islandHere(CommandSourceStack src) {
        ServerPlayer pl;
        try {
            pl = src.getPlayerOrException();
        } catch (CommandSyntaxException e) {
            src.sendSystemMessage(Component.literal("player required"));
            return null;
        }
        var rs = RegionScheduler.forLevel(pl.level());
        var isl = rs == null ? null : rs.islandOwnerOfChunk(pl.chunkPosition().pack());
        if (isl == null) {
            src.sendSystemMessage(Component.literal("no island here (GLOBAL)"));
            return null;
        }
        return new Object[]{rs, isl};
    }

    private static int islandRateHere(CommandSourceStack src, float tps) {
        Object[] here = islandHere(src);
        return here == null ? 0 : applyRate(src, here, tps);
    }

    private static int islandSprintHere(CommandSourceStack src, long ticks) {
        Object[] here = islandHere(src);
        return here == null ? 0 : applySprint(src, here, ticks);
    }

}

package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.platform.PlatformPermission;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.TpsHud;
import com.axalotl.fabrolia.common.utils.TickStats;
import net.minecraft.commands.arguments.IntegerArgument;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.EntityType;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.axalotl.fabrolia.common.ParallelProcessor.getPoolSize;
import static com.axalotl.fabrolia.common.commands.FabroliaCommand.prefix;
import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

public class StatsCommand {

    /** Five minutes at 20 TPS. */
    private static final int MAX_RECORDING_TICKS = 6000;

    public static LiteralArgumentBuilder<CommandSourceStack> registerStatus(LiteralArgumentBuilder<CommandSourceStack> root) {
        return root.then(literal("stats").requires(PlatformPermission.require("command.statistics", 0))
                .executes(cmdCtx -> {
                    showGeneralStats(cmdCtx.getSource());
                    return 1;
                })
                .then(literal("entity")
                        .executes(cmdCtx -> {
                            showEntityStats(cmdCtx.getSource(), 10);
                            return 1;
                        })
                        .then(argument("count", IntegerArgument.integer(1, 100))
                                .executes(cmdCtx -> {
                                    int count = IntegerArgument.getInteger(cmdCtx, "count");
                                    showEntityStats(cmdCtx.getSource(), count);
                                    return 1;
                                })
                                // Bounded: the stats command is open to every
                                // player, and one recording refuses all others
                                // until it ends.
                                .then(argument("ticks", IntegerArgument.integer(1, MAX_RECORDING_TICKS))
                                        .executes(cmdCtx -> {
                                            int count = IntegerArgument.getInteger(cmdCtx, "count");
                                            int ticks = IntegerArgument.getInteger(cmdCtx, "ticks");
                                            return startRecordingAndShow(cmdCtx.getSource(), count, ticks) ? 1 : 0;
                                        })))));
    }

    /** The report arrives from {@link ParallelProcessor#onServerTickStart} once the ticks are complete. */
    private static boolean startRecordingAndShow(CommandSourceStack source, int topCount, int ticks) {
        boolean started = RegionScheduler.callSuccessBooleanIfHealthy(() -> TickStats.startRecording(ticks,
                recording -> fabrolia$runEntityStatsTask(source.getServer(), source, topCount, recording)));
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            if (started) {
                source.sendSystemMessage(prefix.copy().append(Component.literal(
                        "Recording entity ticks for " + ticks + " server ticks (about "
                                + Math.max(1, ticks / 20) + " s at 20 TPS)...")
                        .withStyle(ChatFormatting.YELLOW)));
            } else {
                source.sendFailure(prefix.copy().append(Component.literal(
                        "Another entity tick recording is still running. Try again when it has ended.")));
            }
        });
        return started;
    }

    private static void showGeneralStats(CommandSourceStack source) {
        MinecraftServer server = source.getServer();

        int totalEntities = 0;
        for (var world : server.getAllLevels()) {
            for (var entity : world.getAllEntities()) {
                if (entity.isAlive()) {
                    totalEntities++;
                }
            }
        }

        var rate = server.tickRateManager();
        InfoText out = InfoText.titled("Fabrolia stats");
        out.line("Fabrolia", FabroliaConfig.disabled
                ? InfoText.text("disabled", ChatFormatting.RED)
                : InfoText.text("enabled", ChatFormatting.GREEN));
        out.line("Main thread", InfoText.join(
                InfoText.tps(TpsHud.mainTpsValue(), rate.tickrate()),
                InfoText.mspt(server.getAverageTickTimeNanos() / 1_000_000.0, rate.millisecondsPerTick(), "")));
        out.line("Entities", InfoText.text(InfoText.count(totalEntities), ChatFormatting.WHITE));
        out.line("Threads", InfoText.text(String.valueOf(getPoolSize()), ChatFormatting.WHITE));

        out.section("Features");
        // These switches act on Main's lane and the flat (non-island) mode only: island units
        // always spawn and random-tick on their workers, so the labels name the lane.
        out.line("Main-lane spawning", InfoText.onOff(FabroliaConfig.enableFabroliaSpawn));
        out.line("Main-lane random ticks", InfoText.onOff(FabroliaConfig.enableFabroliaRandomTicks));
        out.line("Flat-mode despawn", InfoText.onOff(FabroliaConfig.enableFabroliaDespawn));
        if (PlatformUtils.isModLoaded("vmp")) {
            out.line("VMP tracking", InfoText.onOff(FabroliaConfig.enableFabroliaVmpTracking));
        }
        out.more("/fabrolia regions", "/fabrolia stats entity 10");
        source.sendSystemMessage(out.build());
    }

    private static void showEntityStats(CommandSourceStack source, int topCount) {
        MinecraftServer server = source.getServer();
        RegionScheduler.runSuccessBodyIfHealthy(() -> server.execute(
                () -> fabrolia$runEntityStatsTask(server, source, topCount, null)));
    }

    /** Atomic entry for the scan.  The command reply is a successor stage, not
     * part of an already-entered scan body.
     *
     * @param recording the finished recording to report, or null for the counts alone */
    private static void fabrolia$runEntityStatsTask(
            MinecraftServer server, CommandSourceStack source, int topCount,
            TickStats.Recording recording) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            Map<EntityType<?>, Integer> entityTypeCounts = new HashMap<>();
            Map<EntityType<?>, Boolean> entityTypeFabrolia = new HashMap<>();
            AtomicInteger totalEntities = new AtomicInteger(0);
            AtomicInteger totalFabroliaEntities = new AtomicInteger(0);

            InfoText out = InfoText.titled("Entity stats");
            out.section("Tick eligibility by dimension");

            server.getAllLevels().forEach(world -> {
                AtomicInteger worldCount = new AtomicInteger(0);
                AtomicInteger fabroliaCount = new AtomicInteger(0);

                world.getAllEntities().forEach(entity -> {
                    if (entity.isAlive()) {
                        EntityType<?> entityType = entity.getType();
                        worldCount.incrementAndGet();
                        totalEntities.incrementAndGet();
                        entityTypeCounts.merge(entityType, 1, Integer::sum);

                        // Region mode admits entities through requiresMainThread (RegionizedServer
                        // .tickOneAdmitted); the flat-pool sync policy (blocked classes, config
                        // synchronizedEntities) only applies when regions are off.
                        boolean isFabrolia = !FabroliaConfig.disabled
                                && (RegionScheduler.isActive() && RegionScheduler.forLevel(world) != null
                                        ? !ParallelProcessor.requiresMainThread(entity)
                                        : !ParallelProcessor.shouldTickSynchronously(entity));
                        entityTypeFabrolia.put(entityType, isFabrolia);

                        if (isFabrolia) {
                            fabroliaCount.incrementAndGet();
                            totalFabroliaEntities.incrementAndGet();
                        }
                    }
                });

                out.line(InfoText.text(InfoText.dimension(world.dimension()),
                                InfoText.dimensionColor(world.dimension())),
                        entitySplit(worldCount.get(), fabroliaCount.get()));
            });

            out.line("Total", entitySplit(totalEntities.get(), totalFabroliaEntities.get()));
            out.note("parallel = worker-eligible, not a measured tick; ordered entity passes may still run on main");

            if (recording != null) appendRecording(out, recording);

            if (topCount > 0 && !entityTypeCounts.isEmpty()) {
                out.section("Top " + Math.min(topCount, entityTypeCounts.size()) + " entity types");

                final int[] rank = {1};
                entityTypeCounts.entrySet().stream()
                        .sorted(Map.Entry.<EntityType<?>, Integer>comparingByValue().reversed())
                        .limit(topCount)
                        .forEach(entry -> {
                            EntityType<?> type = entry.getKey();
                            int count = entry.getValue();
                            boolean isFabrolia = entityTypeFabrolia.getOrDefault(type, false);

                            Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
                            MutableComponent row = InfoText.text(rank[0] + ". ", ChatFormatting.GRAY)
                                    .append(InfoText.text(id.getPath(), ChatFormatting.WHITE))
                                    .append(InfoText.text(": ", ChatFormatting.GRAY))
                                    .append(InfoText.text(InfoText.count(count), ChatFormatting.WHITE))
                                    .append(InfoText.text(" · ", ChatFormatting.DARK_GRAY))
                                    .append(isFabrolia
                                            ? InfoText.text("parallel", ChatFormatting.AQUA)
                                            : InfoText.text("main", ChatFormatting.RED));

                            if (recording != null) {
                                row.append(InfoText.text(" · ", ChatFormatting.DARK_GRAY))
                                        .append(InfoText.text(perTick(recording, recording.nanosOf(type))
                                                + " work/tick", ChatFormatting.GREEN));
                            }
                            out.line(row);

                            rank[0]++;
                        });
            }
            if (recording == null) {
                out.more("/fabrolia stats entity 10 200");
                out.note("(the second number records entity tick times for that many server ticks)");
            }
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> source.sendSystemMessage(out.build()));
        });
    }

    private static void appendRecording(InfoText out, TickStats.Recording recording) {
        TickStats.Work total = recording.total();
        long entityTicks = total.workerTicks() + total.mainTicks();
        double workerShare = entityTicks == 0 ? 0.0 : total.workerTicks() * 100.0 / entityTicks;

        out.section("Recorded " + InfoText.plural(recording.ticks(), "server tick", "server ticks"));
        out.line("Entity ticks", InfoText.join(
                InfoText.text(InfoText.count(entityTicks), ChatFormatting.WHITE),
                InfoText.text(InfoText.count(total.workerTicks()) + " on workers", ChatFormatting.AQUA),
                InfoText.text(InfoText.count(total.mainTicks()) + " on main", ChatFormatting.RED),
                InfoText.text(String.format(Locale.ROOT, "%.1f%% on workers", workerShare),
                        ChatFormatting.GRAY)));
        out.line("Entity work per tick", InfoText.join(
                InfoText.text(perTick(recording, total.workerNanos() + total.mainNanos()), ChatFormatting.GREEN),
                InfoText.text(perTick(recording, total.workerNanos()) + " on workers", ChatFormatting.AQUA),
                InfoText.text(perTick(recording, total.mainNanos()) + " on main", ChatFormatting.RED)));
        out.line("Main's entity phase per tick", InfoText.text(
                perTick(recording, recording.entityPhaseNanos()) + " wall time", ChatFormatting.GREEN));
        out.note("work = time inside entity ticks (passengers within their vehicle's), added up over all threads");
        out.note("islands also tick outside main's entity phase, so the two do not give a speedup");
    }

    private static String perTick(TickStats.Recording recording, long nanos) {
        return String.format(Locale.ROOT, "%.3f ms", recording.millisPerTick(nanos));
    }

    /** "1,234 · 1,200 parallel · 34 main". */
    private static MutableComponent entitySplit(int total, int parallel) {
        return InfoText.join(
                InfoText.text(InfoText.count(total), ChatFormatting.WHITE),
                InfoText.text(InfoText.count(parallel) + " parallel", ChatFormatting.AQUA),
                InfoText.text(InfoText.count(total - parallel) + " main",
                        total - parallel > 0 ? ChatFormatting.RED : ChatFormatting.GRAY));
    }
}

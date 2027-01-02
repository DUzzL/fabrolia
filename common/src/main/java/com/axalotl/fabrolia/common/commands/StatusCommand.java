package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.OptimizationStatus;
import com.axalotl.fabrolia.common.config.OptimizationStatuses.Feature;
import com.axalotl.fabrolia.common.config.OptimizationStatuses.Group;
import com.axalotl.fabrolia.common.platform.PlatformPermission;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.CrossDimLinks;
import com.axalotl.fabrolia.common.regions.IslandBlockEntityTicks;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.RandomChunkPass;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.SpawnProbe;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.MutableComponent;

import java.util.Locale;

import static net.minecraft.commands.Commands.literal;

final class StatusCommand {
    private StatusCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> register(LiteralArgumentBuilder<CommandSourceStack> root) {
        return root.then(literal("status").requires(PlatformPermission.require("command.statistics", 0))
                .executes(ctx -> show(ctx.getSource())));
    }

    private static int show(CommandSourceStack source) {
        InfoText out = InfoText.titled("Fabrolia optimization status");
        Feature[] features = Feature.values();
        for (Group group : Group.values()) {
            boolean heading = false;
            for (Feature feature : features) {
                if (feature.group != group) continue;
                OptimizationStatus.View view = feature.view();
                if (view == null) continue;
                if (feature == Feature.SLEEPING_TICKERS && view.state() == OptimizationStatus.State.ON) {
                    String reason = IslandBlockEntityTicks.sleepingTickerBlocker(source.getLevel());
                    if (reason != null) view = new OptimizationStatus.View(OptimizationStatus.State.OFF, reason, false);
                }
                if (!heading) {
                    out.section(group.title);
                    heading = true;
                }
                MutableComponent value = switch (view.state()) {
                    case ON -> InfoText.text("on", ChatFormatting.GREEN);
                    case OFF -> InfoText.text("off", ChatFormatting.GRAY);
                    case SUSPENDED -> InfoText.text("suspended", ChatFormatting.YELLOW);
                };
                String detail = view.state() == OptimizationStatus.State.ON ? metric(feature) : view.reason();
                if (detail != null) {
                    value.append(InfoText.text(" — " + detail, ChatFormatting.GRAY));
                }
                if (view.restart()) value.append(InfoText.text(" (restart required)", ChatFormatting.YELLOW));
                out.line(feature.title, value);
                if (feature == Feature.REGIONS) {
                    out.line("Worker cores", InfoText.text(RegionScheduler.workerCores(), ChatFormatting.WHITE));
                }
            }
        }
        source.sendSystemMessage(out.build());
        return 1;
    }

    private static String metric(Feature feature) {
        return switch (feature) {
            case REGIONS, ENTITY_CALCULATIONS -> workers(RegionScheduler.workerCount());
            case SPAWN_HELP -> InfoText.plural(SpawnProbe.screened(), "attempt screened", "attempts screened");
            case ASYNC -> {
                int islands = 0;
                for (var level : RegionScheduler.allAsync()) islands += level.islandRegistry().islands().size();
                yield InfoText.plural(islands, "island", "islands") + " now";
            }
            case CROSS_DIMENSION -> InfoText.plural(CrossDimLinks.linkCount(), "link", "links");
            case PARALLEL_MOBS -> String.format(Locale.ROOT, "%.1f%% of counted turns shared", MobTurn.sharedPercent());
            case SPAWN, FLAT_DESPAWN, TRACKING -> workers(ParallelProcessor.getPoolSize());
            case RANDOM_TICKS -> workers(RegionScheduler.workerCount());
            case RANDOM_TICK_HELP -> InfoText.plural(RandomChunkPass.screened(), "chunk screened", "chunks screened");
            case PLAYER_TICKS -> InfoText.plural(AsyncIslandPlayerTicks.completedIslandTurns(), "island turn", "island turns");
            case PACKETS -> InfoText.plural(AsyncIslandPlayerTicks.replayedPacketCount(), "packet replayed", "packets replayed");
            default -> null;
        };
    }

    private static String workers(int count) {
        return InfoText.plural(count, "worker", "workers") + " available";
    }
}

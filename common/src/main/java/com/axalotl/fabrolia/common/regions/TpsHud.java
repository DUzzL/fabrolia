package com.axalotl.fabrolia.common.regions;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Action-bar TPS/MSPT HUD ({@code /fabrolia regions tps}), updated once per second from the overworld drive:
 * Main TPS/MSPT plus the subscriber's island (or "Here: main thread") and any cross-dimension partners.
 */
public final class TpsHud {

    private static final Set<UUID> SUBSCRIBERS = ConcurrentHashMap.newKeySet();
    private static final TpsWindow MAIN_TPS_WINDOW = new TpsWindow(TpsWindow.ONE_SECOND_NANOS, 20.0, 5);
    private static long mainEmaNanos;
    private static double mainTps = 20.0;

    private TpsHud() {}

    public static double mainTpsValue() {
        return mainTps;
    }

    public static boolean toggle(ServerPlayer player) {
        UUID id = player.getUUID();
        if (SUBSCRIBERS.remove(id)) return false;
        SUBSCRIBERS.add(id);
        return true;
    }

    /** Main thread, once per overworld tick. */
    public static void tick(MinecraftServer server, ServerLevel overworld) {
        if (!Level.OVERWORLD.equals(overworld.dimension())) return;
        long now = System.nanoTime();
        mainEmaNanos = server.getAverageTickTimeNanos();
        long gt = overworld.getGameTime();
        boolean mainSampleUpdated = MAIN_TPS_WINDOW.update(gt, now);
        mainTps = MAIN_TPS_WINDOW.value();
        if (!mainSampleUpdated) {
            return;
        }
        IslandMetrics.sampleAll();
        if (SUBSCRIBERS.isEmpty()) {
            return;
        }
        IdentityHashMap<IslandRegistry.PIsland, List<ServerPlayer>> roster = new IdentityHashMap<>();
        for (ServerPlayer pl : server.getPlayerList().getPlayers()) {
            if (!(pl.level() instanceof ServerLevel plLevel)) continue;
            RegionizedServer plRs = RegionScheduler.forLevel(plLevel);
            if (plRs == null || !plRs.asyncActive) continue;
            IslandRegistry.PIsland owner = plRs.islandOwnerOfChunk(pl.chunkPosition().pack());
            if (owner != null) roster.computeIfAbsent(owner, k -> new ArrayList<>(4)).add(pl);
        }
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (!SUBSCRIBERS.contains(p.getUUID())) continue;
            p.connection.send(new ClientboundSetActionBarTextPacket(buildLine(p, roster)));
        }
    }

    private static ChatFormatting dimColor(ServerPlayer pl) {
        return pl.level() instanceof ServerLevel sl ? dimColor(sl.dimension()) : ChatFormatting.WHITE;
    }

    public static ChatFormatting dimColor(ResourceKey<Level> dim) {
        if (Level.OVERWORLD.equals(dim)) return ChatFormatting.GREEN;
        if (Level.NETHER.equals(dim)) return ChatFormatting.RED;
        if (Level.END.equals(dim)) return ChatFormatting.LIGHT_PURPLE;
        return ChatFormatting.WHITE;
    }

    private static List<ServerPlayer> visibleRoster(
            IdentityHashMap<IslandRegistry.PIsland, List<ServerPlayer>> roster,
            IslandRegistry.PIsland island, ServerPlayer viewer) {
        List<ServerPlayer> players = new ArrayList<>(roster.getOrDefault(island, List.of()));
        players.removeIf(player -> !IslandMetrics.canSee(viewer, player));
        return players;
    }

    private static void appendRoster(MutableComponent out, List<ServerPlayer> players) {
        if (players.isEmpty()) return;
        out.append(Component.literal(" ["));
        int shown = Math.min(players.size(), 3);
        for (int i = 0; i < shown; i++) {
            ServerPlayer pl = players.get(i);
            if (i > 0) out.append(Component.literal(" "));
            out.append(Component.literal(pl.getName().getString()).withStyle(dimColor(pl)));
        }
        if (players.size() > shown) out.append(Component.literal(" +" + (players.size() - shown)));
        out.append(Component.literal("]"));
    }

    private static Component buildLine(ServerPlayer p,
            IdentityHashMap<IslandRegistry.PIsland, List<ServerPlayer>> roster) {
        var rate = p.level().getServer().tickRateManager();
        MutableComponent out = grey("Main ")
                .append(tpsValue(mainTps, rate.tickrate()))
                .append(grey(" "))
                .append(msValue(mainEmaNanos / 1_000_000.0, rate.millisecondsPerTick()));
        if (!(p.level() instanceof ServerLevel sl)) return out;
        RegionizedServer rs = RegionScheduler.forLevel(sl);
        if (rs == null || !rs.asyncActive) {
            out.append(grey(" | Islands off"));
            return out;
        }
        IslandRegistry.PIsland isl = rs.islandOwnerOfChunk(p.chunkPosition().pack());
        if (isl == null) {
            out.append(grey(" | Here: main thread"));
            return out;
        }
        out.append(grey(" | Island"));
        if (isl.alias != null) out.append(Component.literal(" " + isl.alias).withStyle(ChatFormatting.WHITE));
        appendRoster(out, visibleRoster(roster, isl, p));
        double target = IslandMetrics.targetTps(rs, isl);
        out.append(grey(" "))
                .append(tpsValue(IslandMetrics.actualTps(isl), target))
                .append(grey(" "))
                .append(msValue(isl.emaUnitNanos / 1_000_000.0, 1000.0 / target));

        CrossDimLinks.Coupling c = isl.crossDimCoupling;
        if (c == null) return out;
        out.append(grey(String.format(Locale.ROOT,
                " | Linked x%d @%.1f TPS",
                c.members.size() - 1,
                c.sharedTargetNanos > 0 ? 1_000_000_000.0 / c.sharedTargetNanos : 20.0)));
        int shown = 0;
        int more = 0;
        for (int i = 0; i < c.members.size(); i++) {
            IslandRegistry.PIsland m = c.members.get(i);
            if (m == isl) continue;
            List<ServerPlayer> players = visibleRoster(roster, m, p);
            if (players.isEmpty()) continue;
            if (shown < 2) {
                appendRoster(out, players);
                shown++;
            } else {
                more++;
            }
        }
        if (more > 0) out.append(grey(" +" + more));
        return out;
    }

    private static MutableComponent grey(String text) {
        return Component.literal(text).withStyle(ChatFormatting.GRAY);
    }

    private static MutableComponent tpsValue(double tps, double target) {
        return Component.literal((Double.isNaN(tps) ? "--" : String.format(Locale.ROOT, "%.1f", tps)) + " TPS")
                .withStyle(CarpetTpsLines.tpsColor(tps, target));
    }

    private static MutableComponent msValue(double ms, double budgetMs) {
        return Component.literal(String.format(Locale.ROOT, "%.1f ms", ms))
                .withStyle(CarpetTpsLines.msptColor(ms, budgetMs));
    }
}

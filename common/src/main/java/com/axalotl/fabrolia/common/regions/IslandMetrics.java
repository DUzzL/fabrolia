package com.axalotl.fabrolia.common.regions;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

/**
 * Reader-side island metrics (main-thread commands/HUD). Actual TPS uses a cached per-island window
 * over {@code unitsCompleted}, never clamped, with idempotent reads within a window.
 */
public final class IslandMetrics {

    private IslandMetrics() {}

    /** Main thread only. NaN until the island's first complete window. */
    public static double actualTps(IslandRegistry.PIsland p) {
        p.tpsWindow.update(p.unitsCompleted, System.nanoTime());
        return p.tpsWindow.value();
    }

    /**
     * Display-only human label (cached ~5s; recomputed on demand).
     * Priority: real players -> players+bots -> bots -> Spawn -> {@code No players @x,z}.
     */
    public static String label(RegionizedServer rs, IslandRegistry.PIsland p) {
        long now = System.nanoTime();
        String cached = p.labelCache;
        if (cached != null && now - p.labelCacheNanos < 5_000_000_000L) {
            return cached;
        }
        String auto = autoLabel(rs, p);
        String out = p.alias != null ? p.alias + " [" + auto + "]" : auto;
        p.labelCache = out;
        p.labelCacheNanos = now;
        return out;
    }

    /** Online players standing on the island, real players first, then Carpet bots. Main thread only. */
    public static List<ServerPlayer> playersOn(RegionizedServer rs, IslandRegistry.PIsland p) {
        ArrayList<ServerPlayer> real = new ArrayList<>(4);
        ArrayList<ServerPlayer> bots = new ArrayList<>(4);
        var server = RegionScheduler.getServer();
        if (server != null) {
            for (ServerPlayer pl : server.getPlayerList().getPlayers()) {
                if (pl.level() != rs.level) continue;
                if (rs.islandOwnerOfChunk(pl.chunkPosition().pack()) == p) {
                    (isBot(pl) ? bots : real).add(pl);
                }
            }
        }
        real.addAll(bots);
        return real;
    }

    public static boolean isBot(ServerPlayer pl) {
        return pl.getClass().getName().contains("Fake");
    }

    /** Whether a readout may name {@code player} to {@code viewer} (hides spectators, vanished, invisible). */
    public static boolean canSee(ServerPlayer viewer, ServerPlayer player) {
        return player == viewer || viewer != null
                && player.broadcastToPlayer(viewer) && !player.isInvisibleTo(viewer);
    }

    /** Label for a reader who may not learn who is where: only {@code named}, else no hint about players or place. */
    public static String reducedLabel(RegionizedServer rs, IslandRegistry.PIsland p, List<ServerPlayer> named) {
        String auto = !named.isEmpty() ? names(named) : holdsSpawn(rs, p) ? "Spawn" : "Island " + handle(rs, p);
        return p.alias != null ? p.alias + " [" + auto + "]" : auto;
    }

    private static String autoLabel(RegionizedServer rs, IslandRegistry.PIsland p) {
        List<ServerPlayer> players = playersOn(rs, p);
        if (!players.isEmpty()) return names(players);
        if (holdsSpawn(rs, p)) return "Spawn";
        var it = p.cells.iterator();
        if (it.hasNext()) {
            long cell = it.nextLong();
            RegionGrid grid = RegionScheduler.grid();
            int shift = grid == null ? RegionGrid.DEFAULT_SHIFT : grid.shift;
            int bx = (int) cell << (shift + 4);
            int bz = (int) (cell >>> 32) << (shift + 4);
            return "No players @" + bx + "," + bz;
        }
        return "Empty#" + p.id;
    }

    /** "Alice+Bob+1 more"; expects real players first ({@link #playersOn}). */
    private static String names(List<ServerPlayer> players) {
        int real = 0;
        while (real < players.size() && !isBot(players.get(real))) real++;
        int shown = Math.min(Math.min(players.size(), 3), Math.max(2, real));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append('+');
            sb.append(players.get(i).getName().getString());
        }
        if (players.size() > shown) {
            sb.append('+').append(players.size() - shown).append(" more");
        }
        return sb.toString();
    }

    private static boolean holdsSpawn(RegionizedServer rs, IslandRegistry.PIsland p) {
        var spawn = rs.level.getRespawnData();
        return spawn.dimension().equals(rs.level.dimension())
                && rs.islandOwnerOfChunk(ChunkPos.pack(spawn.pos())) == p;
    }

    /** Stable session handle, e.g. "ow-7g42". */
    public static String handle(RegionizedServer rs, IslandRegistry.PIsland p) {
        String dim = rs.level.dimension().identifier().getPath();
        String pre = switch (dim) {
            case "overworld" -> "ow";
            case "the_nether" -> "ne";
            case "the_end" -> "end";
            default -> dim.length() >= 2 ? dim.substring(0, 2) : dim;
        };
        return pre + "-" + p.id + "g" + p.gen;
    }

    /** Resolve a handle across all levels; null when absent or gen-stale. */
    public static Object[] byHandle(String handle) {
        for (var rs : RegionScheduler.allLevels()) {
            if (!rs.asyncActive) continue;
            for (var p : rs.islandRegistry.islands()) {
                if (handle(rs, p).equals(handle)) return new Object[]{rs, p};
            }
        }
        return null;
    }

    public enum State {
        HEALTHY("Healthy"),
        LAGGING("Lagging"),
        STALLED("Stalled"),
        PAUSED("Paused"),
        MEASURING("Measuring");

        private final String label;

        State(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** Main thread only, once per second: keeps every async island's TPS window warm. */
    static void sampleAll() {
        for (RegionizedServer rs : RegionScheduler.allLevels()) {
            if (!rs.asyncActive) continue;
            for (IslandRegistry.PIsland p : rs.islandRegistry.islands()) {
                actualTps(p);
            }
        }
    }

    /** Island's target rate (20 unless rated, sprinting or coupled). */
    public static double targetTps(RegionizedServer rs, IslandRegistry.PIsland p) {
        return 1_000_000_000.0 / targetNanos(rs, p);
    }

    /** Effective tick step: own target or the coupling's shared rate, as IslandTickUnit.prepareCompletion chooses. */
    static long targetNanos(RegionizedServer rs, IslandRegistry.PIsland p) {
        CrossDimLinks.Coupling c = p.crossDimCoupling;
        if (c != null) {
            long shared = c.sharedTargetNanos;
            if (shared > 0) return shared;
        }
        return TemporalControl.effectiveTargetNanos(rs, p);
    }

    /** Main thread only. */
    public static State state(RegionizedServer rs, IslandRegistry.PIsland p) {
        return classify(rs, p, actualTps(p));
    }

    /** Judged on current rate only; clock distance to game time ({@link #ticksBehind}) is not a lag signal. */
    static State classify(RegionizedServer rs, IslandRegistry.PIsland p, double tps) {
        long now = System.nanoTime();
        if (p.unitClaim.get() && p.claimSiteNanos != 0 && now - p.claimSiteNanos > 3_000_000_000L) {
            return State.STALLED;
        }
        if (Double.isNaN(tps)) return State.MEASURING;
        if (tps >= 0.9 * targetTps(rs, p)) return State.HEALTHY;
        var server = RegionScheduler.getServer();
        return server != null && server.tickRateManager().isFrozen() ? State.PAUSED : State.LAGGING;
    }

    /** "sprint", "pinned", "rate 10" or null for an island at the global rate. */
    public static String pacingTag(RegionizedServer rs, IslandRegistry.PIsland p) {
        if (TemporalControl.isSprinting(rs, p)) return "sprint";
        if (TemporalControl.isCoherent(rs, p)) return "pinned";
        long own = TemporalControl.effectiveTargetNanos(rs, p);
        long targetNanos = targetNanos(rs, p);
        if (targetNanos == TemporalControl.globalIslandTargetNanos) return null;
        return String.format(Locale.ROOT, "rate %.1f", 1_000_000_000.0 / targetNanos)
                + (targetNanos != own ? " (set on a portal-linked island)" : "");
    }

    /** Coupling summary string or null when not coupled. Main thread only. */
    public static String couplingSummary(IslandRegistry.PIsland p) {
        CrossDimLinks.Coupling c = p.crossDimCoupling;
        if (c == null) return null;
        int overworld = 0, nether = 0;
        for (int i = 0; i < c.members.size(); i++) {
            IslandRegistry.PIsland m = c.members.get(i);
            if (m == p) continue;
            if (m.level != null && m.level.dimension() == Level.NETHER) nether++;
            else overworld++;
        }
        int others = overworld + nether;
        double tps = c.sharedTargetNanos > 0 ? 1_000_000_000.0 / c.sharedTargetNanos : 20.0;
        return String.format(Locale.ROOT,
                "linked with %d island%s (%d Overworld, %d Nether); all tick together at %.1f TPS",
                others, others == 1 ? "" : "s", overworld, nether, tps);
    }

    /** Ticks the island's clock is behind the level's game time (not current lag). */
    public static long ticksBehind(RegionizedServer rs, IslandRegistry.PIsland p) {
        return rs.level.getGameTime() - p.logicalTick;
    }

    public static String row(RegionizedServer rs, IslandRegistry.PIsland p, int rank) {
        long targetNanos = targetNanos(rs, p);
        return String.format(Locale.ROOT,
                "#%d %s [%s] %s island#%d/gen%d cells=%d+%dh L=%d gt=%d ev=%d/%d tps=%.1f/%.1f mspt=%.2f max=%.2f lag=%dms missed=%d%s%s",
                rank, label(rs, p), handle(rs, p), rs.level.dimension().identifier(), p.id, p.gen,
                p.cells.size(), p.haloCells.size(), p.logicalTick,
                rs.level.getGameTime(), p.eventStashDepths()[0], p.eventStashDepths()[1],
                actualTps(p), 1_000_000_000.0 / targetNanos,
                p.emaUnitNanos / 1_000_000.0, p.maxUnitNanos / 1_000_000.0,
                p.lagNanos / 1_000_000, p.missedDeadlines,
                TemporalControl.isSprinting(rs, p) ? " SPRINT" : "",
                targetNanos != TemporalControl.globalIslandTargetNanos ? " RATE-OVERRIDE" : "");
    }
}

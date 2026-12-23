package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Design 11 prototype: coupling groups.
 *
 * <p>Islands that can write the same server-wide state in the same tick are run as ONE island.
 * The island BFS treats every cell of a group as adjacent, so the existing merge path builds a
 * single unit that executes all member regions in vanilla's phase order (scheduled ticks by
 * trigger/priority/subTick, one block-event FIFO, entity-list order, block-entity registration
 * order). The prototype has one predictor: cells that hold a command block. Every such cell of a
 * level belongs to one group. The group is known before any of its command blocks runs, so the
 * first coupled tick already has vanilla order.
 *
 * <p>Feature off ({@code -Dfabrolia.orderIds=false} or {@code -Dfabrolia.coupling=false}): the
 * tracking mixins are not applied and {@link #ENABLED} is a constant false, so the BFS is unchanged.
 */
public final class CouplingGroups {
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Coupling");

    public static final boolean ENABLED = OrderIds.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.coupling", "true"));

    private CouplingGroups() {}

    /** Command-block positions of one level and their per-cell counts. Guarded by itself. */
    private static final class LevelCommands {
        final LongOpenHashSet positions = new LongOpenHashSet();
        final Long2IntOpenHashMap cellCounts = new Long2IntOpenHashMap();
        /** Bumped when the set of command-block cells changes and at every coupling rebuild. */
        volatile long version;
    }

    private static final ConcurrentHashMap<ServerLevel, LevelCommands> COMMANDS = new ConcurrentHashMap<>();

    // Diagnostics (read by the orderids debug line).
    private static final AtomicLong COMMAND_CELL_CHANGES = new AtomicLong();
    private static final AtomicLong UNION_REBUILDS = new AtomicLong();
    private static final AtomicLong UNIONED_COMPONENTS = new AtomicLong();
    private static final AtomicLong MERGE_CLOCK_EVENTS = new AtomicLong();
    private static final AtomicLong MERGE_CLOCK_NONZERO = new AtomicLong();
    private static final AtomicLong MERGE_CLOCK_MAX_ABS = new AtomicLong();
    private static volatile int lastGroupCells;
    private static volatile int lastGroupComponents;

    /** Any thread: a command block entity was attached to a chunk of {@code level}. */
    public static void commandBlockAdded(ServerLevel level, BlockPos pos) {
        update(level, pos.asLong(), true);
    }

    /** Any thread: a command block entity was removed (block broken, chunk unloaded). */
    public static void commandBlockRemoved(ServerLevel level, BlockPos pos) {
        update(level, pos.asLong(), false);
    }

    private static void update(ServerLevel level, long pos, boolean add) {
        LevelCommands state = add ? COMMANDS.computeIfAbsent(level, ignored -> new LevelCommands()) : COMMANDS.get(level);
        if (state == null) return;
        long cell = cellOf(pos);
        boolean cellChanged;
        synchronized (state) {
            if (add ? !state.positions.add(pos) : !state.positions.remove(pos)) return;
            int before = state.cellCounts.get(cell);
            int after = before + (add ? 1 : -1);
            if (after <= 0) state.cellCounts.remove(cell);
            else state.cellCounts.put(cell, after);
            cellChanged = (before == 0) != (after <= 0);
            if (cellChanged) state.version++;
        }
        if (cellChanged) {
            COMMAND_CELL_CHANGES.incrementAndGet();
            RegionizedServer rs = RegionScheduler.publishedForLevel(level);
            if (rs != null) rs.requestCouplingRebuild();
        }
    }

    /** Main: the level is gone, with its command blocks. */
    static void forget(ServerLevel level) {
        COMMANDS.remove(level);
    }

    /**
     * Island unit of {@code island}: true when it holds every command-block cell of its level (or the
     * level has none). Island cells change only in a rebuild, which bumps the version, so the answer
     * is cached per version on the island.
     */
    static boolean holdsAllCommandCells(IslandRegistry.PIsland island) {
        ServerLevel level = island.domainLevel();
        if (level == null) return false;
        LevelCommands state = COMMANDS.get(level);
        if (state == null) return true;
        long v = state.version;
        if (island.commandCellsVersion == v) return island.commandCellsComplete;
        boolean complete = true;
        synchronized (state) {
            v = state.version;
            for (long cell : state.cellCounts.keySet()) {
                if (!island.cells.contains(cell)) {
                    complete = false;
                    break;
                }
            }
        }
        island.commandCellsComplete = complete;
        island.commandCellsVersion = v;
        return complete;
    }

    /**
     * Physical Main, FIX11: true when {@code island} is its level's command island, i.e. the level
     * has at least one command-block cell and the island holds all of them. Not cached (the cache of
     * {@link #holdsAllCommandCells} is confined to the island's units); island cells change only in
     * a rebuild on Main, so Main reads them directly.
     */
    static boolean isCommandIsland(IslandRegistry.PIsland island) {
        ServerLevel level = island.domainLevel();
        if (level == null) return false;
        LevelCommands state = COMMANDS.get(level);
        if (state == null) return false;
        synchronized (state) {
            if (state.cellCounts.isEmpty()) return false;
            for (long cell : state.cellCounts.keySet()) {
                if (!island.cells.contains(cell)) return false;
            }
        }
        return true;
    }

    /** Same cell size as every level's regionizer grid (RegionScheduler starts it with DEFAULT_SHIFT). */
    private static final RegionGrid CELLS = new RegionGrid(RegionGrid.DEFAULT_SHIFT);

    private static long cellOf(long pos) {
        return CELLS.keyFor(BlockPos.getX(pos) >> 4, BlockPos.getZ(pos) >> 4);
    }

    /**
     * Main, inside the topology rebuild: joins every BFS island that holds a command-block cell
     * into one island. Island ids stay equal to list indices.
     */
    static ArrayList<RegionizedServer.Island> union(RegionizedServer rs, ServerLevel level,
                                                    ArrayList<RegionizedServer.Island> bfs) {
        LevelCommands state = COMMANDS.get(level);
        if (state == null) return bfs;
        LongOpenHashSet cells;
        synchronized (state) {
            // Island cell sets change in this rebuild: cached group checks are stale.
            state.version++;
            if (state.cellCounts.isEmpty()) return bfs;
            cells = new LongOpenHashSet(state.cellCounts.keySet());
        }
        ArrayList<Integer> marked = new ArrayList<>(4);
        for (int i = 0, n = bfs.size(); i < n; i++) {
            ArrayList<Region> members = bfs.get(i).members();
            for (int m = 0, mn = members.size(); m < mn; m++) {
                if (cells.contains(members.get(m).gridKey)) {
                    marked.add(i);
                    break;
                }
            }
        }
        lastGroupCells = cells.size();
        lastGroupComponents = marked.size();
        if (marked.size() < 2) return bfs;
        ArrayList<RegionizedServer.Island> out = new ArrayList<>(bfs.size() - marked.size() + 1);
        ArrayList<Region> joined = new ArrayList<>();
        long load = 0;
        int firstMarked = marked.getFirst();
        for (int i = 0, n = bfs.size(); i < n; i++) {
            RegionizedServer.Island island = bfs.get(i);
            if (marked.contains(i)) {
                joined.addAll(island.members());
                load += island.entityLoad();
                if (i != firstMarked) continue;
                // Placeholder; replaced once every member is collected.
                out.add(null);
                continue;
            }
            out.add(island);
        }
        int joinedIndex = out.indexOf(null);
        out.set(joinedIndex, new RegionizedServer.Island(joinedIndex, joined, load));
        for (int i = 0; i < out.size(); i++) {
            RegionizedServer.Island island = out.get(i);
            if (island.id() != i) out.set(i, new RegionizedServer.Island(i, island.members(), island.entityLoad()));
        }
        UNION_REBUILDS.incrementAndGet();
        UNIONED_COMPONENTS.addAndGet(marked.size());
        LOGGER.info("D11C COUPLE dim={} components={} cells={} regions={}",
                level.dimension().identifier(), marked.size(), cells.size(), joined.size());
        return out;
    }

    /** Main: a merge of the registry kept the survivor clock; {@code delta} = L(survivor) - L(absorbed). */
    static void noteMergeClock(long delta) {
        MERGE_CLOCK_EVENTS.incrementAndGet();
        if (delta != 0) MERGE_CLOCK_NONZERO.incrementAndGet();
        long abs = Math.abs(delta);
        MERGE_CLOCK_MAX_ABS.accumulateAndGet(abs, Math::max);
    }

    public static String diagnostics() {
        if (!ENABLED) return " coupling=false";
        return " coupling=true cellChanges=" + COMMAND_CELL_CHANGES.get()
                + " unionRebuilds=" + UNION_REBUILDS.get()
                + " unionedComponents=" + UNIONED_COMPONENTS.get()
                + " groupCells=" + lastGroupCells
                + " groupComponents=" + lastGroupComponents
                + " mergeClock=" + MERGE_CLOCK_EVENTS.get()
                + " mergeClockNonzero=" + MERGE_CLOCK_NONZERO.get()
                + " mergeClockMaxAbs=" + MERGE_CLOCK_MAX_ABS.get();
    }
}

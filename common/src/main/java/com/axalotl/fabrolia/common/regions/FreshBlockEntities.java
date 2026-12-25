package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Owner-routed {@code BlockEntity.onLoad()} queue for NeoForge and Fabric's Balm {@code OnLoadHandler}.
 *
 * <p>Because Fabrolia replaces {@code tickBlockEntities}, {@link #offer} routes fresh block entities to
 * the owning island's queue (or the level's global queue on Main for global chunks / non-async mode).
 * Each owner drains its queued snapshot at the head of its block-entity phase (islands before
 * {@link IslandBlockEntityTicks#tickIslandCells}, Main at the head of {@code tickBlockEntities}); entries
 * added mid-drain wait for the next tick. Retired islands move their queues to the orphan queue, topology
 * rebuilds carry entries to their new owners ({@link #carryAtRebuild}), and scheduler stop returns
 * remaining entries to the loader's own list ({@link #returnToLoader}).
 *
 * <p>Deliberate timing deviations: carried entries append behind existing entries in their new queue
 * (reordering {@code onLoad()} across queues), and non-overworld levels rebuild after tick publish so a
 * newly gained chunk loads on its next unit.
 */
public final class FreshBlockEntities {
    private FreshBlockEntities() {}

    /** How the loader (NeoForge, or Balm on Fabric) loads a block entity. */
    public interface Hook {
        /** Whether the loader calls {@code onLoad} on this kind of block entity at all. */
        boolean loads(BlockEntity blockEntity);

        /** Whether the loader skips it when its turn comes (NeoForge: removed meanwhile). */
        boolean skips(BlockEntity blockEntity);

        void onLoad(BlockEntity blockEntity);

        /** Main: empties the loader's own list of {@code level} and returns what it held. */
        List<BlockEntity> takeOwnList(ServerLevel level);

        /** Main: puts {@code blockEntities} on the loader's own list of {@code level}. */
        void addToOwnList(ServerLevel level, List<BlockEntity> blockEntities);
    }

    /** The loader's hook, or null where nothing has an {@code onLoad}. */
    private static volatile Hook hook;

    static final LongAdder QUEUED = new LongAdder();
    static final LongAdder LOADED = new LongAdder();
    static final LongAdder LOADED_ON_MAIN = new LongAdder();
    static final LongAdder MOVED = new LongAdder();
    static final LongAdder CARRIED = new LongAdder();
    static final LongAdder SKIPPED = new LongAdder();
    static final LongAdder ORPHANED = new LongAdder();

    /** At mod construction. */
    public static void install(Hook loader) {
        hook = loader;
    }

    /**
     * Any thread, in place of the loader's own list ({@code Level.addFreshBlockEntities}): true when
     * the block entities are queued here, false when the loader keeps them (no hook, not a server
     * level, or Fabrolia does not run this level).
     */
    public static boolean offer(Level level, Collection<? extends BlockEntity> blockEntities) {
        Hook loader = hook;
        if (loader == null || !(level instanceof ServerLevel serverLevel)) return false;
        RegionizedServer rs = RegionScheduler.forLevel(serverLevel);
        if (rs == null) return false;
        for (BlockEntity be : blockEntities) {
            if (!loader.loads(be)) continue;
            IslandRegistry.PIsland owner = owner(rs, be);
            if (owner != null) {
                enqueue(owner.freshBlockEntities, () -> owner.retired, rs.islandRegistry.orphanFreshBlockEntities, be);
            } else {
                rs.freshBlockEntities.add(be);
            }
            QUEUED.increment();
        }
        return true;
    }

    /** Region worker, the coordinator of {@code island}'s unit, at the head of its block-entity phase. */
    static void drainIsland(RegionizedServer rs, IslandRegistry.PIsland island) {
        Hook loader = hook;
        if (loader == null || island.freshBlockEntities.isEmpty()) return;
        drain(island.freshBlockEntities, loader::skips,
                be -> {
                    IslandRegistry.PIsland owner = owner(rs, be);
                    return owner == island ? null : queueOf(rs, owner);
                },
                be -> load(loader, be, false));
    }

    /**
     * Physical Main, at the head of {@code level}'s {@code tickBlockEntities}: the orphan and global
     * queues; with islands on their own clocks an entry whose chunk an island owns moves to it,
     * otherwise (islands tick inside Main's phases) Main loads every queue's entries. What the
     * loader's own list still holds from before the scheduler ran comes first.
     */
    public static void drainMain(Level level) {
        Hook loader = hook;
        if (loader == null || !(level instanceof ServerLevel serverLevel)) return;
        RegionizedServer rs = RegionScheduler.forLevel(serverLevel);
        if (rs == null) return;
        offer(serverLevel, loader.takeOwnList(serverLevel));
        Function<BlockEntity, Queue<BlockEntity>> elsewhere = be -> {
            IslandRegistry.PIsland owner = owner(rs, be);
            return owner == null ? null : queueOf(rs, owner);
        };
        Predicate<BlockEntity> skips = loader::skips;
        Consumer<BlockEntity> loadOnMain = be -> load(loader, be, true);
        Queue<BlockEntity> orphans = rs.islandRegistry.orphanFreshBlockEntities;
        if (!orphans.isEmpty()) drain(orphans, skips, elsewhere, loadOnMain);
        if (!rs.freshBlockEntities.isEmpty()) drain(rs.freshBlockEntities, skips, elsewhere, loadOnMain);
        if (!rs.asyncActive) {
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                if (!island.freshBlockEntities.isEmpty()) {
                    drain(island.freshBlockEntities, skips, be -> null, loadOnMain);
                }
            }
        }
    }

    /**
     * Physical Main, in the topology rebuild with islands on their own clocks, every island of the
     * level quiesced, after the fresh cell ownership committed ({@code rebuildIslandsBody}): every
     * queued entry goes to the queue of its chunk's owner under that topology. The orphans first,
     * then the global queue, then each island's queue.
     */
    static void carryAtRebuild(RegionizedServer rs) {
        if (hook == null) return;
        Function<BlockEntity, Queue<BlockEntity>> current = be -> queueOf(rs, owner(rs, be));
        long carried = 0;
        Queue<BlockEntity> orphans = rs.islandRegistry.orphanFreshBlockEntities;
        if (!orphans.isEmpty()) carried += carry(orphans, current);
        if (!rs.freshBlockEntities.isEmpty()) carried += carry(rs.freshBlockEntities, current);
        for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
            if (!island.freshBlockEntities.isEmpty()) carried += carry(island.freshBlockEntities, current);
        }
        if (carried > 0) CARRIED.add(carried);
    }

    /** Physical Main, in the rebuild that retires {@code island}: its queue goes to the orphans. */
    static void retire(IslandRegistry.PIsland island, Queue<BlockEntity> orphans) {
        ORPHANED.add(moveAll(island.freshBlockEntities, orphans));
    }

    /**
     * Physical Main, at the end of the scheduler's stop: every worker is gone, and {@link #offer}
     * already declines. What is still queued goes back to the loader's own list, which the loader's
     * {@code tickBlockEntities} loads from the next tick on.
     */
    static void returnToLoader(RegionizedServer rs) {
        Hook loader = hook;
        if (loader == null) return;
        List<BlockEntity> queued = new ArrayList<>();
        moveAll(rs.islandRegistry.orphanFreshBlockEntities, queued);
        moveAll(rs.freshBlockEntities, queued);
        for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
            moveAll(island.freshBlockEntities, queued);
        }
        if (!queued.isEmpty()) loader.addToOwnList(rs.level, queued);
    }

    private static IslandRegistry.PIsland owner(RegionizedServer rs, BlockEntity be) {
        if (!rs.asyncActive) return null;
        BlockPos pos = be.getBlockPos();
        return rs.islandOwnerOfChunk(ChunkPos.pack(pos));
    }

    private static Queue<BlockEntity> queueOf(RegionizedServer rs, IslandRegistry.PIsland owner) {
        return owner == null ? rs.freshBlockEntities : owner.freshBlockEntities;
    }

    private static void load(Hook loader, BlockEntity be, boolean onMain) {
        // A failure in a mod's onLoad propagates, as from the loader's tickBlockEntities (fail-stop).
        loader.onLoad(be);
        LOADED.increment();
        if (onMain) LOADED_ON_MAIN.increment();
    }

    /**
     * Appends {@code item} to an island's queue; when the island retired meanwhile, moves the queue
     * to the orphans (the rebuild that retired it may have moved it before this append).
     */
    static <T> void enqueue(Queue<T> target, BooleanSupplier targetRetired, Queue<T> orphans, T item) {
        target.add(item);
        if (targetRetired.getAsBoolean()) {
            ORPHANED.add(moveAll(target, orphans));
        }
    }

    static <T> int moveAll(Queue<T> from, Collection<T> to) {
        int n = 0;
        T item;
        while ((item = from.poll()) != null) {
            to.add(item);
            n++;
        }
        return n;
    }

    /**
     * Drains the entries queued in {@code queue} when the drain starts, in queue order: a gone entry
     * is dropped, an entry for which {@code elsewhere} names a queue moves there, the rest are loaded.
     */
    static <T> void drain(Queue<T> queue, Predicate<T> gone, Function<T, Queue<T>> elsewhere, Consumer<T> load) {
        int n = queue.size();
        for (int i = 0; i < n; i++) {
            T item = queue.poll();
            if (item == null) return;
            if (gone.test(item)) {
                SKIPPED.increment();
                continue;
            }
            Queue<T> other = elsewhere.apply(item);
            if (other != null && other != queue) {
                other.add(item);
                MOVED.increment();
                continue;
            }
            load.accept(item);
        }
    }

    /**
     * Sends each entry queued in {@code queue} when the carry starts to the queue {@code target}
     * names for it, in queue order. An entry whose target is {@code queue} is appended again, so the
     * entries that stay keep their order; nothing is loaded or dropped. Returns how many changed queue.
     */
    static <T> int carry(Queue<T> queue, Function<T, Queue<T>> target) {
        int n = queue.size();
        int moved = 0;
        for (int i = 0; i < n; i++) {
            T item = queue.poll();
            if (item == null) break;
            Queue<T> to = target.apply(item);
            to.add(item);
            if (to != queue) moved++;
        }
        return moved;
    }

    static String diagnostics() {
        long pending = 0;
        try {
            pending = pending(RegionScheduler.publishedLevels());
        } catch (RuntimeException e) {
            pending = -1;
        }
        return " freshBeQueued=" + QUEUED.sum()
                + " freshBePending=" + pending
                + " freshBeLoaded=" + LOADED.sum()
                + " freshBeLoadedMain=" + LOADED_ON_MAIN.sum()
                + " freshBeMoved=" + MOVED.sum()
                + " freshBeCarried=" + CARRIED.sum()
                + " freshBeSkipped=" + SKIPPED.sum()
                + " freshBeOrphaned=" + ORPHANED.sum();
    }

    /** Entries still queued for the levels Fabrolia runs (diagnostics; walks the queues). */
    static long pending(Iterable<RegionizedServer> levels) {
        long n = 0;
        for (RegionizedServer rs : levels) {
            n += rs.freshBlockEntities.size() + rs.islandRegistry.orphanFreshBlockEntities.size();
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) n += island.freshBlockEntities.size();
        }
        return n;
    }

    /** {@link ConcurrentLinkedQueue} factory for the owner fields. */
    static <T> ConcurrentLinkedQueue<T> newQueue() {
        return new ConcurrentLinkedQueue<>();
    }
}

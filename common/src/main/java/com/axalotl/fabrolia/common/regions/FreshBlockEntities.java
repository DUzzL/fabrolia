package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.Collection;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * FIX11 26.4 (owner question 8): NeoForge's {@code BlockEntity.onLoad()}, run by the owner of the
 * block entity.
 *
 * <p>NeoForge collects every block entity a chunk adds ({@code LevelChunk.addAndRegisterBlockEntity}
 * when one is placed, {@code registerAllBlockEntitiesAfterLevelLoad} when a chunk loads) in
 * {@code Level.freshBlockEntities}, and calls {@code onLoad()} on each at the head of the level's next
 * {@code tickBlockEntities}, then clears the list. One added while the level ticks its block entities
 * waits in {@code pendingFreshBlockEntities} for the next tick. Fabrolia replaces
 * {@code tickBlockEntities} ({@code LevelMixin}), so before this class {@code onLoad()} never ran,
 * and island workers appended to NeoForge's plain list, which nothing cleared.
 *
 * <p>Here NeoForge's {@code addFreshBlockEntities} hands each block entity to the queue of the owner
 * of its chunk at that moment (NeoForge's {@code LevelFreshBlockEntitiesMixin}): the island that owns
 * the chunk, or the level's global queue (Main) for a chunk of the global lane, and every one to the
 * global queue while islands run without their own clocks. The owner drains its queue at the head of
 * its block-entity phase: an island unit before its cell pass ({@link IslandBlockEntityTicks#tickIslandCells}),
 * Main at the head of the level's {@code tickBlockEntities} ({@code LevelMixin}). That is the point
 * NeoForge uses, on the thread that ticks that block entity. A drain takes the entries queued when it
 * starts, so an entry queued during the drain or the block-entity phase waits for the next one, as in
 * NeoForge's pending list. The queue of a retired island moves to its registry's orphan queue. A
 * topology rebuild (Main, level tick head, islands quiesced) carries every queued entry to the owner
 * that the fresh topology gives its chunk ({@link #carryAtRebuild}). The typical case is a chunk
 * loaded from disk while no island owned its cell (at startup, before islands run, or a cell the
 * rebuild adds to an island). For the overworld that rebuild runs before Main publishes the tick to
 * the islands, so the owner's unit of that tick loads the entry, as NeoForge does at that tick's
 * head. Without the carry the entry waited in the global queue until Main's block-entity phase moved
 * it, after the island's block-entity phase of that tick: one island tick later than NeoForge.
 * An entry whose chunk changed owner otherwise (between two rebuilds) moves at the next drain.
 * NeoForge's own check applies: no {@code onLoad()} for a block entity that was removed or has no
 * level.
 *
 * <p>Deviations left: a carried entry goes behind the entries already in its new queue, so the
 * {@code onLoad()} order of one tick can differ from NeoForge's for block entities that waited in
 * different queues. A level that ticks after the overworld rebuilds after the publish, so one of its
 * islands may already have run that tick's unit; a chunk such an island gains then loads (and ticks)
 * its block entities from its next unit.
 *
 * <p>Fabric has no {@code onLoad()}: no hook is installed, {@link #offer} declines, the queues stay empty.
 */
public final class FreshBlockEntities {
    private FreshBlockEntities() {}

    /** The loader's {@code onLoad()} call (NeoForge), or null. */
    private static volatile Consumer<BlockEntity> onLoad;

    static final LongAdder QUEUED = new LongAdder();
    static final LongAdder LOADED = new LongAdder();
    static final LongAdder LOADED_ON_MAIN = new LongAdder();
    static final LongAdder MOVED = new LongAdder();
    static final LongAdder CARRIED = new LongAdder();
    static final LongAdder SKIPPED = new LongAdder();
    static final LongAdder ORPHANED = new LongAdder();

    /** NeoForge, at mod construction: the call that loads one block entity. */
    public static void install(Consumer<BlockEntity> hook) {
        onLoad = hook;
    }

    /**
     * Any thread, NeoForge's {@code Level.addFreshBlockEntities}: true when the block entities are
     * queued here (NeoForge's own lists are not touched), false when NeoForge keeps them (no hook,
     * not a server level, or Fabrolia does not run this level).
     */
    public static boolean offer(Level level, Collection<? extends BlockEntity> blockEntities) {
        if (onLoad == null || !(level instanceof ServerLevel serverLevel)) return false;
        RegionizedServer rs = RegionScheduler.forLevel(serverLevel);
        if (rs == null) return false;
        for (BlockEntity be : blockEntities) {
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
        Consumer<BlockEntity> hook = onLoad;
        if (hook == null || island.freshBlockEntities.isEmpty()) return;
        drain(island.freshBlockEntities, FreshBlockEntities::gone,
                be -> {
                    IslandRegistry.PIsland owner = owner(rs, be);
                    return owner == island ? null : queueOf(rs, owner);
                },
                be -> load(hook, be, false));
    }

    /**
     * Physical Main, at the head of {@code level}'s {@code tickBlockEntities}: the orphan and global
     * queues; with islands on their own clocks an entry whose chunk an island owns moves to it,
     * otherwise (islands tick inside Main's phases) Main loads every queue's entries.
     */
    public static void drainMain(Level level) {
        Consumer<BlockEntity> hook = onLoad;
        if (hook == null || !(level instanceof ServerLevel serverLevel)) return;
        RegionizedServer rs = RegionScheduler.forLevel(serverLevel);
        if (rs == null) return;
        Function<BlockEntity, Queue<BlockEntity>> elsewhere = be -> {
            IslandRegistry.PIsland owner = owner(rs, be);
            return owner == null ? null : queueOf(rs, owner);
        };
        Consumer<BlockEntity> loadOnMain = be -> load(hook, be, true);
        Queue<BlockEntity> orphans = rs.islandRegistry.orphanFreshBlockEntities;
        if (!orphans.isEmpty()) drain(orphans, FreshBlockEntities::gone, elsewhere, loadOnMain);
        if (!rs.freshBlockEntities.isEmpty()) drain(rs.freshBlockEntities, FreshBlockEntities::gone, elsewhere, loadOnMain);
        if (!rs.asyncActive) {
            for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                if (!island.freshBlockEntities.isEmpty()) {
                    drain(island.freshBlockEntities, FreshBlockEntities::gone, be -> null, loadOnMain);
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
        if (onLoad == null) return;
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

    private static IslandRegistry.PIsland owner(RegionizedServer rs, BlockEntity be) {
        if (!rs.asyncActive) return null;
        BlockPos pos = be.getBlockPos();
        return rs.islandOwnerOfChunk(ChunkPos.pack(pos));
    }

    private static Queue<BlockEntity> queueOf(RegionizedServer rs, IslandRegistry.PIsland owner) {
        return owner == null ? rs.freshBlockEntities : owner.freshBlockEntities;
    }

    private static boolean gone(BlockEntity be) {
        return be.isRemoved() || !be.hasLevel();
    }

    private static void load(Consumer<BlockEntity> hook, BlockEntity be, boolean onMain) {
        // A failure in a mod's onLoad propagates, as from NeoForge's tickBlockEntities (fail-stop).
        hook.accept(be);
        LOADED.increment();
        if (onMain) LOADED_ON_MAIN.increment();
    }

    // ---- the queue rules, free of Minecraft types (executed by FreshBlockEntitiesTest) ----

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

    static <T> int moveAll(Queue<T> from, Queue<T> to) {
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

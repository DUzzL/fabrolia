package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/**
 * Island-partitioned block events.
 *
 * <p>Main's block-event slot drains GLOBAL-domain events and stashes island-owned events to their
 * island; each unit drains its stash before its entity phase (preserving vanilla's
 * scheduled -> events -> entities -> BEs order). Posts during a unit's scheduled/event window join
 * its capture for same-tick draining; posts from the unit tail or claim-owned Main mutations join
 * the next-unit stash. The chunk tickable gate is memoized per chunk per pass for whole-phase coherence.
 */
public final class IslandBlockEvents {

    private IslandBlockEvents() {}

    /** While a unit's scheduled/event window runs on this thread, its own-island posts join its capture
     *  (same-tick recursion) instead of the shared set, preventing concurrent posts from running a tick early. */
    static final ThreadLocal<Boolean> CAPTURING = ThreadLocal.withInitial(() -> false);
    /** Island capturing on this thread; only posts for its own positions bypass the shared set. */
    static final ThreadLocal<IslandRegistry.PIsland> CAPTURING_ISLAND = new ThreadLocal<>();
    /** Island whose routed command body runs on this thread (Main) while its coordinator is parked;
     *  its own-position posts join the open capture or next-unit stash instead of arriving one unit late. */
    private static final ThreadLocal<IslandRegistry.PIsland> ROUTED_OWNER = new ThreadLocal<>();

    static IslandRegistry.PIsland routedOwner() {
        return ROUTED_OWNER.get();
    }

    static IslandRegistry.PIsland enterRoutedBody(IslandRegistry.PIsland owner) {
        IslandRegistry.PIsland previous = ROUTED_OWNER.get();
        if (owner == null) ROUTED_OWNER.remove();
        else ROUTED_OWNER.set(owner);
        return previous;
    }

    static void exitRoutedBody(IslandRegistry.PIsland previous) {
        if (previous == null) ROUTED_OWNER.remove();
        else ROUTED_OWNER.set(previous);
    }

    /** Admitted identity stays in the pending set across transfers, stashes and capture until single-event dequeue. */
    public static boolean enqueue(ServerLevel level, BlockEventData ev) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            if (!acc.fabrolia$pendingBlockEventIdentities().add(ev)) return false;
            if (!captureLocalEntered(level, ev)) acc.fabrolia$blockEvents().add(ev);
            return true;
        }
    }

    /** Caller holds the level block-event lock; never runs callbacks. */
    private static boolean captureLocalEntered(ServerLevel level, BlockEventData ev) {
        Thread t = Thread.currentThread();
        RegionizedServer rs = RegionScheduler.forLevel(level);
        IslandRegistry.PIsland routedOwner = ROUTED_OWNER.get();
        if (routedOwner != null) {
            if (routedOwner.retired) return false;
            if (rs != null && ownerIsland(rs, ev) == routedOwner) {
                if (routedOwner.unitCaptureOpen) {
                    routedOwner.captureUnitBlockEvent(ev);
                } else {
                    routedOwner.stashNextUnitEvent(ev);
                }
                return true;
            }
        }
        if (rs != null && rs.captureTopologyBlockEvent(ev)) return true;
        IslandRegistry.PIsland ctx = null;
        if (CAPTURING.get()) {
            ctx = CAPTURING_ISLAND.get();
        } else if (t instanceof RegionWorkerThread w) {
            EpochDomain d = w.currentRegion != null && w.currentRegion.domain != null
                    ? w.currentRegion.domain : w.currentDomain;
            ctx = d != null ? d.owner : null;
        }
        if (ctx == null && rs != null && rs.asyncActive) {
            IslandRegistry.PIsland target = ownerIsland(rs, ev);
            // Claim-owned Main writes append to the island FIFO directly so Main's later partition
            // cannot delay or reorder them ahead of older next-unit posts.
            if (target != null && (rs.currentThreadHoldsAllClaims()
                    || IslandCommands.mainHolds(target) || IslandCommands.mainFenceOwns(target))) {
                ctx = target;
            }
        }
        if (ctx == null || ctx.retired) return false;
        // Partition by target position: cross-island posts go through the shared set to the true owner.
        IslandRegistry.PIsland target = rs == null ? null : ownerIsland(rs, ev);
        if (target == ctx) {
            // A capture opened by another thread: Main is running a routed body for this parked unit, and
            // vanilla runs such an event in the same tick.
            if (CAPTURING.get() || ctx.unitCaptureOpen) {
                ctx.captureUnitBlockEvent(ev);
            } else {
                ctx.stashNextUnitEvent(ev);
            }
            return true;
        }
        if (target != null && CopperIslandClaims.ownsExtra(target, ctx)) {
            target.stashNextUnitEvent(ev);
            return true;
        }
        return false;
    }

    public static void beginUnitCapture(IslandRegistry.PIsland island) {
        CAPTURING.set(Boolean.TRUE);
        CAPTURING_ISLAND.set(island);
        if (island != null) island.unitCaptureOpen = true;
    }

    /** A late scheduled HOLD leaves this head behind the previous unit's tail, not in Main's prefix. */
    public static void endUnitCapture(ServerLevel level) {
        IslandRegistry.PIsland island = CAPTURING_ISLAND.get();
        CAPTURING.set(Boolean.FALSE);
        CAPTURING_ISLAND.remove();
        if (island == null) return;
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            island.unitCaptureOpen = false;
            var held = island.takeHeldBlockEvents();
            if (held != null) restorePending(RegionScheduler.forLevel(level), held);
        }
    }

    public static BlockEventData pollShared(ServerLevel level) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            if (acc.fabrolia$blockEvents().isEmpty()) return null;
            BlockEventData ev = acc.fabrolia$blockEvents().removeFirst();
            acc.fabrolia$pendingBlockEventIdentities().remove(ev);
            return ev;
        }
    }

    public static boolean requeueShared(ServerLevel level, Collection<? extends BlockEventData> events) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        boolean changed = false;
        synchronized (acc.fabrolia$blockEventLock()) {
            for (BlockEventData ev : events) {
                if (acc.fabrolia$pendingBlockEventIdentities().add(ev)) {
                    changed |= acc.fabrolia$blockEvents().add(ev);
                }
            }
        }
        return changed;
    }

    /** At a HOLD or a rebuild, transfer each owner's prefix in admission order, not source-queue order. */
    static void restorePending(RegionizedServer rs, List<IslandRegistry.PIsland.StampedEvent> events) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) rs.level;
        synchronized (acc.fabrolia$blockEventLock()) {
            var pending = acc.fabrolia$pendingBlockEventIdentities();
            var shared = acc.fabrolia$blockEvents();
            // An equal repost is not the cancelled admission.
            var carried = new IdentityHashMap<BlockEventData, IslandRegistry.PIsland.StampedEvent>(events.size());
            for (var stamp : events) carried.put(stamp.ev(), stamp);
            var through = new IdentityHashMap<IslandRegistry.PIsland, BlockEventData>();
            for (var event : pending) {
                if (carried.containsKey(event)) {
                    through.put(rs.asyncActive ? rs.islandOwnerOfChunk(ChunkPos.pack(event.pos())) : null, event);
                }
            }
            if (through.isEmpty()) return;
            // A retiring island's events can precede entries already in Main's queue.
            var global = through.containsKey(null) ? new ArrayList<BlockEventData>() : null;
            for (var event : pending) {
                var stamp = carried.get(event);
                if (stamp == null && !shared.contains(event)) continue;
                var owner = rs.asyncActive ? rs.islandOwnerOfChunk(ChunkPos.pack(event.pos())) : null;
                var tail = through.get(owner);
                if (owner == null || tail == null) {
                    if (global != null) global.add(event);
                    continue;
                }
                if (stamp == null) {
                    shared.remove(event);
                    owner.stashBlockEvent(event, rs.level.getGameTime());
                } else {
                    owner.stashStamped(stamp);
                }
                if (event == tail) {
                    through.remove(owner);
                    if (through.isEmpty()) break;
                }
            }
            if (global != null) {
                shared.clear();
                shared.addAll(global);
            }
        }
    }

    public static boolean clearBlockEvents(ServerLevel level, Predicate<BlockEventData> filter) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            boolean changed = acc.fabrolia$pendingBlockEventIdentities().removeIf(filter);
            changed |= acc.fabrolia$blockEvents().removeIf(filter);
            if (rs != null) {
                for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                    changed |= island.clearBlockEvents(filter);
                }
            }
            return changed;
        }
    }

    /** Main thread, vanilla block-event slot. Returns {@code false} when async is off so caller runs vanilla. */
    public static boolean runPartitioned(ServerLevel level) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) return false;
        RegionScheduler.runSuccessBodyIfHealthy(() -> runPartitionedEntered(level, rs));
        return true;
    }

    private static void runPartitionedEntered(ServerLevel level, RegionizedServer rs) {
        if (OrderIds.ENABLED) {
            runPartitionedBatched(level, rs);
        } else {
            runPartitionedPerEvent(level, rs);
        }
    }

    private static void runPartitionedPerEvent(ServerLevel level, RegionizedServer rs) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        Object lock = acc.fabrolia$blockEventLock();
        ObjectLinkedOpenHashSet<BlockEventData> set = acc.fabrolia$blockEvents();
        ArrayList<BlockEventData> resched = new ArrayList<>();
        while (true) {
            BlockEventData ev;
            IslandRegistry.PIsland owner;
            synchronized (lock) {
                if (set.isEmpty()) break;
                ev = set.removeFirst();
                owner = ownerIsland(rs, ev);
                if (owner != null) {
                    owner.stashBlockEvent(ev, level.getGameTime());
                } else {
                    acc.fabrolia$pendingBlockEventIdentities().remove(ev);
                }
            }
            if (owner != null) continue;
            if (level.shouldTickBlocksAt(ev.pos())) {
                if (level.doBlockEvent(ev)) broadcast(level, ev);
            } else {
                resched.add(ev);
            }
        }
        requeueShared(level, resched);
    }

    private static void runPartitionedBatched(ServerLevel level, RegionizedServer rs) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        Object lock = acc.fabrolia$blockEventLock();
        ObjectLinkedOpenHashSet<BlockEventData> set = acc.fabrolia$blockEvents();
        ArrayList<BlockEventData> resched = new ArrayList<>();
        while (true) {
            BlockEventData ev;
            synchronized (lock) {
                // Move all queued island events under one lock hold so a concurrent unit takes all or none.
                var it = set.iterator();
                while (it.hasNext()) {
                    BlockEventData queued = it.next();
                    IslandRegistry.PIsland owner = ownerIsland(rs, queued);
                    if (owner != null) {
                        it.remove();
                        owner.stashBlockEvent(queued, level.getGameTime());
                    }
                }
                if (set.isEmpty()) break;
                ev = set.removeFirst();
                acc.fabrolia$pendingBlockEventIdentities().remove(ev);
            }
            if (level.shouldTickBlocksAt(ev.pos())) {
                if (level.doBlockEvent(ev)) broadcast(level, ev);
            } else {
                resched.add(ev);
            }
        }
        requeueShared(level, resched);
    }

    static final LongAdder PUBLISH_HANDOFFS = new LongAdder();
    static final LongAdder PUBLISH_LEFT = new LongAdder();

    /**
     * Physical Main, at {@link MainClock#publish} before islands may start {@code tick}: hands queued
     * island events to idle islands that completed {@code tick - 1}, so a unit starting at publish does
     * not miss Main-queued events until Main's later {@code runBlockEvents}.
     */
    static void handOffAtPublish(MinecraftServer server, long tick) {
        for (ServerLevel level : server.getAllLevels()) {
            RegionizedServer rs = RegionScheduler.forLevel(level);
            if (rs == null || !rs.asyncActive) continue;
            BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
            synchronized (acc.fabrolia$blockEventLock()) {
                ObjectLinkedOpenHashSet<BlockEventData> set = acc.fabrolia$blockEvents();
                if (set.isEmpty()) continue;
                var it = set.iterator();
                while (it.hasNext()) {
                    BlockEventData queued = it.next();
                    IslandRegistry.PIsland owner = ownerIsland(rs, queued);
                    if (owner == null) continue;
                    if (owner.retired || owner.logicalTick != tick - 1 || owner.unitClaim.get()) {
                        PUBLISH_LEFT.increment();
                        continue;
                    }
                    it.remove();
                    owner.stashBlockEvent(queued, level.getGameTime());
                    PUBLISH_HANDOFFS.increment();
                }
            }
        }
    }

    static void runIslandEvents(RegionizedServer rs, IslandRegistry.PIsland island, EpochDomain d) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> runIslandEventsEntered(rs, island, d));
    }

    private static void runIslandEventsEntered(RegionizedServer rs, IslandRegistry.PIsland island, EpochDomain d) {
        ServerLevel level = rs.level;
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            island.prepareUnitBlockEvents();
        }
        Long2ByteOpenHashMap tickable = new Long2ByteOpenHashMap(16);
        ArrayList<BlockEventData> resched = new ArrayList<>();
        while (true) {
            BlockEventData ev;
            synchronized (acc.fabrolia$blockEventLock()) {
                ev = island.pollUnitBlockEvent();
                if (ev == null) break;
                acc.fabrolia$pendingBlockEventIdentities().remove(ev);
            }
            long chunkKey = ChunkPos.pack(ev.pos());
            byte gate = tickable.get(chunkKey);
            if (gate == 0) {
                gate = level.shouldTickBlocksAt(ev.pos()) ? (byte) 1 : (byte) 2;
                tickable.put(chunkKey, gate);
            }
            if (gate == 1) {
                boolean shouldBroadcast = level.doBlockEvent(ev);
                if (shouldBroadcast) broadcast(level, ev);
            } else {
                resched.add(ev);
            }
        }
        if (!resched.isEmpty()) {
            long retryGen = island.genForNextUnit(d.unitGameTime);
            for (int i = 0; i < resched.size(); i++) {
                BlockEventData ev = resched.get(i);
                synchronized (acc.fabrolia$blockEventLock()) {
                    if (acc.fabrolia$pendingBlockEventIdentities().add(ev)) {
                        island.restashBlockEvent(ev, retryGen);
                    }
                }
            }
        }
    }

    private static IslandRegistry.PIsland ownerIsland(RegionizedServer rs, BlockEventData ev) {
        Region r = regionFor(rs, ev);
        EpochDomain d = r != null ? r.domain : null;
        return d != null ? d.owner : null;
    }

    private static Region regionFor(RegionizedServer rs, BlockEventData ev) {
        ThreadedRegionizer reg = rs.regionizer();
        return reg.peekByGridKey(reg.grid.keyFor(ev.pos().getX() >> 4, ev.pos().getZ() >> 4));
    }

    private static void broadcast(ServerLevel level, BlockEventData ev) {
        level.getServer().getPlayerList().broadcast(null,
                ev.pos().getX(), ev.pos().getY(), ev.pos().getZ(), 64.0,
                level.dimension(),
                new ClientboundBlockEventPacket(ev.pos(), ev.block(), ev.paramA(), ev.paramB()));
    }
}

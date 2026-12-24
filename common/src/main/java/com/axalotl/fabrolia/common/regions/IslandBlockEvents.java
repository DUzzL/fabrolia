package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.function.Predicate;

/**
 * A2 increment 3 — island-partitioned block events (docs/ASYNC-ISLANDS.md).
 *
 * <p>Vanilla runs ONE queue in its block-event slot: drain in insertion order,
 * gate each event on {@code shouldTickBlocksAt}, execute + broadcast, keep
 * non-tickable events for next tick, and keep draining until empty so events
 * posted by events run the same tick. With async islands, the slot's main
 * drain handles only GLOBAL-domain events; events owned by an island are
 * stashed onto it (in queue order) and processed by its unit coordinator
 * BEFORE its entity phase — the vanilla island-relative order
 * ([scheduled → events → entities → BEs]) holds because only the island's own
 * state can observe the difference (separation invariant). Events posted
 * DURING a unit's scheduled/event window stay in its ordered capture. Other
 * posts from the unit tail or claim-owned Main mutations join the next
 * island drain in posting order; other posts retain the shared partition.
 *
 * <p>The chunk gate is memoized per chunk per pass (same rationale as the BE
 * slices: main's pump mutates tickets concurrently; one coherent gate read
 * per chunk restores vanilla's whole-phase coherence).
 */
public final class IslandBlockEvents {

    private IslandBlockEvents() {}

    /** Unit-local capture (2026-07-16 generation fix): while a unit's
     *  scheduled+event segments run on the coordinator, its OWN posts land
     *  here (same-drain recursion = vanilla drain-until-empty) instead of
     *  the shared set — the old mid-drain shared-set re-extraction also
     *  swallowed events posted CONCURRENTLY by other contexts, executing
     *  them up to a tick early (production: two piston banks collapsed
     *  into one apparent motion → geometric portal miss). Posts from other
     *  threads/segments take the vanilla shared-set path → next partition. */
    static final ThreadLocal<Boolean> CAPTURING = ThreadLocal.withInitial(() -> false);
    /** The island whose unit is capturing on this thread — ownership gate:
     *  vanilla partitions BY POSITION, so only posts for THIS island's own
     *  positions may join its drain (a seam machine's cross-island posts
     *  must take the shared set → partition → the true owner's stash). */
    static final ThreadLocal<IslandRegistry.PIsland> CAPTURING_ISLAND = new ThreadLocal<>();
    /** FIX11 d12: the island a routed command body belongs to, bound on the thread that runs
     *  the body (Main) for exactly the body. The island's coordinator is parked for the body,
     *  so in vanilla terms the body runs at the island's current phase: its posts for the
     *  island's own positions join the open unit capture (same-tick drain, as an inline body's
     *  posts do), or the next-unit stash once the capture is closed (vanilla: a post after
     *  runBlockEvents runs in the next tick). Before d12 they took the shared set and reached
     *  the island one unit late (a command block's {@code execute ... run setblock} drove a
     *  piston one tick late). Other positions keep the shared-set path. */
    private static final ThreadLocal<IslandRegistry.PIsland> ROUTED_OWNER = new ThreadLocal<>();

    /** Binds {@code owner} as the routed body's island; returns the previous binding. */
    static IslandRegistry.PIsland enterRoutedBody(IslandRegistry.PIsland owner) {
        IslandRegistry.PIsland previous = ROUTED_OWNER.get();
        if (owner == null) ROUTED_OWNER.remove();
        else ROUTED_OWNER.set(owner);
        return previous;
    }

    /** Restores the binding {@link #enterRoutedBody} returned. */
    static void exitRoutedBody(IslandRegistry.PIsland previous) {
        if (previous == null) ROUTED_OWNER.remove();
        else ROUTED_OWNER.set(previous);
    }

    /** Vanilla's pending identity remains admitted across queue transfers,
     * island stashes and capture, until its single-event dequeue. Keeping
     * identities merely in a detached wave allowed A to repost still-pending B. */
    public static boolean enqueue(ServerLevel level, BlockEventData ev) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            return CrowdPhase.exclusiveValue(() -> enqueueEntered(level, ev));
        }
        return enqueueEntered(level, ev);
    }

    private static boolean enqueueEntered(ServerLevel level, BlockEventData ev) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            if (!acc.fabrolia$pendingBlockEventIdentities().add(ev)) return false;
            if (!captureLocalEntered(level, ev)) acc.fabrolia$blockEvents().add(ev);
            return true;
        }
    }

    /** The level lock is held; queue transfer never executes a callback. */
    private static boolean captureLocalEntered(ServerLevel level, BlockEventData ev) {
        Thread t = Thread.currentThread();
        RegionizedServer rs = RegionScheduler.forLevel(level);
        // FIX11 d12: a routed body's island (see ROUTED_OWNER) comes first for its own
        // positions, whichever thread runs the body. Its coordinator is parked for the body,
        // so the post joins the open unit capture, or the next-unit stash once it is closed.
        // A routed body's post for another island's position takes the rules below, as any
        // other post of the running thread does.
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
            // A Main mutation under the target's claim is serialized with
            // its unit work, including the preceding entity/BE tail. Append
            // to that same FIFO now: a trip through Main's later partition
            // both delays the event and puts it ahead of older next-unit posts
            // in prepareUnitBlockEvents. Lever starts can then reverse a
            // piston's extend/retract order and leave moved observers detached.
            if (target != null && (rs.currentThreadHoldsAllClaims()
                    || IslandCommands.mainHolds(target) || IslandCommands.mainFenceOwns(target))) {
                ctx = target;
            }
        }
        if (ctx == null || ctx.retired) {
            return false; // no owned island context: shared set → partition → stamp
        }
        // POSITION ownership (vanilla partition semantics): only this
        // island's own positions may bypass the shared set. Cross-island
        // posts (seam machines) go through main's partition to the true
        // owner — routing by posting-thread context sent a caravan's
        // seam events to the wrong island's queue (train stall).
        IslandRegistry.PIsland target = rs == null ? null : ownerIsland(rs, ev);
        if (target == ctx) {
            // The entity window starts after endUnitCapture. Its posts use the
            // next-unit stash on either carrier, just like the serial entity pass.
            if (CAPTURING.get()) {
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

    /** End capture; any leftovers (unit aborted before its event segment)
     *  flush to the shared set so a reused coordinator thread can never
     *  leak one island's events into another island's drain. */
    public static void endUnitCapture(ServerLevel level) {
        IslandRegistry.PIsland island = CAPTURING_ISLAND.get();
        CAPTURING.set(Boolean.FALSE);
        CAPTURING_ISLAND.remove();
        if (island == null) return;
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            // FIX11 d12: closed under the lock a routed body's enqueue reads it under, so no
            // routed post can join the capture after its leftovers were taken.
            island.unitCaptureOpen = false;
            ArrayList<BlockEventData> leftovers = island.takeCapturedBlockEvents();
            if (leftovers != null) {
                for (BlockEventData ev : leftovers) {
                    if (acc.fabrolia$pendingBlockEventIdentities().contains(ev)) {
                        acc.fabrolia$blockEvents().add(ev);
                    }
                }
            }
        }
    }

    /** Native single-event dequeue, also used by the synchronous fallback. */
    public static BlockEventData pollShared(ServerLevel level) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            if (acc.fabrolia$blockEvents().isEmpty()) return null;
            BlockEventData ev = acc.fabrolia$blockEvents().removeFirst();
            acc.fabrolia$pendingBlockEventIdentities().remove(ev);
            return ev;
        }
    }

    /** Non-tickable events are newly admitted only at the native retry slot. */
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

    /** A topology transfer retains the existing admission; an event cancelled
     * while it was being carried must never be resurrected by its new owner. */
    public static void carryPendingEvent(ServerLevel level, IslandRegistry.PIsland owner,
                                         IslandRegistry.PIsland.StampedEvent event) {
        BlockEventQueueAccess acc = (BlockEventQueueAccess) level;
        synchronized (acc.fabrolia$blockEventLock()) {
            // blockEvent constructs a fresh record for every post. Equality
            // dedups pending posts; object identity distinguishes a cancelled
            // admission from an equal event newly posted during this carry.
            if (acc.fabrolia$pendingBlockEventIdentities().get(event.ev()) != event.ev()) return;
            if (owner == null) acc.fabrolia$blockEvents().add(event.ev());
            else owner.stashStamped(event);
        }
    }

    /** Cancel the unconsumed suffix in every queue category. A dequeued event
     * is already executing, exactly as in vanilla; callbacks hold no queue lock. */
    public static boolean clearBlockEvents(ServerLevel level, Predicate<BlockEventData> filter) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            return CrowdPhase.exclusiveValue(() -> clearBlockEventsEntered(level, filter));
        }
        return clearBlockEventsEntered(level, filter);
    }

    private static boolean clearBlockEventsEntered(ServerLevel level, Predicate<BlockEventData> filter) {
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

    /**
     * Main thread, the vanilla block-event slot. @return true — handled
     * (global events processed, island events stashed to their units);
     * false — async off, caller runs the vanilla body.
     */
    public static boolean runPartitioned(ServerLevel level) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) {
            return false;
        }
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

    /** Feature off: the base transfer, one event per lock hold. */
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
            if (owner != null) continue; // transfer preserves the admitted identity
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
                // Design 11: transfer EVERY queued island event under one lock hold. Per-event
                // transfer let a concurrently running unit of the receiving island take the first
                // events of a pass and leave the rest for its next unit, splitting events vanilla
                // runs in one runBlockEvents call (two pistons fired by one Main function, 1B).
                // Ownerless events keep their queue position and their identity until they run.
                var it = set.iterator();
                while (it.hasNext()) {
                    BlockEventData queued = it.next();
                    IslandRegistry.PIsland owner = ownerIsland(rs, queued);
                    if (owner != null) {
                        it.remove();
                        owner.stashBlockEvent(queued, level.getGameTime()); // keeps the admitted identity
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

    /** FIX11 c3 (A): island events handed over at Main's publish of a tick ({@link #handOffAtPublish}). */
    static final java.util.concurrent.atomic.LongAdder PUBLISH_HANDOFFS = new java.util.concurrent.atomic.LongAdder();
    /** Island events the publish left in the shared set (owner behind Main's tick, or claimed). */
    static final java.util.concurrent.atomic.LongAdder PUBLISH_LEFT = new java.util.concurrent.atomic.LongAdder();

    /**
     * FIX11 c3 (A), physical Main, at Main's publish of tick {@code tick}, before any island may start
     * its unit of that tick ({@link MainClock#publish}).
     *
     * <p>Vanilla runs an event queued between ticks, or by the head of tick T (a {@code #tick}
     * function, a scheduled function), in the {@code runBlockEvents} of tick T. Here an event that a
     * Main write posts at an island's position waits in the level's shared set until Main's
     * {@link #runPartitioned} of tick T stashes it to its island. With the Main clock the island's unit
     * of T may start at the publish, which comes before that slot (the overworld's
     * {@code tickPending}; for the other levels, before their whole level tick). Its event phase then
     * ran before the stash, and the event ran one tick late (the {@code pistons} fixture, 1B: 6 of 20
     * rounds).
     *
     * <p>So the publish hands every island event already queued in a shared set to its island first.
     * Only to an island that completed tick {@code tick - 1} and runs no unit: it cannot start
     * {@code tick} before the publish, so its unit of {@code tick} takes the event. An event for any
     * other island (behind Main's tick, or claimed) keeps its place in the shared set, and Main's
     * {@code runBlockEvents} stashes it as before. The shared set keeps the order of the events left
     * in it; each island keeps the order of its own events, as {@link #runPartitionedBatched} does.
     */
    static void handOffAtPublish(net.minecraft.server.MinecraftServer server, long tick) {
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
                    owner.stashBlockEvent(queued, level.getGameTime()); // keeps the admitted identity
                    PUBLISH_HANDOFFS.increment();
                }
            }
        }
    }

    static void runIslandEvents(RegionizedServer rs, IslandRegistry.PIsland island, EpochDomain d) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> runIslandEventsEntered(rs, island, d));
    }

    private static void runIslandEventsEntered(
            RegionizedServer rs, IslandRegistry.PIsland island, EpochDomain d) {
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

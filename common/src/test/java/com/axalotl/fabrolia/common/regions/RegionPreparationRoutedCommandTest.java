package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;

import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.commands.TagCommand;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;

/** Real pool step -> routed command -> Main receipt, crossed by preparation admission. */
@Isolated
class RegionPreparationRoutedCommandTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void commandPublishedAfterPauseRequestPreservesFalseAndNextUnitFifo() throws Exception {
        exercise(null);
    }

    @Test
    void commandFailureAfterPauseRequestEscapesUnchangedWithoutPreparation() throws Exception {
        exercise(new IllegalArgumentException("original routed command failure"));
    }

    @Test
    void cloneWithOwnedArgumentsButForeignTranslatedEndIsNotWorkerLocal() throws Exception {
        try (Fixture f = new Fixture()) {
            ThreadedRegionizer regionizer = f.runtime.regionizer();
            regionizer.regionForGridKey(0L).domain = f.island.domain;
            int lastOwned = (1 << (regionizer.grid.shift + 4)) - 1;
            assertTrue(IslandCommands.isIslandLocal(
                    "setblock " + lastOwned + " 64 0 stone", BlockPos.ZERO,
                    f.runtime, f.island.domain));
            assertFalse(IslandCommands.isIslandLocal(
                    "clone 0 64 0 1 64 0 " + lastOwned + " 64 0", BlockPos.ZERO,
                    f.runtime, f.island.domain));
        }
    }

    @Test
    void fillAuthenticatesInteriorCellsOfNonrectangularIsland() throws Exception {
        try (Fixture f = new Fixture()) {
            ThreadedRegionizer reg = f.runtime.regionizer();
            int cellChunks = 1 << reg.grid.shift;
            int cellBlocks = cellChunks << 4;
            reg.regionForGridKey(reg.grid.keyFor(0, 0)).domain = f.island.domain;
            reg.regionForGridKey(reg.grid.keyFor(0, cellChunks)).domain = f.island.domain;
            reg.regionForGridKey(reg.grid.keyFor(cellChunks, cellChunks)).domain = f.island.domain;
            String fill = "fill " + cellBlocks + " 64 " + cellBlocks + " 0 64 0 stone";
            assertFalse(IslandCommands.isIslandLocal(fill, BlockPos.ZERO, f.runtime, f.island.domain),
                    "owned corners of an L-shaped island do not own the whole rectangle");
            reg.regionForGridKey(reg.grid.keyFor(cellChunks, 0)).domain = f.island.domain;
            assertTrue(IslandCommands.isIslandLocal(fill, BlockPos.ZERO, f.runtime, f.island.domain));
        }
    }

    @Test
    void signCommandCorrectsForeignPositionBeforeReturningTheNestedFence() throws Exception {
        try (Fixture f = new Fixture(PacketLevel.class, 1, new long[]{3L})) {
            var unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
            var actor = (net.minecraft.server.level.ServerPlayer) unsafe.allocateInstance(
                    net.minecraft.server.level.ServerPlayer.class);
            var listener = (PacketListener) unsafe.allocateInstance(PacketListener.class);
            listener.received = new java.util.ArrayList<>();
            listener.player = actor;
            actor.connection = listener;
            set(Entity.class, actor, "level", f.level);
            BlockPos local = new BlockPos(1, 70, 1);
            BlockPos remote = new BlockPos(384, 70, 1);
            var committed = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<EpochDomain>();
            committed.put(f.runtime.regionizer().grid.keyFor(ChunkPos.pack(local)), f.island.domain);
            committed.put(f.runtime.regionizer().grid.keyFor(ChunkPos.pack(remote)), f.extra.getFirst().domain);
            set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", committed);
            f.pool.start();
            IslandCommands.mainClaim(f.island);
            try {
                MainPacketBlockCorrections.run(actor, f.level, () -> {
                    MainPacketBlockCorrections.record(f.level, local);
                    assertTrue(IslandCommands.quiesceAllExcept(null));
                    try {
                        MainPacketBlockCorrections.record(f.level, remote);
                    } finally {
                        IslandCommands.releaseAllExcept();
                    }
                    assertFalse(f.extra.getFirst().unitClaim.get());
                    assertEquals(List.of(remote), listener.received);
                });
                assertEquals(List.of(remote, local), listener.received);
            } finally {
                IslandCommands.mainRelease(f.island);
            }
        }
    }

    private static final class PacketLevel extends ServerLevel {
        private PacketLevel() { super(null, null, null, null, null, null, List.of(), false); }

        @Override public net.minecraft.world.level.block.state.BlockState getBlockState(BlockPos pos) {
            var runtime = RegionScheduler.forLevel(this);
            assertTrue(runtime.currentThreadHoldsAllClaims()
                    || IslandCommands.mainHolds(runtime.islandOwnerOfChunk(ChunkPos.pack(pos))));
            return net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        }
    }

    private static final class PacketListener extends net.minecraft.server.network.ServerGamePacketListenerImpl {
        List<BlockPos> received;
        private PacketListener() { super(null, null, null, null); }

        @Override public void send(net.minecraft.network.protocol.Packet<?> packet) {
            received.add(((net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket) packet).getPos());
        }
    }

    @Test
    void offIntentCannotRemovePublishedOwnershipFromTheCommandFence() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            try {
                var committed = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<EpochDomain>();
                committed.put(0L, f.island.domain);
                set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", committed);
                f.runtime.asyncActive = false;
                set(RegionScheduler.class, null, "active", false);
                assertTrue(IslandCommands.requiresMainFence());
                assertTrue(IslandCommands.quiesceAllExcept(null),
                        "the published old topology still requires actual claim acquisition");
                assertTrue(f.island.unitClaim.get());
                assertTrue(f.runtime.currentThreadHoldsAllClaims());
                IslandCommands.releaseAllExcept();

                set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", null);
                assertFalse(IslandCommands.requiresMainFence());
                assertTrue(f.island.tryClaimAutonomousWork());
                try {
                    assertTrue(IslandCommands.requiresMainFence(),
                            "a retained exact claim remains authoritative even without a cell snapshot");
                } finally {
                    f.island.unitClaim.set(false);
                }
                assertFalse(IslandCommands.requiresMainFence());
            } finally {
                IslandCommands.releaseAllExcept();
                f.pool.stop();
            }
        }
    }

    @Test
    void boundedFenceBorrowsAUnitParkedForThePlayerOrderWithItsWindow() throws Throwable {
        // A unit parked before its entity phase for the player order stands at a phase
        // boundary: it acknowledges every frame (parkedUnitFence), so a bounded fence that is
        // not the routed batch's own borrows its claim and its copper window instead of
        // waiting for the park to end.
        try (Fixture f = new Fixture(ServerLevel.class, 1, new long[]{3L})) {
            var chest = f.extra.getFirst();
            CountDownLatch parked = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(1);
            AtomicBoolean resume = new AtomicBoolean();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicReference<IslandCommands.UnitPark> outcome = new AtomicReference<>();
            var frames = new java.util.concurrent.atomic.LongAdder();
            f.pool.start();
            assertTrue(f.pool.enqueueUnit(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                try (var window = new CopperIslandClaims.Window(f.island, false)) {
                    assertTrue(f.island.tryClaimAutonomousWork());
                    f.island.noteClaim("player order");
                    worker.currentDomain = f.island.domain;
                    assertTrue(window.test(chest));
                    f.island.playerOrderParked = true;
                    parked.countDown();
                    outcome.set(IslandCommands.parkUnitUntil(f.runtime, f.island, resume::get,
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(2), frames, null, false, null, null));
                } catch (Throwable thrown) {
                    failure.set(thrown);
                } finally {
                    f.island.playerOrderParked = false;
                    worker.currentDomain = null;
                    f.island.clearClaim();
                    f.island.unitClaim.set(false);
                    done.countDown();
                }
            }));
            await(parked, "missing parked unit");
            withPoolDeadline(f, () -> {
                assertTrue(IslandCommands.quiesceAllExcept(null, TimeUnit.SECONDS.toNanos(1)));
                try {
                    assertTrue(f.runtime.currentThreadHoldsAllClaims());
                    assertTrue(IslandCommands.mainFenceOwns(f.island));
                    assertTrue(IslandCommands.mainFenceOwns(chest));
                    assertTrue(f.island.unitClaim.get());
                    assertTrue(chest.unitClaim.get());
                } finally {
                    IslandCommands.releaseAllExcept();
                }
                resume.set(true);
                await(done, "player order never resumed");
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertEquals(IslandCommands.UnitPark.DONE, outcome.get());
            assertEquals(1, frames.sum(), "the park acknowledged the bounded fence's one frame");
            assertFalse(f.runtime.mainClaimsFenceActive());
            assertFalse(chest.unitClaim.get());
            assertFalse(f.island.unitClaim.get());
        }
    }

    /** Every worker holds an island that waits for Main, and Main waits for work that only a worker may run. */
    @Test
    void globalWorkEndsWhileEveryWorkerWaitsForMain() throws Throwable {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{3L})) {
            var failure = new AtomicReference<Throwable>();
            var done = new CountDownLatch(2);
            f.pool.start();
            for (var island : List.of(f.island, f.extra.getFirst())) {
                assertTrue(f.pool.enqueueUnit(() -> islandUnit(f, island, 9_100L, failure, done, () ->
                        assertTrue(IslandCommands.routeEntityOrdinal(f.runtime, island, () -> true)))));
            }
            withPoolDeadline(f, () -> {
                while (!f.island.waitingOnRoutedCommand || !f.extra.getFirst().waitingOnRoutedCommand) Thread.onSpinWait();
                var global = new java.util.concurrent.CompletableFuture<Void>();
                assertTrue(f.pool.enqueueGlobal(() -> global.complete(null)));
                f.runtime.globalPreEntityWorkPending = true;
                f.runtime.joinGlobalPreEntityWork(global);
                IslandCommands.drainRoutedBatch();
                await(done, "the units never ended");
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
        }
    }

    /** A command block's /reload runs the server's queue under the fence, and with it another island's drain. */
    @Test
    void reloadUnderTheRoutedFenceLeavesALaterBodyForTheNextDrain() throws Throwable {
        reloadUnderRoutedFenceLeavesLaterBody(true);
    }

    /** Pre-entity routed bodies (function head, command block, raid) are never held by player order. */
    @Test
    void reloadUnderTheRoutedFenceLeavesALaterFencedBodyForTheNextDrain() throws Throwable {
        reloadUnderRoutedFenceLeavesLaterBody(false);
    }

    private static void reloadUnderRoutedFenceLeavesLaterBody(boolean riddenOrdinal) throws Throwable {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{3L})) {
            var other = f.extra.getFirst();
            var failure = new AtomicReference<Throwable>();
            var claimed = new CountDownLatch(1);
            var done = new CountDownLatch(2);
            var order = new CopyOnWriteArrayList<String>();
            f.pool.start();
            assertTrue(f.pool.enqueueUnit(() -> islandUnit(f, f.island, 9_100L, failure, done, () ->
                    IslandCommands.routeFencedIslandBody(f.runtime, f.island, "reload", () -> {
                        var reloaded = new AtomicBoolean();
                        f.server.schedule(new TickTask(0, () -> reloaded.set(true)));
                        f.server.managedBlock(reloaded::get); // The end of MinecraftServer.reloadResources.
                        return order.add("reload");
                    }))));
            await(f.published, "the reload was not routed");
            assertTrue(f.pool.enqueueUnit(() -> islandUnit(f, other, 9_100L, failure, done, () -> {
                claimed.countDown();
                while (IslandCommands.hasRoutedPending()) Thread.onSpinWait(); // Until Main's fence waits for this unit.
                if (riddenOrdinal) {
                    IslandCommands.routeEntityOrdinal(f.runtime, other, () -> order.add("ridden boat"));
                } else {
                    IslandCommands.routeFencedIslandBody(f.runtime, other, "raid tick", () -> order.add("raid tick"));
                }
            })));
            await(claimed, "the second unit never began");
            IslandCommands.drainRoutedBatch(true);
            assertEquals(List.of("reload"), order);
            IslandCommands.drainRoutedBatch(true);
            await(done, "the units never ended");
            assertEquals(List.of("reload", riddenOrdinal ? "ridden boat" : "raid tick"), order);
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
        }
    }

    /** A unit of 6 s stopped the server when a mod's command met it. Vanilla waits for a long tick. */
    @Test
    void boundedFenceWaitsForAUnitThatOutlastsItsBudget() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            CountDownLatch claimed = new CountDownLatch(1);
            CountDownLatch end = new CountDownLatch(1);
            assertTrue(f.pool.enqueueUnit(() -> {
                assertTrue(f.island.tryClaimAutonomousWork());
                f.island.noteClaim("long unit");
                claimed.countDown();
                try {
                    end.await(1200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } finally {
                    f.island.clearClaim();
                    f.island.unitClaim.set(false);
                }
            }));
            await(claimed, "the unit never took its claim");
            long started = System.nanoTime();
            assertTrue(IslandCommands.quiesceAllExcept(null, TimeUnit.MILLISECONDS.toNanos(50)));
            assertTrue(System.nanoTime() - started > TimeUnit.MILLISECONDS.toNanos(500), "past the budget");
            assertTrue(f.runtime.currentThreadHoldsAllClaims());
            IslandCommands.releaseAllExcept();
            assertFalse(f.island.unitClaim.get());
        }
    }

    @Test
    void boundedFenceReturnsAMissForAUnitThatWaitsForALockOfThisThread() throws Exception {
        Object monitor = new Object();
        try (Fixture f = new Fixture()) {
            f.pool.start();
            CountDownLatch claimed = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(1);
            synchronized (monitor) {
                assertTrue(f.pool.enqueueUnit(() -> {
                    assertTrue(f.island.tryClaimAutonomousWork());
                    f.island.noteClaim("blocked unit");
                    claimed.countDown();
                    synchronized (monitor) {
                        f.island.clearClaim();
                        f.island.unitClaim.set(false);
                    }
                    done.countDown();
                }));
                await(claimed, "the unit never took its claim");
                assertFalse(IslandCommands.quiesceAllExcept(null, TimeUnit.MILLISECONDS.toNanos(50)));
                assertTrue(f.island.unitClaim.get());
                assertFalse(f.runtime.mainClaimsFenceActive());
                assertFalse(f.island.mainInterest());
            }
            await(done, "the unit never ended");
        }
    }

    @Test
    void riddenBodyOfAWindowUnitRunsUnderTheRoutedBatchFenceInsteadOfALend() throws Throwable {
        try (Fixture f = new Fixture(ServerLevel.class, 1, new long[]{3L, 6L})) {
            var chest = f.extra.getFirst();
            var third = f.extra.getLast();
            var done = new CountDownLatch(1);
            var failure = new AtomicReference<Throwable>();
            var visits = new java.util.concurrent.atomic.AtomicInteger();
            long windowBodies = IslandCommands.RIDDEN_LEND_WINDOW.sum();
            long lent = IslandCommands.RIDDEN_LENT.sum();
            f.pool.start();
            assertTrue(f.pool.enqueueUnit(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                try (var window = new CopperIslandClaims.Window(f.island, false)) {
                    assertTrue(f.island.tryClaimAutonomousWork());
                    f.island.noteClaim("ridden root");
                    worker.currentDomain = f.island.domain;
                    assertTrue(window.test(chest));
                    assertTrue(IslandCommands.routeEntityOrdinal(f.runtime, f.island, () -> {
                        visits.incrementAndGet();
                        assertSame(f.main, Thread.currentThread());
                        // No lend: the window's claims stay on the parked coordinator and the
                        // routed batch's own fence borrows all of them.
                        assertNull(f.island.riddenLend);
                        assertFalse(IslandCommands.mainHolds(f.island));
                        assertFalse(IslandCommands.mainHolds(chest));
                        assertSame(worker, f.island.claimHolder);
                        assertSame(worker, chest.claimHolder);
                        assertTrue(IslandCommands.mainFenceOwns(f.island));
                        assertTrue(IslandCommands.mainFenceOwns(chest));
                        assertTrue(IslandCommands.mainFenceOwns(third));
                        return true;
                    }));
                    assertTrue(CopperIslandClaims.ownsExtra(chest, f.island));
                    assertSame(worker, f.island.claimHolder);
                    assertNull(f.island.riddenLend);
                } catch (Throwable thrown) {
                    failure.set(thrown);
                } finally {
                    worker.currentDomain = null;
                    f.island.clearClaim();
                    f.island.unitClaim.set(false);
                    done.countDown();
                }
            }));
            withPoolDeadline(f, () -> {
                await(f.published, "ridden body not routed");
                IslandCommands.drainRoutedBatch();
                await(done, "ridden body did not return to its coordinator");
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertEquals(1, visits.get());
            assertEquals(windowBodies + 1, IslandCommands.RIDDEN_LEND_WINDOW.sum());
            assertEquals(lent, IslandCommands.RIDDEN_LENT.sum());
            assertFalse(chest.unitClaim.get());
            assertFalse(third.unitClaim.get());
        }
    }

    /**
     * A lendable body that another island queues while Main runs a lent one is lent in the same
     * drain. Before, the lend's iterator had passed the end of the queue, and the late body ran in
     * the batch under the all-island fence (uncounted), borrowing the park of an island stopped
     * inside its tick (broadcast_fallback: a cart message between two blocks of a chain).
     */
    @Test
    void aBodyQueuedWhileMainRunsALentOneIsLentInTheSameDrain() throws Throwable {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{3L})) {
            var rider = f.extra.getFirst();
            var routeSecond = new CountDownLatch(1);
            var done = new CountDownLatch(2);
            var failure = new AtomicReference<Throwable>();
            var secondSawQueue = new AtomicBoolean();
            var secondOnMain = new AtomicBoolean();
            var secondFenced = new AtomicBoolean(true);
            var secondLent = new AtomicBoolean();
            long lent = IslandCommands.RIDDEN_LENT.sum();
            f.pool.start();
            assertTrue(f.pool.enqueueUnit(() -> routeRiddenFromUnit(f, f.island, done, failure, null, () -> {
                // On Main, under the first island's lent claim: let the other island queue its body
                // and return only once it is queued.
                routeSecond.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!IslandCommands.hasRoutedPending() && System.nanoTime() < deadline) Thread.onSpinWait();
                secondSawQueue.set(IslandCommands.hasRoutedPending());
                return true;
            })));
            assertTrue(f.pool.enqueueUnit(() -> routeRiddenFromUnit(f, rider, done, failure, routeSecond, () -> {
                secondOnMain.set(Thread.currentThread() == f.main);
                secondFenced.set(IslandCommands.fenceWindowHeld());
                secondLent.set(IslandCommands.mainHolds(rider) && rider.riddenLend != null);
                return true;
            })));
            withPoolDeadline(f, () -> {
                await(f.published, "the first body was not routed");
                IslandCommands.drainRoutedBatch();
                await(done, "the bodies did not return to their coordinators");
            });
            assertNull(failure.get(), () -> String.valueOf(failure.get()));
            assertTrue(secondSawQueue.get(), "the second island queued its body during the first lend");
            assertTrue(secondOnMain.get());
            assertFalse(secondFenced.get(), "the late body runs without the all-island fence");
            assertTrue(secondLent.get(), "under its own island's lent claim");
            assertEquals(lent + 2, IslandCommands.RIDDEN_LENT.sum(), "both bodies were lent");
        }
    }

    /** An island unit on a pool worker that routes one ridden-tree body (after {@code start}, if given). */
    private static void routeRiddenFromUnit(Fixture f, IslandRegistry.PIsland island, CountDownLatch done,
                                            AtomicReference<Throwable> failure, CountDownLatch start,
                                            java.util.function.BooleanSupplier body) {
        RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
        boolean claimed = false;
        try {
            if (start != null) await(start, "the second island was not released");
            assertTrue(island.tryClaimAutonomousWork());
            claimed = true;
            island.noteClaim("ridden root");
            worker.currentDomain = island.domain;
            assertTrue(IslandCommands.routeEntityOrdinal(f.runtime, island, body));
        } catch (Throwable thrown) {
            failure.compareAndSet(null, thrown);
        } finally {
            worker.currentDomain = null;
            if (claimed) {
                island.clearClaim();
                island.unitClaim.set(false);
            }
            done.countDown();
        }
    }

    @Test
    void offIntentPreservesAColdCommittedEntityClaimUntilCollapse() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            try {
                var committed = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<EpochDomain>();
                committed.put(0L, f.island.domain);
                set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", committed);
                f.runtime.asyncActive = false;
                set(RegionScheduler.class, null, "active", false);
                assertNull(f.runtime.regionizer().peekByGridKey(0L));
                sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
                Entity entity = (Entity) unsafe.allocateInstance(ArmorStand.class);
                set(Entity.class, entity, "level", f.level);
                set(Entity.class, entity, "chunkPosition", new net.minecraft.world.level.ChunkPos(0, 0));
                AtomicBoolean ran = new AtomicBoolean();
                RegionScheduler.runWithMainEntityClaim(entity, () -> {
                    boolean entered = f.island.tryClaimAutonomousWork();
                    if (entered) f.island.unitClaim.set(false);
                    assertFalse(entered, "the vanilla Main body must exclude the old autonomous owner");
                    ran.set(true);
                });
                assertTrue(ran.get());
                assertTrue(f.island.tryClaimAutonomousWork(),
                        "the exact Main receipt must release its claim after the body");
                f.island.unitClaim.set(false);
            } finally {
                f.pool.stop();
            }
        }
    }

    /**
     * Owner crash 2026-12-12 20:40:06 (3.3.0 pre-release 1): Main's listener tick of a Main-owned
     * player waited for the claim of the player's island, and the player changed level during that
     * wait (the wait runs the island's routed bodies: a command block's teleport, or a ridden tree's
     * tick lent to Main that takes an End portal; a Main-owned player's move bumps no lifecycle
     * epoch, so the listener's cancellation did not see it). The claim was won, the body was
     * skipped, and the next attempt threw "MAIN_SYNC entity changed level/runtime before claim".
     * Vanilla ticks levels before connections, so the listener tick runs in the level the player
     * reached. A listener tick now follows the player and runs exactly once, in the new level; an
     * entity tick keeps the old fail-stop, and so does a runtime swap under an unchanged level.
     */
    @Test
    void aListenerTickFollowsItsEntityIntoTheLevelItReachedDuringTheClaimWait() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            try {
                // The island owns chunk (0, 0): Main must take its claim for the body.
                var committed = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<EpochDomain>();
                committed.put(0L, f.island.domain);
                set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", committed);
                assertSame(f.island, f.runtime.islandOwnerOfChunk(new ChunkPos(0, 0).pack()));
                sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
                ServerLevel nether = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
                set(ServerLevel.class, nether, "server", f.server);

                Entity listenerEntity = movableEntity(unsafe, f.level);
                List<Object> ranIn = new CopyOnWriteArrayList<>();
                AtomicBoolean mainWaited = new AtomicBoolean();
                Thread mover = moveDuringMainClaimWait(f, listenerEntity, nether, mainWaited);
                RegionScheduler.runListenerTickWithMainClaim(listenerEntity,
                        () -> ranIn.add(listenerEntity.level() == nether ? "new level" : "old level"), null);
                mover.join(2_000);
                assertFalse(mover.isAlive());
                assertTrue(mainWaited.get(), "Main waited for the island's claim while the entity moved");
                assertEquals(List.of("new level"), ranIn,
                        "the listener tick runs once, in the level its player reached");
                assertFalse(f.island.unitClaim.get(), "the claim of the old island was released");

                Entity tickedEntity = movableEntity(unsafe, f.level);
                AtomicBoolean entityTickRan = new AtomicBoolean();
                AtomicBoolean secondWaited = new AtomicBoolean();
                Thread secondMover = moveDuringMainClaimWait(f, tickedEntity, nether, secondWaited);
                IllegalStateException entityTick = assertThrows(IllegalStateException.class,
                        () -> RegionScheduler.runPlayerTickWithMainClaim(tickedEntity,
                                () -> entityTickRan.set(true), null, PlayerRemoteState.FENCE_ENTITY_TICK));
                secondMover.join(2_000);
                assertTrue(secondWaited.get());
                assertEquals("MAIN_SYNC entity changed level/runtime before claim", entityTick.getMessage());
                assertFalse(entityTickRan.get());
                assertFalse(f.island.unitClaim.get());

                // Only a level change is followed; a runtime swap under the same level still fails.
                String scheduler = java.nio.file.Files.readString(java.nio.file.Path.of(
                        "src/main/java/com/axalotl/fabrolia/common/regions/RegionScheduler.java"));
                assertTrue(scheduler.contains(
                        "if (followLevel && attempt > 0 && entity.level() != level) {"));
            } finally {
                f.pool.stop();
            }
        }
    }

    /**
     * Pre-4, the sibling of the pre-3 listener crash: the topology-gap publication
     * ({@code IslandEntityTracking.finishTopologyGapPublicationOnMain}) claims the island of a
     * Main-owned player, and the claim wait runs that island's routed bodies, which can take the
     * player into another level. Without a {@code finishWithoutBody} the claim helper skipped the
     * body and then threw "MAIN_SYNC entity changed level/runtime before claim". The publication
     * now passes a predicate that settles the claim without the body once the player left the
     * level and its receipt is terminal. The predicate is asked on every attempt, first before any
     * wait (the level is unchanged, so false) and again under the won claim.
     */
    @Test
    void aTopologyGapPublicationSettlesWithoutItsBodyWhenItsPlayerLeftTheLevelDuringTheClaimWait()
            throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            try {
                var committed = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<EpochDomain>();
                committed.put(0L, f.island.domain);
                set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", committed);
                assertSame(f.island, f.runtime.islandOwnerOfChunk(new ChunkPos(0, 0).pack()));
                sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
                ServerLevel end = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
                set(ServerLevel.class, end, "server", f.server);

                // The old shape (no finishWithoutBody) fails as the owner's pre-3 crash did.
                Entity oldShape = movableEntity(unsafe, f.level);
                AtomicBoolean oldBodyRan = new AtomicBoolean();
                AtomicBoolean oldWaited = new AtomicBoolean();
                Thread oldMover = moveDuringMainClaimWait(f, oldShape, end, oldWaited);
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        () -> RegionScheduler.runWithMainEntityClaim(oldShape, () -> oldBodyRan.set(true)));
                oldMover.join(2_000);
                assertTrue(oldWaited.get());
                assertEquals("MAIN_SYNC entity changed level/runtime before claim", failure.getMessage());
                assertFalse(oldBodyRan.get());
                assertFalse(f.island.unitClaim.get());

                // The publication's shape: the predicate settles the receipt, no body, no failure.
                Entity player = movableEntity(unsafe, f.level);
                ServerLevel startLevel = f.level;
                AtomicBoolean bodyRan = new AtomicBoolean();
                List<Boolean> answers = new CopyOnWriteArrayList<>();
                AtomicBoolean waited = new AtomicBoolean();
                Thread mover = moveDuringMainClaimWait(f, player, end, waited);
                RegionScheduler.runWithMainEntityClaim(player, () -> bodyRan.set(true), () -> {
                    boolean left = player.level() != startLevel;
                    answers.add(left);
                    return left;
                });
                mover.join(2_000);
                assertFalse(mover.isAlive());
                assertTrue(waited.get(), "Main waited for the island's claim while the player moved");
                assertFalse(bodyRan.get(), "no publication for a player that left the level");
                assertEquals(Boolean.FALSE, answers.get(0), "asked before the wait: level unchanged");
                assertEquals(Boolean.TRUE, answers.get(answers.size() - 1), "settled after the wait");
                assertFalse(f.island.unitClaim.get(), "the claim of the old island was released");

                // Without a level change the same predicate leaves the publication body to run once.
                Entity stays = movableEntity(unsafe, f.level);
                AtomicBoolean stayBody = new AtomicBoolean();
                RegionScheduler.runWithMainEntityClaim(stays, () -> stayBody.set(true),
                        () -> stays.level() != startLevel);
                assertTrue(stayBody.get());
                assertFalse(f.island.unitClaim.get());
            } finally {
                f.pool.stop();
            }
        }
    }

    private static Entity movableEntity(sun.misc.Unsafe unsafe, ServerLevel level) throws Exception {
        Entity entity = (Entity) unsafe.allocateInstance(ArmorStand.class);
        set(Entity.class, entity, "level", level);
        set(Entity.class, entity, "chunkPosition", new ChunkPos(0, 0));
        set(Entity.class, entity, "passengers", com.google.common.collect.ImmutableList.of());
        return entity;
    }

    /**
     * A worker that holds the island's claim, waits until Main announced its claim interest, moves
     * {@code entity} to {@code target} and only then releases the claim.
     */
    private static Thread moveDuringMainClaimWait(Fixture f, Entity entity, ServerLevel target,
                                                 AtomicBoolean mainWaited)
            throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            if (!f.island.tryClaimAutonomousWork()) throw new AssertionError("worker could not claim the island");
            held.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!f.island.claimInterestAnnounced() && System.nanoTime() < deadline) {
                java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
            }
            mainWaited.set(f.island.claimInterestAnnounced());
            try {
                set(Entity.class, entity, "level", target);
            } catch (Exception e) {
                throw new AssertionError(e);
            } finally {
                f.island.unitClaim.set(false);
            }
        }, "level-change-worker");
        worker.start();
        assertTrue(held.await(2, TimeUnit.SECONDS));
        return worker;
    }

    /** A mod's own thread, or an island that skipped its way to Main: neither may hold what only Main keeps. */
    @Test
    void mainsClaimsAndItsFenceRefuseEveryOtherThread() throws Exception {
        try (Fixture f = new Fixture()) {
            java.util.concurrent.ExecutorService other = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                List<Runnable> entries = List.of(
                        () -> IslandCommands.mainClaim(f.island),
                        () -> IslandCommands.mainClaimScoped(f.island),
                        () -> IslandCommands.tryMainClaim(f.island),
                        () -> IslandCommands.quiesceAllExcept(null),
                        IslandCommands::drainRoutedBatch);
                for (Runnable entry : entries) {
                    var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> other.submit(entry).get(2, TimeUnit.SECONDS));
                    assertTrue(failure.getCause().getMessage().contains("entered off physical Main"),
                            String.valueOf(failure.getCause()));
                }
            } finally {
                other.shutdownNow();
            }
            assertNull(RegionScheduler.workerFailureOrNull(), "the caller fails, not the server");
            assertFalse(f.island.unitClaim.get());
            assertFalse(f.island.mainInterest(), "nothing stays announced");
            assertTrue(IslandCommands.tryMainClaim(f.island), "the server thread claims as before");
            IslandCommands.mainRelease(f.island);
        }
    }

    @Test
    void scopedMainClaimInheritsTheWriterWithoutWaitingOrReleasingItsIsland() throws Throwable {
        try (Fixture f = new Fixture()) {
            List<String> effects = new java.util.ArrayList<>();
            // No worker can acquire this island. A broken nested claim reports
            // the retained flag immediately instead of self-waiting indefinitely.
            try {
                IslandCommands.mainClaim(f.island);
                try {
                    boolean release = IslandCommands.mainClaimScoped(f.island);
                    try {
                        assertFalse(release, "the enclosing writer owns the release obligation");
                        assertFalse(f.island.tryClaimAutonomousWork());
                        effects.add("nested");
                    } finally {
                        if (release) IslandCommands.mainRelease(f.island);
                    }
                    assertFalse(f.island.tryClaimAutonomousWork(),
                            "returning from the nested scope must preserve outer exclusion");
                    effects.add("outer-tail");
                } finally {
                    IslandCommands.mainRelease(f.island);
                }
                assertEquals(List.of("nested", "outer-tail"), effects);
                assertTrue(f.island.tryClaimAutonomousWork());
                f.island.unitClaim.set(false);
            } finally {
                Throwable fatal = f.pool.fatalFailureOrNull();
                if (fatal != null) IslandCommands.cancelFailedGeneration(fatal);
                try {
                    f.pool.stop();
                } catch (Throwable cleanup) {
                    if (cleanup != fatal) throw cleanup;
                }
            }
        }
    }

    @Test
    void aManagementSetterRunsUnderTheAllIslandFenceAndAnOrdinaryErrorStaysOrdinary() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            try {
                assertTrue(IslandCommands.requiresMainFence());
                long fencedBefore = ManagementRpcFence.FENCED.sum();
                java.util.function.Supplier<Integer> setter = ManagementRpcFence.wrap(
                        net.minecraft.resources.Identifier.withDefaultNamespace("serversettings/view_distance/set"),
                        () -> {
                            assertTrue(IslandCommands.fenceWindowHeld(), "the setter runs under the all-island fence");
                            assertTrue(f.island.unitClaim.get(), "Main holds the island's claim");
                            return 7;
                        });
                assertEquals(7, setter.get());
                assertFalse(IslandCommands.fenceWindowHeld(), "the fence is released after the body");
                assertEquals(fencedBefore + 1, ManagementRpcFence.FENCED.sum());

                java.util.function.Supplier<Boolean> reader = ManagementRpcFence.wrap(
                        net.minecraft.resources.Identifier.withDefaultNamespace("players"),
                        IslandCommands::fenceWindowHeld);
                assertFalse(reader.get(), "a reader takes no fence");

                java.util.function.Supplier<Integer> failing = ManagementRpcFence.wrap(
                        net.minecraft.resources.Identifier.withDefaultNamespace("gamerules/update"),
                        () -> {
                            throw new IllegalArgumentException("invalid game rule");
                        });
                IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, failing::get);
                assertEquals("invalid game rule", thrown.getMessage(), "vanilla answers it as a JSON-RPC error");
                assertFalse(IslandCommands.fenceWindowHeld());
                assertFalse(f.island.unitClaim.get(), "the claim is released after an ordinary error");
                RegionScheduler.commitSuccessIfHealthy(() -> {});
                assertEquals(fencedBefore + 2, ManagementRpcFence.FENCED.sum());
            } finally {
                IslandCommands.releaseAllExcept();
                f.pool.stop();
            }
        }
    }

    @Test
    void retiredOwnerPreservesAcceptedStopFifoAndLateCoalescedWork() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            try {
                sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
                var nav = (net.minecraft.world.entity.ai.navigation.PathNavigation)
                        unsafe.allocateInstance(net.minecraft.world.entity.ai.navigation.GroundPathNavigation.class);
                var path = (net.minecraft.world.level.pathfinder.Path)
                        unsafe.allocateInstance(net.minecraft.world.level.pathfinder.Path.class);
                set(net.minecraft.world.entity.ai.navigation.PathNavigation.class, nav, "path", path);
                assertTrue(NavRecompute.stopDeferred(f.runtime, f.island, nav, nav::stop));
                List<String> order = new java.util.ArrayList<>();
                Object key = new Object();
                CommandShards.enqueueIslandTask(f.island, key, () -> {
                    assertNull(nav.getPath(), "the preceding accepted navigation stop must not disappear");
                    order.add("before");
                });
                CommandShards.enqueueIslandTask(f.island, key, () -> fail("duplicate coalesced task"));
                assertSame(path, nav.getPath());

                assertTrue(IslandCommands.quiesceAllExcept(null));
                try {
                    f.runtime.islandRegistry.applyRebuildCells(
                            List.of(new LongArrayList(new long[]{3L})), 1L);
                    assertTrue(f.island.retired);
                    CommandShards.enqueueIslandTask(f.island, null, () -> order.add("at retirement"));
                    CommandShards.finishTopology(f.runtime, List.of(f.island));
                } finally {
                    IslandCommands.releaseAllExcept();
                }
                assertEquals(List.of("before", "at retirement"), order);
                CommandShards.enqueueIslandTask(f.island, key, () -> {
                    assertSame(f.main, Thread.currentThread());
                    assertTrue(IslandCommands.fenceWindowHeld());
                    order.add("late");
                });
                CommandShards.enqueueIslandTask(f.island, key, () -> fail("late duplicate coalesced task"));
                assertEquals(List.of("before", "at retirement"), order,
                        "a retired-owner publisher must not enter the callback inline");
                for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
                assertEquals(List.of("before", "at retirement", "late"), order);
                assertTrue(f.island.pendingIslandTaskKeys.isEmpty(),
                        "completion must release the original owner's coalescing receipt");
            } finally {
                IslandCommands.releaseAllExcept();
                f.pool.stop();
            }
        }
    }

    @Test
    void normalSchedulerStopFinishesALateRetiredTaskBeforeReturning() throws Throwable {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            f.island.retired = true;
            // This identity belongs to a topology which already collapsed; no
            // live world remains to manufacture a successor island unit for it.
            f.levels.remove(f.level, f.runtime);
            List<String> order = new java.util.ArrayList<>();
            assertTrue(f.pool.enqueueGlobalMainOnly(() -> {
                order.add("accepted producer");
                CommandShards.enqueueIslandTask(f.island, "late", () -> {
                    assertSame(f.main, Thread.currentThread());
                    order.add("retired task");
                });
                assertEquals(List.of("accepted producer"), order,
                        "publication must not execute the fenced body inline");
            }));
            withPoolDeadline(f, () -> stopFixtureScheduler(f));
            order.add("stop returned");
            assertEquals(List.of("accepted producer", "retired task", "stop returned"), order);
            assertTrue(f.pool.isTerminated());
            assertTrue(f.island.pendingIslandTaskKeys.isEmpty());
            assertFalse(IslandCommands.hasRoutedPending());
            for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
            assertEquals(3, order.size(), "the queued liveness nudge cannot replay the completed task");
        }
    }

    @Test
    void unaddressedReceiptSettlesAtRegionOffOrAfterWholeServerJoin() throws Throwable {
        for (boolean stoppingServer : List.of(false, true)) {
            List<Thread> deliveries = new CopyOnWriteArrayList<>();
            try (Fixture f = new Fixture()) {
                f.pool.start();
                f.levels.remove(f.level, f.runtime);
                FlatOwnerTasks.start(f.server);
                Object previous = get(RegionScheduler.class, null, "accepting");
                try {
                    set(RegionScheduler.class, null, "accepting", true);
                    RegionScheduler.enqueueGlobal(() -> deliveries.add(Thread.currentThread()));
                    if (stoppingServer) FlatOwnerTasks.closeAdmission();
                    withPoolDeadline(f, () -> stopFixtureScheduler(f));
                    assertTrue(f.pool.isTerminated());
                    assertEquals(stoppingServer ? List.of() : List.of(f.main), deliveries);
                } finally { set(RegionScheduler.class, null, "accepting", previous); }
            } finally {
                // Full shutdown keeps the receipt through the join, then settles before save.
                FlatOwnerTasks.closeAdmission();
                try { assertNull(FlatOwnerTasks.finish(null)); } finally { FlatOwnerTasks.retire(); }
            }
            assertEquals(List.of(Thread.currentThread()), deliveries);
        }
    }

    @Test
    void failedRegionStopCancelsUnaddressedReceiptBeforeDetachingGeneration() throws Throwable {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            f.levels.remove(f.level, f.runtime);
            FlatOwnerTasks.start(f.server);
            var winner = new IllegalStateException("first worker failure");
            List<Throwable> cancellations = new CopyOnWriteArrayList<>();
            Object previous = get(RegionScheduler.class, null, "accepting");
            try {
                set(RegionScheduler.class, null, "accepting", true);
                RegionScheduler.enqueueGlobal(RegionScheduler.cancellableRoot(
                        () -> fail("failed generation entered an unaddressed callback"), cancellations::add));
                f.pool.publishFatalFailure(winner);
                withPoolDeadline(f, () -> assertSame(winner, assertThrows(Throwable.class, () -> stopFixtureScheduler(f))));
                assertTrue(f.pool.isTerminated());
                assertEquals(List.of(winner), cancellations);
            } finally {
                set(RegionScheduler.class, null, "accepting", previous);
                FlatOwnerTasks.closeAdmission();
                try { assertSame(winner, FlatOwnerTasks.finish(winner)); } finally { FlatOwnerTasks.retire(); }
            }
            assertEquals(List.of(winner), cancellations);
        }
    }

    @Test
    void canonicalPauseFinishesAnAcceptedRetiredTaskWithoutRunningItsRawNudge() throws Throwable {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            assertTrue(IslandCommands.quiesceAllExcept(null));
            try {
                f.runtime.islandRegistry.applyRebuildCells(
                        List.of(new LongArrayList(new long[]{3L})), 1L);
            } finally {
                IslandCommands.releaseAllExcept();
            }
            AtomicBoolean ran = new AtomicBoolean();
            CommandShards.enqueueIslandTask(f.island, null, () -> {
                assertSame(f.main, Thread.currentThread());
                assertTrue(IslandCommands.fenceWindowHeld());
                ran.set(true);
            });
            try {
                withPoolDeadline(f, () -> RegionScheduler.pauseExactPlayerTurn());
                assertTrue(ran.get(), "the accepted external obligation must settle before the pause");
                assertTrue(f.pool.ownsPausedExactTurn(f.main));
                assertFalse(IslandCommands.hasRoutedPending());
            } finally {
                if (f.pool.ownsPausedExactTurn(f.main)) RegionScheduler.resumeExactPlayerTurn();
                f.pool.stop();
            }
        }
    }

    @Test
    void fatalStopCancelsRetiredContinuationAndItsNudgeCannotEnterTheNextGeneration() throws Throwable {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            f.island.retired = true;
            f.levels.remove(f.level, f.runtime);
            List<String> effects = new java.util.ArrayList<>();
            CommandShards.enqueueIslandTask(f.island, "failed", () -> effects.add("failed generation"));
            TickTask oldNudge = f.tasks.remove();
            IllegalStateException primary = new IllegalStateException("retired continuation failure cut");
            f.pool.publishFatalFailure(primary);
            withPoolDeadline(f, () -> assertSame(primary,
                    assertThrows(IllegalStateException.class, () -> stopFixtureScheduler(f))));
            assertTrue(f.pool.isTerminated());
            assertFalse(IslandCommands.hasRoutedPending());
            assertEquals(List.of(), effects);
            assertTrue(f.island.pendingIslandTasks.isEmpty());
            assertTrue(f.island.pendingIslandTaskKeys.isEmpty());

            RegionWorkerPool next = new RegionWorkerPool(1);
            next.start();
            set(RegionScheduler.class, null, "pool", next);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
            try {
                IslandCommands.enqueueFencedBody(() -> {
                    effects.add("next generation");
                });
                oldNudge.run();
                assertEquals(List.of(), effects,
                        "an old terminal receipt cannot drain even a fresh generation's commands");
                assertTrue(IslandCommands.hasRoutedPending());
                f.tasks.remove().run();
                assertEquals(List.of("next generation"), effects);
            } finally {
                next.stop();
            }
        }
    }

    private static void withPoolDeadline(Fixture f,
                                         org.junit.jupiter.api.function.Executable body) throws Throwable {
        CountDownLatch done = new CountDownLatch(1);
        AssertionError timeout = new AssertionError("pool scenario did not reach its terminal cut");
        Thread watchdog = new Thread(() -> {
            try {
                if (!done.await(3, TimeUnit.SECONDS)) f.pool.publishFatalFailure(timeout);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "pool-scenario-watchdog");
        watchdog.start();
        try {
            body.execute();
            assertNotSame(timeout, f.pool.fatalFailureOrNull());
        } finally {
            done.countDown();
            watchdog.join();
        }
    }

    private static void stopFixtureScheduler(Fixture f) throws Exception {
        Object previousPortalServer = get(NetherPortalTransfers.class, null, "server");
        Map<String, Object> previous = new java.util.LinkedHashMap<>();
        for (String name : List.of("lifecycleState", "lifecycleOwner", "accepting",
                "transitionPool", "grid", "mainCurrentLevel", "asyncLive",
                "pool", "active", "server", "orphanFatalFailure")) {
            previous.put(name, get(RegionScheduler.class, null, name));
        }
        try {
            NetherPortalTransfers.init(f.server);
            Object running = java.util.Arrays.stream(previous.get("lifecycleState").getClass()
                            .getEnumConstants())
                    .filter(value -> ((Enum<?>) value).name().equals("RUNNING"))
                    .findFirst().orElseThrow();
            set(RegionScheduler.class, null, "lifecycleState", running);
            set(RegionScheduler.class, null, "lifecycleOwner", null);
            set(RegionScheduler.class, null, "accepting", true);
            RegionScheduler.stop();
        } finally {
            for (var entry : previous.entrySet()) {
                set(RegionScheduler.class, null, entry.getKey(), entry.getValue());
            }
            set(NetherPortalTransfers.class, null, "server", previousPortalServer);
        }
    }

    @Test
    void raidSubscriptionsFollowFreshOwnershipBeforeTheNextMainRaidTick() throws Exception {
        try (Fixture f = new Fixture(CommandLevel.class)) {
            ((CommandLevel) f.level).rules = new GameRules(FeatureFlagSet.of());
            f.pool.start();
            try {
                int cellBlocks = 1 << (f.runtime.regionizer().grid.shift + 4);
                BlockPos center = new BlockPos(3 * cellBlocks, 64, 0);
                TestRaid live = new TestRaid(center, false);
                TestRaid stopped = new TestRaid(center, true);
                TestRaids registry = new TestRaids();
                registry.entries.put(1, live);
                registry.entries.put(2, stopped);
                ((CommandLevel) f.level).raids = registry;
                RaidIslandDispatch.assign(f.island, live);
                RaidIslandDispatch.assign(f.island, stopped);
                assertTrue(IslandCommands.quiesceAllExcept(null));
                try {
                    f.runtime.islandRegistry.applyRebuildCells(
                            List.of(new LongArrayList(new long[]{3L})), 1L);
                    IslandRegistry.PIsland next = f.runtime.islandRegistry.byCell(3L);
                    f.runtime.regionizer().regionForGridKey(3L).domain = next.domain;
                    RaidIslandDispatch.reassignAfterTopology(f.runtime, List.of(f.island));
                    RaidIslandDispatch.service(f.runtime, f.island, f.level);
                    assertEquals(0, live.ticks);
                    RaidIslandDispatch.service(f.runtime, next, f.level);
                    assertEquals(1, live.ticks);
                    assertEquals(0, stopped.ticks);
                    assertEquals(List.of(live), new java.util.ArrayList<>(registry.entries.values()));
                    live.stopDuringTick = true;
                    RaidIslandDispatch.service(f.runtime, next, f.level);
                    assertEquals(2, live.ticks);
                    assertTrue(registry.entries.containsValue(live), "a stop during tick is removed next phase");
                    assertTrue(next.assignedRaids.contains(live), "keep the next phase's cleanup subscription");
                    RaidIslandDispatch.service(f.runtime, next, f.level);
                    assertEquals(2, live.ticks, "the stopped body must not tick again");
                    assertTrue(registry.entries.isEmpty());
                    assertTrue(next.assignedRaids.isEmpty());
                    // A delayed Main dispatch may still publish its old map
                    // snapshot after the owner has removed this registration.
                    RaidIslandDispatch.assign(next, live);
                    RaidIslandDispatch.service(f.runtime, next, f.level);
                    assertEquals(2, live.ticks);
                    assertTrue(next.assignedRaids.isEmpty(), "prune removed raids that the registry cursor cannot visit");

                    List<TestRaid> actualOrder = new java.util.ArrayList<>();
                    List<TestRaid> added = new java.util.ArrayList<>();
                    for (int id = 2531; id < 2545; id++) {
                        TestRaid raid = new TestRaid(center, false);
                        raid.order = actualOrder;
                        registry.entries.put(id, raid);
                        added.add(raid);
                    }
                    java.util.Collections.reverse(added);
                    for (TestRaid raid : added) RaidIslandDispatch.assign(next, raid);
                    List<net.minecraft.world.entity.raid.Raid> expectedOrder =
                            new java.util.ArrayList<>(registry.entries.values());
                    RaidIslandDispatch.service(f.runtime, next, f.level);
                    assertEquals(expectedOrder, actualOrder, "tick in registry order, independent of subscription order");
                } finally {
                    IslandCommands.releaseAllExcept();
                }
            } finally {
                f.pool.stop();
            }
        }
    }

    private static final class TestRaid extends net.minecraft.world.entity.raid.Raid
            implements RaidOwnerAccess {
        private View view;
        int ticks;
        boolean stopDuringTick;
        List<TestRaid> order;

        TestRaid(BlockPos center, boolean stopped) {
            super(center, net.minecraft.world.Difficulty.NORMAL);
            view = new View(center, true, stopped);
        }

        @Override
        public View fabrolia$raidView() { return view; }

        @Override
        public boolean isStopped() { return view.stopped(); }


        @Override
        public void tick(ServerLevel level) {
            ticks++;
            if (order != null) order.add(this);
            if (stopDuringTick) view = new View(view.center(), false, true);
        }
    }

    private static final class TestRaids extends net.minecraft.world.entity.raid.Raids implements RaidRegistryAccess {
        final com.axalotl.fabrolia.common.utils.CopyOnWriteInt2ObjectMap<net.minecraft.world.entity.raid.Raid> entries =
                new com.axalotl.fabrolia.common.utils.CopyOnWriteInt2ObjectMap<>(16);

        @Override
        public java.util.Iterator<net.minecraft.world.entity.raid.Raid> fabrolia$raidIterator() {
            return entries.mutableValuesIterator();
        }

        @Override
        public boolean fabrolia$isRegistered(net.minecraft.world.entity.raid.Raid raid) {
            return entries.containsValue(raid);
        }
    }

    /**
     * R1 (night campaign 2026-11-18): a selector-free {@code scoreboard}
     * command block took a fenceless routed lane and mutated the objective
     * lists on Main while island workers iterated them for A5 stat awards
     * (ConcurrentModificationException in Scoreboard.forAllObjectives). Every
     * routed scoreboard body must execute under the all-island fence.
     */
    @Test
    void selectorFreeScoreboardCommandBlocksExecuteUnderTheAllIslandFence() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            for (String command : List.of(
                    "scoreboard objectives add tmp0 minecraft.custom:minecraft.play_time",
                    "scoreboard objectives remove tmp0",
                    "/scoreboard players reset * pt_7")) {
                AtomicBoolean entered = new AtomicBoolean();
                boolean result = routeFromIslandUnit(f, command, () -> {
                    assertSame(f.main, Thread.currentThread(),
                            "a routed scoreboard body executes on physical Main");
                    assertTrue(IslandCommands.fenceWindowHeld(),
                            () -> "routed '" + command + "' ran outside the all-island fence");
                    assertTrue(f.runtime.currentThreadHoldsAllClaims(),
                            () -> "routed '" + command + "' ran without every island claim");
                    entered.set(true);
                    return true;
                });
                assertTrue(result);
                assertTrue(entered.get(), () -> "routed '" + command + "' never executed");
            }
        }
    }

    /**
     * Fence B1: a command block's plain {@code tellraw @a} routes, and Main runs it under the
     * island's claim alone, lent by its parked coordinator: no all-island fence, the island's claim
     * names Main for the body, and its own dispatch (prefixed or not) passes CommandsMixin while
     * any other dispatch inside the lend fails.
     */
    @Test
    void plainBroadcastCommandBlocksRunUnderTheirIslandsLentClaim() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            String command = "tellraw @a {\"text\":\"b1 0\"}";
            long lent = IslandCommands.BROADCAST_LENT.sum();
            AtomicBoolean entered = new AtomicBoolean();
            boolean result = routeFromIslandUnit(f, command, () -> {
                assertSame(f.main, Thread.currentThread(), "the broadcast runs on physical Main");
                assertFalse(IslandCommands.fenceWindowHeld(), "without the all-island fence");
                assertFalse(f.runtime.currentThreadHoldsAllClaims(), "without every island claim");
                assertTrue(IslandCommands.mainHolds(f.island), "under its island's lent claim");
                assertTrue(IslandCommands.lentBroadcastDispatch(command));
                assertTrue(IslandCommands.lentBroadcastDispatch("/" + command), "the prefixed form is the same dispatch");
                assertThrows(IllegalStateException.class, () -> IslandCommands.lentBroadcastDispatch("say other"),
                        "any other dispatch inside the lend fails");
                entered.set(true);
                return true;
            });
            assertTrue(result);
            assertTrue(entered.get(), "the broadcast never executed");
            assertEquals(lent + 1, IslandCommands.BROADCAST_LENT.sum());
            assertFalse(IslandCommands.lentBroadcastDispatch(command), "the key ends with the lend");
        }
    }

    /**
     * Fence B1: the lend checks the block's command when Main runs it. A block whose command
     * changed after it routed is not the proven broadcast; it runs under the all-island fence.
     */
    @Test
    void aBroadcastWhoseBlockChangedItsCommandTakesTheFence() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            CommandBlock block = new CommandBlock(null, "tellraw @a {\"text\":\"b1 1\"}");
            long lent = IslandCommands.BROADCAST_LENT.sum();
            long changed = IslandCommands.BROADCAST_LEND_CHANGED.sum();
            AtomicBoolean entered = new AtomicBoolean();
            boolean result = routeFromIslandUnit(f, block, 0L, () -> {
                assertSame(f.main, Thread.currentThread());
                assertTrue(IslandCommands.fenceWindowHeld(), "the changed block runs under the all-island fence");
                assertFalse(IslandCommands.lentBroadcastDispatch("say changed"), "no lend is open");
                entered.set(true);
                return true;
            }, () -> block.setCommand("say changed"));
            assertTrue(result);
            assertTrue(entered.get());
            assertEquals(lent, IslandCommands.BROADCAST_LENT.sum());
            assertEquals(changed + 1, IslandCommands.BROADCAST_LEND_CHANGED.sum());
        }
    }

    /**
     * Design 12: a command block whose command touches only command state (here a fake-player
     * score) runs inline on its island worker under the command-state write lock: no routing, no
     * all-island fence. Its island clock is the worker's unit time.
     */
    @Test
    void commandStateCommandBlocksRunInlineUnderTheWriteLock() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(CommandState.ENABLED);
        try (Fixture f = new Fixture()) {
            f.pool.start();
            AtomicBoolean entered = new AtomicBoolean();
            boolean result = routeFromIslandUnit(f, "scoreboard players add #arn t 1", 7_000L, () -> {
                assertTrue(Thread.currentThread() instanceof RegionWorkerThread w && w.commandStateInline,
                        "a command-state command block runs on its island worker");
                assertTrue(CommandState.writeHeldByCurrentThread(), "under the command-state write lock");
                assertFalse(IslandCommands.fenceWindowHeld(), "without the all-island fence");
                assertEquals(7_000L, IslandClock.contextTime(), "on the island's unit time");
                entered.set(true);
                return true;
            });
            assertTrue(result);
            assertTrue(entered.get());
            assertFalse(CommandState.writeHeldByCurrentThread());
        }
    }

    /**
     * FIX11 c2 (review B1): a command-block run (head plus chain, one {@code CommandBlock.tick})
     * reads a fake score twice while the command-state writer of another island writes it. Vanilla
     * runs the chain whole, so both reads see one value. Per command (c1, {@code runHold} off) the
     * other island takes the write side between the two reads; with the run hold it waits for its
     * bound, takes its fallback (routed, fenced Main) and lands after the run.
     */
    @Test
    void aCommandBlockRunIsAtomicAgainstAnotherIslandsCommandStateWriter() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(CommandState.ENABLED);
        boolean previous = CommandState.RUN_HOLD;
        try {
            CommandState.RUN_HOLD = false;
            int[] perCommand = twoReadsAgainstAWriter();
            CommandState.RUN_HOLD = true;
            int[] run = twoReadsAgainstAWriter();
            assertEquals(0, perCommand[0], "per command: the first read sees the old value");
            assertEquals(5, perCommand[1], "per command: the other island's write falls between the reads (B1)");
            assertEquals(1, perCommand[2], "per command: the writer ran inline");
            assertEquals(run[0], run[1], "a run sees one value");
            assertEquals(0, run[0]);
            assertEquals(0, run[2], "the writer did not run inline during the run");
            assertEquals(5, run[3], "the writer's fallback ran after the run");
        } finally {
            CommandState.RUN_HOLD = previous;
        }
    }

    /**
     * FIX11 c2 (B1): a run that reaches a routed chain block gives up its write hold before the
     * island parks; Main's fenced body reads command state (here the read side, as every
     * scoreboard access does) and must not wait for the parked island. The run takes the write
     * side again at its next inline command.
     */
    @Test
    void aRunReleasesItsWriteHoldBeforeARoutedChainBlockParks() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(CommandState.ENABLED && CommandState.RUN_HOLD);
        try (Fixture f = new Fixture()) {
            f.pool.start();
            long splits0 = CommandState.RUN_SPLITS.sum();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            boolean[] seen = new boolean[4];
            assertTrue(f.pool.enqueueUnit(() -> islandUnit(f, f.island, 9_100L, failure, done, () ->
                    CommandState.islandRun(() -> {
                        routeCommandBlock(f, "scoreboard players add #b1s t 1", () -> {
                            seen[0] = CommandState.writeHeldByCurrentThread();
                            return true;
                        });
                        seen[1] = CommandState.writeHeldByCurrentThread();
                        routeCommandBlock(f, "say routed between two inline blocks", () -> {
                            assertSame(f.main, Thread.currentThread());
                            CommandState.read(() -> seen[2] = true);
                            return true;
                        });
                        routeCommandBlock(f, "scoreboard players add #b1s t 1", () -> {
                            seen[3] = CommandState.writeHeldByCurrentThread();
                            return true;
                        });
                    }))));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!done.await(1, TimeUnit.MILLISECONDS)) {
                for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
                assertTrue(System.nanoTime() < deadline, "the run did not complete (deadlock)");
            }
            if (failure.get() != null) throw new AssertionError("island unit failed", failure.get());
            assertArrayEquals(new boolean[]{true, true, true, true}, seen,
                    "held by the run, released for the routed block (Main read), taken again");
            assertEquals(splits0 + 1, CommandState.RUN_SPLITS.sum(), "one split, counted");
            assertFalse(CommandState.writeHeldByCurrentThread());
        }
    }

    /**
     * FIX11 c2 (B1): a run while a reader of another island waits for the lock. The chain sets a
     * score to 1 and then to 2; vanilla runs it whole, so the reader sees 0 or 2. By default the
     * run holds the write lock and the reader sees 2; per command ({@code runHold} off, c1) the
     * reader gets in between the two blocks and sees 1.
     */
    @Test
    void aReaderOfAnotherIslandSeesARunWhole() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(CommandState.ENABLED && CommandState.RUN_HOLD);
        try {
            assertEquals(2, readerAgainstALongRun(), "the reader sees the run whole");
            CommandState.RUN_HOLD = false;
            assertEquals(1, readerAgainstALongRun(), "per command, the reader sees a half-done chain (B1)");
        } finally {
            CommandState.RUN_HOLD = true;
        }
    }

    /** The value a reader of another island sees while a run of two writes holds the lock. */
    private static int readerAgainstALongRun() throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            IslandRegistry.PIsland other = f.extra.get(0);
            f.pool.start();
            java.util.concurrent.atomic.AtomicInteger score = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger seen = new java.util.concurrent.atomic.AtomicInteger(-1);
            CountDownLatch go = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            assertTrue(f.pool.enqueueUnit(() -> islandUnit(f, f.island, 9_200L, failure, done, () ->
                    CommandState.islandRun(() -> {
                        long start = System.nanoTime();
                        routeCommandBlock(f, "scoreboard players set #b1r t 1", () -> {
                            score.set(1);
                            return true;
                        });
                        go.countDown();
                        // Between two chain blocks: the reader queued (or, per command, already
                        // read), and the run passes 3 ms.
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        while ((!(CommandState.lockQueued() || seen.get() >= 0)
                                || System.nanoTime() - start < 3_000_000L)
                                && System.nanoTime() < deadline) {
                            java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
                        }
                        assertTrue(CommandState.lockQueued() || seen.get() >= 0, "the reader ran or waits");
                        routeCommandBlock(f, "scoreboard players set #b1r t 2", () -> {
                            score.set(2);
                            return true;
                        });
                    }))));
            assertTrue(f.pool.enqueueUnit(() -> islandUnit(f, other, 9_200L, failure, done, () -> {
                await(go, "the chain's first block ran");
                seen.set(CommandState.readValue(score::get));
            })));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!done.await(1, TimeUnit.MILLISECONDS)) {
                for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
                assertTrue(System.nanoTime() < deadline, "the two units did not complete");
            }
            if (failure.get() != null) throw new AssertionError("island unit failed", failure.get());
            assertFalse(CommandState.writeHeldByCurrentThread());
            return seen.get();
        }
    }

    /** {first read, second read, writer inline (1/0), value after both units}. */
    private static int[] twoReadsAgainstAWriter() throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            IslandRegistry.PIsland other = f.extra.get(0);
            f.pool.start();
            java.util.concurrent.atomic.AtomicInteger score = new java.util.concurrent.atomic.AtomicInteger();
            int[] reads = new int[2];
            AtomicBoolean writerInline = new AtomicBoolean();
            CountDownLatch go = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            long timeouts0 = CommandState.WRITE_TIMEOUTS.sum();
            assertTrue(f.pool.enqueueUnit(() -> islandUnit(f, f.island, 9_000L, failure, done, () ->
                    CommandState.islandRun(() -> {
                        routeCommandBlock(f, "scoreboard players get #b1 t", () -> {
                            reads[0] = score.get();
                            return true;
                        });
                        go.countDown();
                        // Between two chain blocks: wait until the other island's write either ran
                        // or gave up on the write side (bounded).
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        while (score.get() == 0 && CommandState.WRITE_TIMEOUTS.sum() == timeouts0
                                && System.nanoTime() < deadline) {
                            java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
                        }
                        routeCommandBlock(f, "scoreboard players get #b1 t", () -> {
                            reads[1] = score.get();
                            return true;
                        });
                    }))));
            assertTrue(f.pool.enqueueUnit(() -> islandUnit(f, other, 9_000L, failure, done, () -> {
                await(go, "the chain's first read ran");
                routeCommandBlock(f, "scoreboard players set #b1 t 5", () -> {
                    writerInline.set(Thread.currentThread() instanceof RegionWorkerThread);
                    score.set(5);
                    return true;
                });
            })));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!done.await(1, TimeUnit.MILLISECONDS)) {
                for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
                assertTrue(System.nanoTime() < deadline, "the two units did not complete");
            }
            if (failure.get() != null) throw new AssertionError("island unit failed", failure.get());
            assertFalse(CommandState.writeHeldByCurrentThread());
            return new int[]{reads[0], reads[1], writerInline.get() ? 1 : 0, score.get()};
        }
    }

    private static void routeCommandBlock(Fixture f, String command, java.util.function.BooleanSupplier body) {
        assertTrue(IslandCommands.routeCommandBlock(new CommandBlock(null, command), f.level, body));
    }

    /** One unit of {@code island} on the current worker (claim, unit time, domain), then {@code body}. */
    static void islandUnit(Fixture f, IslandRegistry.PIsland island, long unitGameTime,
                                   AtomicReference<Throwable> failure, CountDownLatch done, Runnable body) {
        RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
        boolean claimed = false;
        try {
            assertTrue(island.tryClaimAutonomousWork());
            claimed = true;
            island.noteClaim("b1-run-regression");
            island.domain.unitGameTime = unitGameTime;
            worker.currentDomain = island.domain;
            body.run();
        } catch (Throwable problem) {
            failure.compareAndSet(null, problem);
        } finally {
            IslandCommands.endLeaseAtUnitEnd(f.runtime, island);
            island.domain.unitGameTime = 0L;
            worker.currentDomain = null;
            if (claimed) {
                island.clearClaim();
                island.unitClaim.set(false);
            }
            done.countDown();
        }
    }

    /**
     * R4/R2 (night campaign 2026-11-18): a routed body executes on Main, whose
     * getGameTime is W. Vanilla's per-tick command-block guard and
     * {@code time query gametime} must read the island tick the body belongs
     * to, or two island ticks drained within one W tick collapse into one
     * execution. Two consecutive island ticks routed back to back must bind
     * two distinct, consecutive owner times while Main's context clock stays W.
     */
    @Test
    void routedIslandBodiesReadTheirIslandTickInsteadOfTheWallClock() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            long[] commandBlock = new long[2];
            long[] functionLine = new long[2];
            for (int i = 0; i < 2; i++) {
                long islandTick = 5_000L + i;
                int index = i;
                assertTrue(routeFromIslandUnit(f, "say routed", islandTick, () -> {
                    assertSame(f.main, Thread.currentThread());
                    assertEquals(-1L, IslandClock.contextTime(),
                            "Main keeps W for the body's world effects");
                    commandBlock[index] = IslandClock.routedOwnerTime();
                    return true;
                }));
                assertFalse(routeFromIslandUnit(f, null, islandTick, () -> {
                    assertSame(f.main, Thread.currentThread());
                    functionLine[index] = IslandClock.routedOwnerTime();
                    return false;
                }));
            }
            assertArrayEquals(new long[]{5_000L, 5_001L}, commandBlock,
                    "a routed command block reads its island's unit time, once per island tick");
            assertArrayEquals(new long[]{5_000L, 5_001L}, functionLine,
                    "an escalated function line reads its island's unit time");
            assertEquals(-1L, IslandClock.routedOwnerTime(), "no binding leaks past the batch");
        }
    }

    private enum CopperChange { MOVE, CHANGE_LEVEL, REPLACE, REMOVE }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(CopperChange.class)
    void copperReacquiresTheLiveBodyAfterARoutedCommandAtItsRetainedChest(CopperChange change) throws Throwable {
        try (Fixture f = new Fixture(CopperLevel.class)) {
            var level = (CopperLevel) f.level;
            var grid = f.runtime.regionizer().grid;
            BlockPos start = new BlockPos(2048, 64, 64);
            long home = grid.keyFor(ChunkPos.containing(start));
            BlockPos landing = new BlockPos(1024, 64, 64);
            long target = grid.keyFor(ChunkPos.containing(landing));
            f.runtime.islandRegistry.applyRebuildCells(List.of(
                    new LongArrayList(new long[]{0L}), new LongArrayList(new long[]{home}),
                    new LongArrayList(new long[]{target})), 0L);
            var source = f.runtime.islandRegistry.byCell(home);
            source.level = level;
            var destination = f.runtime.islandRegistry.byCell(target);
            destination.level = level;
            var domains = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<EpochDomain>();
            domains.put(0L, f.island.domain);
            domains.put(home, source.domain);
            domains.put(target, destination.domain);
            set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", domains);
            set(RegionizedServer.class, f.runtime, "copperContainers", new CopperIslandClaims());
            Region chestRegion = f.runtime.regionizer().regionForGridKey(0L);
            chestRegion.domain = f.island.domain;
            chestRegion.fullChunkCount.set(1);
            Region homeRegion = f.runtime.regionizer().regionForGridKey(home);
            homeRegion.domain = source.domain;
            homeRegion.fullChunkCount.set(1);
            Region targetRegion = f.runtime.regionizer().regionForGridKey(target);
            targetRegion.domain = destination.domain;
            targetRegion.fullChunkCount.set(1);

            var unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
            var golem = (ProbeGolem) unsafe.allocateInstance(ProbeGolem.class);
            golem.pos = start;
            golem.expectedOwner = source;
            golem.setId(42);
            golem.brain = (ProbeBrain) unsafe.allocateInstance(ProbeBrain.class);
            golem.brain.retained = BlockPos.ZERO;
            set(Entity.class, golem, "level", level);
            level.visible = golem;
            var otherLevel = (CopperLevel) unsafe.allocateInstance(CopperLevel.class);
            var replacement = (ProbeGolem) unsafe.allocateInstance(ProbeGolem.class);
            replacement.setId(golem.getId());
            var removal = Entity.class.getDeclaredField("removalReason");
            removal.setAccessible(true);

            List<String> effects = new java.util.ArrayList<>();
            f.pool.start();
            withPoolDeadline(f, () -> assertTrue(routeFromIslandUnit(f, "tp @e 1024 64 64", 0L, () -> {
                assertTrue(IslandCommands.fenceWindowHeld());
                assertTrue(f.island.mainInterest(), "the command must run inside Main's claim-acquisition pump");
                assertTrue(IslandCommands.mainHolds(source), "Main must already own the golem's original island");
                assertTrue(golem.brainReads > 0, "the retained chest triggered acquisition of the worker's island");
                golem.brainReads = 0;
                switch (change) {
                    case MOVE -> {
                        golem.pos = landing;
                        golem.expectedOwner = destination;
                    }
                    case CHANGE_LEVEL -> golem.transferTo(otherLevel);
                    case REPLACE -> level.visible = replacement;
                    case REMOVE -> {
                        try {
                            removal.set(golem, Entity.RemovalReason.DISCARDED);
                        } catch (IllegalAccessException ex) {
                            throw new AssertionError(ex);
                        }
                    }
                }
                effects.add("command");
                return true;
            }, () -> CopperIslandClaims.onMain(level, golem, () -> {
                assertTrue(IslandCommands.mainHolds(destination));
                effects.add("ai");
            }))));
            assertEquals(change == CopperChange.MOVE, golem.brainReads > 0);
            assertEquals(change == CopperChange.MOVE ? List.of("command", "ai") : List.of("command"), effects);
            assertFalse(source.unitClaim.get());
            assertFalse(destination.unitClaim.get());
        }
    }

    @Test
    void copperEmptyUnownedCellDoesNotNeedMainUntilLoaded() throws Throwable {
        try (Fixture f = new Fixture(CopperLevel.class)) {
            int cellBlocks = 16 << f.runtime.regionizer().grid.shift;
            var domains = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<EpochDomain>();
            domains.put(0L, f.island.domain);
            set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", domains);
            set(RegionizedServer.class, f.runtime, "copperContainers", new CopperIslandClaims());
            Region ownRegion = f.runtime.regionizer().regionForGridKey(0L);
            ownRegion.domain = f.island.domain;
            ownRegion.fullChunkCount.set(1);

            EpochDomain domain = f.island.domain;
            domain.epoch = domain.dispatchedEpoch = domain.entityDispatchCutEpoch = 1L;
            domain.queueOnlyEntityEpoch = domain.islandEntityQueueEpoch = 1L;
            domain.islandEntityQueueBarrier = java.util.concurrent.CompletableFuture.completedFuture(null);

            var unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
            var golem = (ProbeGolem) unsafe.allocateInstance(ProbeGolem.class);
            golem.pos = new BlockPos(cellBlocks - 1, 64, 8);
            golem.brain = (ProbeBrain) unsafe.allocateInstance(ProbeBrain.class);
            set(Entity.class, golem, "level", f.level);

            long nobody = ChunkPos.pack(1, 0);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                RegionWorkerThread self = (RegionWorkerThread) Thread.currentThread();
                boolean claimed = false;
                try {
                    assertTrue(f.island.tryClaimAutonomousWork());
                    claimed = true;
                    f.island.noteClaim("copper-footprint-empty-cell");
                    self.currentDomain = domain;
                    try (var ignored = IslandEntityPhaseScope.enter(f.runtime, f.island)) {
                        assertFalse(CopperContainerFootprint.needsMain(f.runtime, f.island, golem),
                                "absent unowned cell must not force Main");
                        Region unowned = f.runtime.regionizer().regionForGridKey(nobody);
                        assertFalse(CopperContainerFootprint.needsMain(f.runtime, f.island, golem),
                                "unowned cell without loaded chunks must not force Main");
                        unowned.fullChunkCount.set(1);
                        assertTrue(CopperContainerFootprint.needsMain(f.runtime, f.island, golem),
                                "unowned cell with a loaded chunk must force Main");
                        unowned.fullChunkCount.set(0);
                        assertFalse(CopperContainerFootprint.needsMain(f.runtime, f.island, golem),
                                "unloading the unowned cell must clear Main need");
                    }
                } catch (Throwable problem) {
                    failure.set(problem);
                } finally {
                    self.currentDomain = null;
                    if (claimed) {
                        f.island.clearClaim();
                        f.island.unitClaim.set(false);
                    }
                }
            }, "copper-footprint-worker");
            worker.start();
            worker.join(5_000L);
            assertFalse(worker.isAlive());
            if (failure.get() != null) throw failure.get();
        }
    }

    private static final class CopperLevel extends ServerLevel {
        Entity visible;
        private CopperLevel() { super(null, null, null, null, null, null, List.of(), false); }
        @Override public Entity getEntity(int id) { return visible != null && visible.getId() == id ? visible : null; }
    }

    private static final class ProbeBrain extends Brain<CopperGolem> implements CopperContainerFootprint.RetainedTarget {
        BlockPos retained;
        @Override public BlockPos fabrolia$retainedCopperContainerPos() { return retained; }
    }

    private static final class ProbeGolem extends CopperGolem implements CopperContainerFootprint.OpenChest {
        BlockPos pos;
        IslandRegistry.PIsland expectedOwner;
        ProbeBrain brain;
        int brainReads;
        private ProbeGolem() { super(null, null); }
        void transferTo(ServerLevel destination) { setLevel(destination); }
        @Override public BlockPos blockPosition() { return pos; }
        @Override public ChunkPos chunkPosition() { return ChunkPos.containing(pos); }
        @Override public Brain<CopperGolem> getBrain() {
            if (expectedOwner != null) {
                assertTrue(IslandCommands.mainHolds(expectedOwner), "brain read without the current spatial claim");
            }
            ++brainReads;
            return brain;
        }
        @Override public double getAttributeValue(net.minecraft.core.Holder<net.minecraft.world.entity.ai.attributes.Attribute> attribute) {
            return 48;
        }
        @Override public BlockPos fabrolia$openCopperContainerPos() { return null; }
    }

    @Test
    void routedCommandsSeeTheComparatorOnlyUntilItsCollectedTickRuns() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            var ticks = new TickDomainsProductionPathTest.TestLevelTicks<Block>();
            var container = new LevelChunkTicks<Block>();
            var comparator = new BlockPos(2, 64, 1);
            container.schedule(new ScheduledTick<>(Blocks.COMMAND_BLOCK, comparator.west(), 40, TickPriority.NORMAL, 1));
            container.schedule(new ScheduledTick<>(Blocks.COMPARATOR, comparator, 40, TickPriority.NORMAL, 2));
            container.schedule(new ScheduledTick<>(Blocks.COMMAND_BLOCK, comparator.east(), 40, TickPriority.NORMAL, 3));
            ticks.containers.put(0L, container);
            ticks.next.put(0L, 40L);
            var seen = new java.util.ArrayList<Boolean>();
            var failure = new AtomicReference<Throwable>();
            var command = new CommandBlock(null, "execute in minecraft:overworld run setblock 1 64 1 redstone_block");
            runOnIsland(f, "scheduled commands", 40, () -> {
                ScheduledTickSliceRegistryTest.runSliceCaptured(ticks, LongArrayList.of(0L), 40, (pos, type) -> {
                    if (type == Blocks.COMMAND_BLOCK) {
                        IslandCommands.routeCommandBlock(command, f.level, () -> {
                            assertSame(f.main, Thread.currentThread());
                            seen.add(IslandScheduledTicks.willTickCollected(ticks, comparator, Blocks.COMPARATOR));
                            return true;
                        });
                    }
                }, failure);
                return true;
            }, null);
            assertNull(failure.get());
            assertEquals(List.of(true, false), seen);
            assertNull(IslandScheduledTicks.willTickCollected(ticks, comparator, Blocks.COMPARATOR));
        }
    }

    private static boolean routeFromIslandUnit(Fixture f, String command,
                                               java.util.function.BooleanSupplier body) throws Exception {
        return routeFromIslandUnit(f, command, 0L, body);
    }

    /** Routes {@code command} (null: an escalated function line) from an island
     *  unit at {@code unitGameTime} (0: no published unit time) on the pool's
     *  worker while this (Main) thread pumps the scheduled routed drains. */
    private static boolean routeFromIslandUnit(Fixture f, String command, long unitGameTime,
                                               java.util.function.BooleanSupplier body) throws Exception {
        return routeFromIslandUnit(f, command, unitGameTime, body, null);
    }

    private static boolean routeFromIslandUnit(Fixture f, String command, long unitGameTime,
                                               java.util.function.BooleanSupplier body, Runnable waitingMainTurn) throws Exception {
        return routeFromIslandUnit(f, command == null ? null : new CommandBlock(null, command), unitGameTime, body,
                waitingMainTurn);
    }

    /** As above, for a given command block ({@code null}: an escalated function line). */
    private static boolean routeFromIslandUnit(Fixture f, CommandBlock block, long unitGameTime,
                                               java.util.function.BooleanSupplier body, Runnable waitingMainTurn) throws Exception {
        String command = block == null ? null : block.getCommand();
        return runOnIsland(f, command, unitGameTime, () -> command == null
                ? IslandCommands.routeFencedIslandBody(f.runtime, f.island, "routed-clock-regression", body)
                : IslandCommands.routeCommandBlock(block, f.level, body), waitingMainTurn);
    }

    private static boolean runOnIsland(Fixture f, String command, long unitGameTime,
                                       java.util.function.BooleanSupplier work, Runnable waitingMainTurn) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Boolean> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        assertTrue(f.pool.enqueueUnit(() -> {
            RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
            boolean claimed = false;
            try {
                assertTrue(f.island.tryClaimAutonomousWork());
                claimed = true;
                f.island.noteClaim("routed-command-regression");
                f.island.domain.unitGameTime = unitGameTime;
                worker.currentDomain = f.island.domain;
                result.set(work.getAsBoolean());
            } catch (Throwable problem) {
                failure.set(problem);
            } finally {
                f.island.domain.unitGameTime = 0L;
                worker.currentDomain = null;
                if (claimed) {
                    f.island.clearClaim();
                    f.island.unitClaim.set(false);
                }
                done.countDown();
            }
        }));
        if (waitingMainTurn != null) {
            await(f.published, "the worker did not publish its routed command");
            waitingMainTurn.run();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!done.await(1, TimeUnit.MILLISECONDS)) {
            for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
            assertTrue(System.nanoTime() < deadline, () -> "routed '" + command + "' did not complete");
        }
        if (failure.get() != null) {
            throw new AssertionError("routed '" + command + "' failed", failure.get());
        }
        return result.get();
    }

    @Test
    void parkedCoordinatorLendsItsChestClaimAndKeepsTheVanillaCommandBlockEnvelope() throws Throwable {
        try (Fixture f = new Fixture(CommandLevel.class)) {
            CommandLevel level = (CommandLevel) f.level;
            level.rules = new GameRules(FeatureFlagSet.of());
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
            Entity target = (Entity) unsafe.allocateInstance(ArmorStand.class);
            set(Entity.class, target, "tags", new HashSet<String>());
            set(Entity.class, target, "level", level);
            set(Entity.class, target, "position", Vec3.ZERO);
            // 26.4: Commands builds its ParseBox from a registration callback (and sets
            // vanilla's result consumer itself); 26.3 took a reflected dispatcher.
            Commands commands = new Commands(TagCommand::register);
            installCommands(f.server, commands);
            f.runtime.islandRegistry.applyRebuildCells(List.of(LongArrayList.of(0L), LongArrayList.of(3L)), 17L);
            IslandRegistry.PIsland chest = f.runtime.islandRegistry.byCell(3L);
            chest.level = f.level;

            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            f.pool.start();
            try {
                assertTrue(f.pool.enqueueUnit(() -> {
                    RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                    boolean claimed = false;
                    try (var window = new CopperIslandClaims.Window(f.island, false)) {
                        assertTrue(f.island.tryClaimAutonomousWork());
                        claimed = true;
                        f.island.noteClaim("command-envelope-regression");
                        worker.currentDomain = f.island.domain;
                        assertTrue(window.test(chest));
                        assertTrue(CopperIslandClaims.ownsExtra(chest, f.island));
                        CommandBlock disabled = new CommandBlock(target, "tag @s add disabled");
                        disabled.setSuccessCount(7);
                        assertTrue(executeBlock(f, disabled));
                        assertFalse(target.entityTags().contains("disabled"));
                        assertEquals(0, disabled.getSuccessCount());
                        assertFalse(executeBlock(f, disabled),
                                "the same command block cannot execute twice in one tick");
                        assertTrue(executeBlock(f,
                                new CommandBlock(target, "effect give @s minecraft:speed")));

                        level.commandBlocksEnabled = true;
                        CommandBlock noOp = new CommandBlock(target, "tag @s remove missing");
                        assertTrue(executeBlock(f, noOp),
                                "valid no-op must allow the next unconditional chain block");
                        assertEquals(0, noOp.getSuccessCount());
                        CommandBlock next = new CommandBlock(target, "tag @s add reached");
                        assertTrue(executeBlock(f, next));
                        assertTrue(target.entityTags().contains("reached"));
                        assertEquals(1, next.getSuccessCount(),
                                "vanilla success callbacks must update comparator/conditional state");
                        assertFalse(executeBlock(f, next));
                        assertTrue(CopperIslandClaims.ownsExtra(chest, f.island));
                        assertEquals(17L, chest.logicalTick, "lending a claim never ticks that island");
                    } catch (Throwable problem) {
                        failure.set(problem);
                    } finally {
                        worker.currentDomain = null;
                        if (claimed) {
                            f.island.clearClaim();
                            f.island.unitClaim.set(false);
                        }
                        done.countDown();
                    }
                }));
                withPoolDeadline(f, () -> {
                    while (!done.await(1, TimeUnit.MILLISECONDS)) {
                        for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
                    }
                });
                assertNull(failure.get(), () -> "command envelope failed: " + failure.get());
            } finally {
                if (done.getCount() != 0) {
                    Throwable cancelled = new AssertionError("command envelope fixture cancelled");
                    f.pool.publishFatalFailure(cancelled);
                    IslandCommands.cancelFailedGeneration(cancelled);
                }
                f.pool.stop();
            }
        }
    }

    /** Bypasses resource reload: only the command dispatcher is needed by this fixture. */
    private static void installCommands(MinecraftServer server, Commands commands) throws Exception {
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
        var managers = (ReloadableServerResources) unsafe.allocateInstance(ReloadableServerResources.class);
        set(ReloadableServerResources.class, managers, "commands", commands);
        // 26.4: a command parses in ParseContext.of(source), which reads the server's
        // reloaded registries (filtered by the level's enabled features).
        set(ReloadableServerResources.class, managers, "fullRegistryHolder",
                new net.minecraft.server.ReloadableServerRegistries.Holder(
                        net.minecraft.data.registries.VanillaRegistries.createWorldLookup()));
        Field resources = MinecraftServer.class.getDeclaredField("resources");
        resources.setAccessible(true);
        var constructor = resources.getType().getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        resources.set(server, constructor.newInstance(null, managers));
    }

    private static boolean executeBlock(Fixture fixture, CommandBlock block) {
        return IslandCommands.routeCommandBlock(block, fixture.level, () -> {
            assertSame(fixture.main, Thread.currentThread());
            assertTrue(fixture.runtime.currentThreadHoldsAllClaims());
            return block.performCommand(fixture.level);
        });
    }

    private static final class CommandBlock extends BaseCommandBlock {
        private final Entity target;

        CommandBlock(Entity target, String command) {
            this.target = target;
            setCommand(command);
            setTrackOutput(false);
        }

        @Override
        public void onUpdated(ServerLevel level) {}

        @Override
        public boolean isValid() { return true; }

        @Override
        public CommandSourceStack createCommandSourceStack(ServerLevel level, CommandSource source) {
            return new CommandSourceStack(source, Vec3.ZERO, Vec2.ZERO, level,
                    PermissionSet.ALL_PERMISSIONS, level.getServer(), target);
        }
    }

    /** Only environmental inputs are substituted; command parsing/execution stays vanilla. */
    private static final class CommandLevel extends ServerLevel {
        GameRules rules;
        TestRaids raids;
        boolean commandBlocksEnabled;

        private CommandLevel() {
            super(null, null, null, null, null, null, List.of(), false);
            throw new AssertionError("allocated without starting a world");
        }

        @Override
        public long getGameTime() { return 10L; }

        @Override
        public boolean isCommandBlockEnabled() { return commandBlocksEnabled; }

        // 26.4: ParseContext.of(source) reads the level's enabled features.
        @Override
        public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }

        @Override
        public GameRules getGameRules() { return rules; }

        @Override
        public net.minecraft.world.entity.raid.Raids getRaids() { return raids; }
    }

    private static void exercise(RuntimeException commandFailure) throws Exception {
        try (Fixture f = new Fixture()) {
            CountDownLatch workerEntered = new CountDownLatch(1);
            CountDownLatch publishCommand = new CountDownLatch(1);
            CountDownLatch workerDone = new CountDownLatch(1);
            CountDownLatch scenarioDone = new CountDownLatch(1);
            AtomicReference<Boolean> result = new AtomicReference<>();
            AtomicReference<Throwable> workerFailure = new AtomicReference<>();
            AtomicReference<Throwable> mainFailure = new AtomicReference<>();
            AtomicBoolean prepared = new AtomicBoolean();
            AtomicReference<TickTask> workerWake = new AtomicReference<>();
            AtomicBoolean timedOut = new AtomicBoolean();
            List<String> effects = new CopyOnWriteArrayList<>();
            RegionizedTaskQueue nextUnit = new RegionizedTaskQueue();
            AssertionError timeout = new AssertionError(
                    "Main preparation waited for an entered worker whose real routed receipt requires Main");
            Thread watchdog = new Thread(() -> {
                try {
                    if (!scenarioDone.await(5, TimeUnit.SECONDS)) {
                        timedOut.set(true);
                        f.pool.publishFatalFailure(timeout);
                        publishCommand.countDown();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }, "preparation-route-watchdog");
            watchdog.setDaemon(true);
            // Vanilla execute() may run a submitted body inline on the caller after stop.
            set(MinecraftServer.class, f.server, "stopped", true);
            f.pool.start();
            watchdog.start();
            try {
                assertTrue(f.pool.enqueueUnit(() -> {
                    RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                    boolean claimed = false;
                    try {
                        assertTrue(f.island.tryClaimAutonomousWork());
                        claimed = true;
                        f.island.noteClaim("preparation-route-regression");
                        worker.currentDomain = f.island.domain;
                        workerEntered.countDown();
                        await(publishCommand, "worker publication was never released");
                        result.set(IslandCommands.routeCommandBlock(new CommandBlock(null, "say preparation regression"),
                                f.level, () -> {
                                    assertSame(Thread.currentThread(), f.main,
                                            "the original nonlocal command must execute on physical Main");
                                    assertTrue(f.pool.mayServiceDetachedTransfers(),
                                            "command execution requires the preparation pause intent to unwind");
                                    assertTrue(f.runtime.currentThreadHoldsAllClaims());
                                    assertTrue(IslandCommands.fenceWindowHeld());
                                    assertFalse(prepared.get(), "preparation overtook an entered command");
                                    effects.add("command");
                                    if (commandFailure != null) throw commandFailure;
                                    return false;
                                }));
                        effects.add("receipt");
                    } catch (Throwable failure) {
                        workerFailure.set(failure);
                    } finally {
                        worker.currentDomain = null;
                        if (claimed) {
                            f.island.clearClaim();
                            f.island.unitClaim.set(false);
                        }
                        workerDone.countDown();
                    }
                }));
                await(workerEntered, "the actual pool step never entered");
                nextUnit.submit(regionalTask(f.pool, () -> effects.add("next-first")));
                nextUnit.submit(regionalTask(f.pool, () -> effects.add("next-second")));
                // The sole worker is inside its unit. Only pause progress can consume
                // this Main-only root, so publication happens strictly after request.
                assertTrue(f.pool.enqueueGlobalMainOnly(() -> {
                    assertFalse(f.pool.mayServiceDetachedTransfers(),
                            "late-publication latch must run inside the pause request");
                    publishCommand.countDown();
                    await(f.published, "the worker did not publish its causal Main receipt");
                    workerWake.set(f.tasks.element());
                    assertTrue(effects.isEmpty(), "the stopped server cannot enter the command on its worker");
                }));
                assertTrue(RegionalPlayerEntityTicksV2.schedulerLifecycleTransitionAllowed(f.server),
                        "fixture Main must be at a physically completed server-tick boundary");
                if (!RegionScheduler.pauseMainPreparationTurn()) {
                    assertFalse(f.pool.ownsPausedExactTurn(Thread.currentThread()));
                    // A deferred attempt must return all ownership. Only the ordinary
                    // outer Main turn, never the pause progress hook, drains this queue.
                    assertTrue(f.pool.mayServiceDetachedTransfers());
                    for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
                    await(workerDone, "routed command failed to release its entered worker");
                    assertTrue(RegionScheduler.pauseMainPreparationTurn());
                }
                assertTrue(f.pool.ownsPausedExactTurn(Thread.currentThread()));
                assertEquals(0L, workerDone.getCount(),
                        "preparation may proceed only after the command and entered unit finish");
                assertEquals(List.of("command", "receipt"), effects,
                        "preparation must retain queued next-unit regional mutations");
                prepared.set(true);
                effects.add("preparation");
                RegionScheduler.resumeExactPlayerTurn();
                nextUnit.drain(Integer.MAX_VALUE);
                AtomicBoolean nextEntered = new AtomicBoolean();
                IslandCommands.enqueueFencedBody(() -> nextEntered.set(true));
                workerWake.get().run();
                assertFalse(nextEntered.get(), "a parked command's old wake must not drain a later receipt");
                IslandCommands.drainRoutedBatch();
                assertTrue(nextEntered.get());
            } catch (Throwable failure) {
                mainFailure.set(failure);
            } finally {
                publishCommand.countDown();
                if (f.pool.ownsPausedExactTurn(Thread.currentThread())) {
                    try {
                        RegionScheduler.resumeExactPlayerTurn();
                    } catch (Throwable cleanup) {
                        mainFailure.compareAndSet(null, cleanup);
                    }
                }
                if (mainFailure.get() != null) {
                    f.pool.publishFatalFailure(mainFailure.get());
                    mainFailure.set(IslandCommands.cancelFailedGeneration(mainFailure.get()));
                }
                // Cancel retained receipts without entering their future-unit bodies.
                for (Runnable task; (task = nextUnit.poll()) != null;) {
                    ((RegionTaskFanIn.CancellableQueueEntry) task).cancelQueuedBeforeStart();
                }
                scenarioDone.countDown();
                watchdog.join(2_000L);
                await(workerDone, "fail-stop cleanup did not release the actual pool worker");
                try {
                    f.pool.stop();
                } catch (Throwable cleanup) {
                    if (cleanup != mainFailure.get()) throw new AssertionError("unexpected pool cleanup failure", cleanup);
                }
            }
            assertFalse(timedOut.get(), timeout.getMessage());
            assertFalse(IslandCommands.hasRoutedPending(), "the routed receipt must reach a terminal state");
            if (commandFailure != null) {
                assertSame(commandFailure, mainFailure.get());
                assertSame(commandFailure, workerFailure.get());
                assertNull(result.get(), "a failed command cannot manufacture a boolean result");
                assertFalse(prepared.get());
                assertEquals(List.of("command"), effects);
            } else {
                assertNull(mainFailure.get(), "physical Main failed before preparation completed");
                assertNull(workerFailure.get(), "the routed worker must complete normally");
                assertEquals(Boolean.FALSE, result.get());
                assertEquals(List.of("command", "receipt", "preparation", "next-first", "next-second"), effects);
            }
        }
    }

    static final class Fixture implements AutoCloseable {
        final Thread main = Thread.currentThread();
        final RegionWorkerPool pool;
        final CountDownLatch published = new CountDownLatch(1);
        final ConcurrentLinkedQueue<TickTask> tasks = new ConcurrentLinkedQueue<>() {
            @Override
            public boolean add(TickTask task) {
                boolean added = super.add(task);
                published.countDown();
                return added;
            }
        };
        final MinecraftServer server;
        final ServerLevel level;
        final RegionizedServer runtime;
        final IslandRegistry.PIsland island;
        final List<IslandRegistry.PIsland> extra;
        final Map<ServerLevel, RegionizedServer> levels;
        final Object previousPool = get(RegionScheduler.class, null, "pool");
        final Object previousActive = get(RegionScheduler.class, null, "active");
        final Object previousFailure = get(RegionScheduler.class, null, "orphanFatalFailure");
        final Object previousServer = get(ParallelProcessor.class, null, "server");
        final Object previousSchedulerServer = get(RegionScheduler.class, null, "server");
        final boolean previousThreading = FabroliaConfig.enableRegionThreading;

        Fixture() throws Exception {
            this(ServerLevel.class);
        }

        @SuppressWarnings("unchecked")
        Fixture(Class<? extends ServerLevel> levelClass) throws Exception {
            this(levelClass, 1);
        }

        Fixture(Class<? extends ServerLevel> levelClass, int workers) throws Exception {
            this(levelClass, workers, new long[0]);
        }

        /** {@code extraCells}: one more single-cell island per key ({@link #extra}). */
        @SuppressWarnings("unchecked")
        Fixture(Class<? extends ServerLevel> levelClass, int workers, long[] extraCells) throws Exception {
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
            server = (MinecraftServer) unsafe.allocateInstance(com.axalotl.fabrolia.common.regions.TestDedicatedServer.class);
            pool = new RegionWorkerPool(workers);
            set(MinecraftServer.class, server, "tickRateManager",
                    new net.minecraft.server.ServerTickRateManager(server));
            level = (ServerLevel) unsafe.allocateInstance(levelClass);
            runtime = (RegionizedServer) unsafe.allocateInstance(RegionizedServer.class);
            set(MinecraftServer.class, server, "serverThread", main);
            // There are no chunk-main queues/world ticks in this focused fixture.
            set(MinecraftServer.class, server, "levels", Map.of());
            set(BlockableEventLoop.class, server, "pendingRunnables", tasks);
            set(ServerLevel.class, level, "server", server);
            set(RegionizedServer.class, runtime, "level", level);
            set(RegionizedServer.class, runtime, "regionizer",
                    new ThreadedRegionizer(level, new RegionGrid(RegionGrid.DEFAULT_SHIFT)));
            IslandRegistry registry = new IslandRegistry();
            java.util.ArrayList<LongArrayList> cells = new java.util.ArrayList<>();
            cells.add(new LongArrayList(new long[]{0L}));
            for (long cell : extraCells) cells.add(new LongArrayList(new long[]{cell}));
            registry.applyRebuildCells(cells, 0L);
            island = registry.byCell(0L);
            island.level = level;
            java.util.ArrayList<IslandRegistry.PIsland> more = new java.util.ArrayList<>();
            for (long cell : extraCells) {
                IslandRegistry.PIsland other = registry.byCell(cell);
                other.level = level;
                more.add(other);
            }
            extra = List.copyOf(more);
            set(RegionizedServer.class, runtime, "islandRegistry", registry);
            runtime.asyncActive = true;
            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, null, "PER_LEVEL");
            levels.put(level, runtime);
            set(ParallelProcessor.class, null, "server", server);
            set(RegionScheduler.class, null, "server", server);
            set(RegionScheduler.class, null, "pool", pool);
            set(RegionScheduler.class, null, "active", true);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
            // Keep the unrelated color-heal drive inert, as in SprintRoutedCommandPumpTest.
            FabroliaConfig.enableRegionThreading = false;
        }

        @Override
        public void close() throws Exception {
            try {
                IslandCommands.releaseAllExcept();
                if (pool.isRunning() && !pool.isTerminated()) {
                    Throwable failure = pool.fatalFailureOrNull();
                    if (failure == null) pool.stop();
                    else assertSame(failure, assertThrows(Throwable.class, pool::stop));
                }
            } finally {
                tasks.clear();
                levels.remove(level, runtime);
                set(ParallelProcessor.class, null, "server", previousServer);
                set(RegionScheduler.class, null, "server", previousSchedulerServer);
                set(RegionScheduler.class, null, "pool", previousPool);
                set(RegionScheduler.class, null, "active", previousActive);
                set(RegionScheduler.class, null, "orphanFatalFailure", previousFailure);
                FabroliaConfig.enableRegionThreading = previousThreading;
            }
        }
    }

    private static Runnable regionalTask(RegionWorkerPool pool, Runnable body) throws Exception {
        return RegionWorkerPoolTestAccess.reserveExternalTask(pool, body);
    }

    static void await(CountDownLatch latch, String message) {
        try {
            assertTrue(latch.await(2, TimeUnit.SECONDS), message);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}

package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;

/** Actual block-event callbacks and the 26.3 native drain, with chunk gates stubbed. */
@Isolated
class BlockEventPendingParityTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void native26_3RetainsPendingDedupAndCancellationUntilRemoveFirst() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.level.nativeQueue = true;
            f.post(0);
            f.post(1);
            f.level.callback = event -> { if (event.paramA() == 0) f.post(1); };
            f.drainNative();
            assertEquals(List.of(0, 1), f.level.ran);
            f.level.ran.clear();
            f.post(0);
            f.post(1);
            f.level.callback = event -> { if (event.paramA() == 0) f.clear(1); };
            f.drainNative();
            assertEquals(List.of(0), f.level.ran);
        }
    }

    @Test
    void fifoWavesRespectCancelledRootsDuplicatesAndReposts() throws Exception {
        try (Fixture f = new Fixture(true)) {
            List<Integer> waves = new ArrayList<>();
            f.post(0);
            f.post(1);
            f.post(2);
            f.level.callback = event -> {
                waves.add(f.island.eventWave());
                switch (event.paramA()) {
                    case 0 -> {
                        f.post(2); // duplicate of a pending root
                        f.post(3);
                        f.clear(1);
                        f.clear(3); // cancelling the tail must not shorten the root wave
                        f.post(1);
                    }
                    case 2 -> f.post(4);
                    case 1 -> f.post(5);
                }
            };
            f.drain();
            f.post(6);
            f.drain();
            assertEquals(List.of(0, 2, 1, 4, 5, 6), f.level.ran);
            assertEquals(List.of(0, 0, 1, 1, 2, 0), waves);
        }
    }

    @Test
    void mainCallbackCannotDuplicateThePendingSuffix() throws Exception { duplicate(false); }

    @Test
    void islandCallbackCannotDuplicateThePendingSuffix() throws Exception { duplicate(true); }

    private static void duplicate(boolean island) throws Exception {
        try (Fixture f = new Fixture(island)) {
            f.post(0);
            f.post(1);
            f.level.callback = event -> {
                assertFalse(Thread.holdsLock(f.level.queueLock), "callbacks must hold no queue lock");
                if (event.paramA() == 0) f.post(1);
            };
            f.drain();
            assertEquals(List.of(0, 1), f.level.ran);
            assertTrue(f.level.pending.isEmpty());
        }
    }

    @Test
    void mainCallbackCanCancelThePendingSuffix() throws Exception { cancellation(false, false); }

    @Test
    void islandCallbackCanCancelThePendingSuffix() throws Exception { cancellation(true, false); }

    @Test
    void mainCancellationThenEqualRepostRunsExactlyOneSuccessor() throws Exception { cancellation(false, true); }

    @Test
    void islandCancellationThenEqualRepostRunsExactlyOneSuccessor() throws Exception { cancellation(true, true); }

    private static void cancellation(boolean island, boolean repost) throws Exception {
        try (Fixture f = new Fixture(island)) {
            f.post(0);
            f.post(1);
            f.level.callback = event -> {
                if (event.paramA() == 0) {
                    f.clear(1);
                    if (repost) f.post(1);
                }
            };
            f.drain();
            assertEquals(repost ? List.of(0, 1) : List.of(0), f.level.ran);
            assertTrue(f.level.pending.isEmpty());
        }
    }

    @Test
    void alreadyDequeuedEventMayBePostedAgainAtTheTail() throws Exception {
        for (boolean island : List.of(false, true)) {
            try (Fixture f = new Fixture(island)) {
                f.post(0);
                f.post(1);
                f.level.callback = event -> {
                    if (event.paramA() == 0 && f.level.ran.size() == 1) f.post(0);
                };
                f.drain();
                assertEquals(List.of(0, 1, 0), f.level.ran);
            }
        }
    }

    @Test
    void islandStashAndSharedQueueRetainOneCanonicalPendingIdentity() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.post(1);
            assertTrue(IslandBlockEvents.runPartitioned(f.level));
            assertEquals(1, f.island.eventStashDepths()[0]);
            assertFalse(IslandBlockEvents.enqueue(f.level, f.event(1)), "stash must still dedup a Main post");
            assertTrue(f.level.events.isEmpty());
            f.clear(1);
            assertEquals(0, f.island.eventStashDepths()[0]);
            f.drain();
            assertTrue(f.level.ran.isEmpty());
        }
    }

    @Test
    void claimOwnedMainPostFollowsThePreviousUnitTailBeforeScheduledPosts() throws Exception {
        try (Fixture f = new Fixture(true)) {
            java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                    new java.util.concurrent.atomic.AtomicReference<>();
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                try { f.post(0); } catch (Throwable thrown) { failure.set(thrown); }
            }, "block-event-unit-tail");
            worker.currentDomain = f.island.domain;
            worker.start();
            worker.join(3_000);
            assertFalse(worker.isAlive());
            assertNull(failure.get());

            setAllClaimsOwner(f.runtime, Thread.currentThread());
            f.post(1); // A later lever/command mutation between island units.
            assertFalse(IslandBlockEvents.enqueue(f.level, f.event(1)), "next-unit FIFO retains dedup");
            assertTrue(f.level.events.isEmpty(), "owned Main posts must not wait for a Main tick");
            assertTrue(IslandBlockEvents.runPartitioned(f.level));
            IslandBlockEvents.beginUnitCapture(f.island);
            try {
                f.post(2); // Scheduled phase of the next island unit.
                IslandBlockEvents.runIslandEvents(f.runtime, f.island, f.island.domain);
            } finally {
                IslandBlockEvents.endUnitCapture(f.level);
                field(RegionizedServer.class, "mainAllClaimsOwnership").set(f.runtime, null);
            }
            assertEquals(List.of(0, 1, 2), f.level.ran);
            assertTrue(f.level.pending.isEmpty());
        }
    }

    @Test
    void anotherThreadsClaimReceiptCannotRouteMainPostsDirectly() throws Exception {
        try (Fixture f = new Fixture(true)) {
            setAllClaimsOwner(f.runtime, new Thread("foreign-claim-owner"));
            f.post(1);
            assertEquals(1, f.level.events.size());
            assertArrayEquals(new int[]{0, 0}, f.island.eventStashDepths());
            field(RegionizedServer.class, "mainAllClaimsOwnership").set(f.runtime, null);
            f.drain();
            assertEquals(List.of(1), f.level.ran);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replayedEventsFollowTheCellThatChangedOwners(boolean split) throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.enableTopology();
            f.fullCell(0, true);
            f.fullCell(4, true);
            f.fullCell(5, true);
            if (split) f.fullCell(2, true);
            f.runtime.rebuildIslandsIfDirty();
            IslandRegistry.PIsland old = f.runtime.islandOwnerOfChunk(0L);
            assertNotNull(old);

            // An older island admission, followed by deferred neighbor-like callbacks during the cut.
            f.post(0);
            IslandBlockEvents.runPartitioned(f.level);
            f.runtime.deferCrossRegion(() -> {
                f.post(1);
                f.post(2);
                f.clear(1);
                f.post(1);
            }, f.event(0).pos());
            f.fullCell(2, !split);
            f.level.fabricatedGameTime += 100; // expire the lazy topology delay for the split
            f.runtime.rebuildIslandsIfDirty();

            IslandRegistry.PIsland newOwner = f.runtime.islandOwnerOfChunk(0L);
            assertNotNull(newOwner);
            assertNotSame(old, newOwner);
            assertEquals(!split, old.retired);
            IslandBlockEvents.runIslandEvents(f.runtime, newOwner, newOwner.domain);
            assertEquals(List.of(0, 2, 1), f.level.ran,
                    "the new owner must drain replayed events in FIFO order, with cancelled admissions omitted");
            assertTrue(IslandBlockEvents.enqueue(f.level, f.event(1)), "a drained event can be admitted again");
            IslandBlockEvents.runPartitioned(f.level);
            IslandBlockEvents.runIslandEvents(f.runtime, newOwner, newOwner.domain);
            assertEquals(List.of(0, 2, 1, 1), f.level.ran);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMigrationPostCannotOvertakeAnOlderSharedEvent(boolean partitionBeforeDrain) throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.enableTopology();
            f.fullCell(0, true);
            f.fullCell(4, true);
            f.runtime.rebuildIslandsIfDirty();
            long chunk = ChunkPos.pack(2 << 3, 0);
            Region bridge = f.runtime.regionizer().regionForChunk(chunk);
            BlockPos pos = new BlockPos(256, 64, 0);
            assertNull(f.runtime.islandOwnerOfChunk(chunk));
            f.level.blockEvent(pos, f.level.block, 1, 0);
            bridge.queue().submit(() -> f.level.blockEvent(pos, f.level.block, 2, 0));

            f.fullCell(2, true);
            f.runtime.rebuildIslandsIfDirty();
            IslandRegistry.PIsland adopted = f.runtime.islandOwnerOfChunk(chunk);
            assertNotNull(adopted);
            if (!partitionBeforeDrain) IslandBlockEvents.runIslandEvents(f.runtime, adopted, adopted.domain);
            f.level.blockEvent(pos, f.level.block, 3, 0);
            IslandBlockEvents.runPartitioned(f.level);
            IslandBlockEvents.runIslandEvents(f.runtime, adopted, adopted.domain);
            assertEquals(List.of(1, 2, 3), f.level.ran,
                    "the migrated event must follow the older shared event and precede a later shared post");
        }
    }

    private static void setAllClaimsOwner(RegionizedServer runtime, Thread owner) throws Exception {
        Class<?> type = Class.forName(RegionizedServer.class.getName() + "$MainAllClaimsOwnership");
        var constructor = type.getDeclaredConstructor(Object.class, Thread.class, boolean.class);
        constructor.setAccessible(true);
        field(RegionizedServer.class, "mainAllClaimsOwnership")
                .set(runtime, constructor.newInstance(new Object(), owner, false));
    }

    @Test
    void nonTickableEventsRemainDedupedAndRunOnceWhenTheirGateOpens() throws Exception {
        for (boolean island : List.of(false, true)) {
            try (Fixture f = new Fixture(island)) {
                f.level.tickable = false;
                f.post(1);
                f.drain();
                assertTrue(f.level.ran.isEmpty());
                assertEquals(1, f.level.pending.size());
                assertFalse(IslandBlockEvents.enqueue(f.level, f.event(1)));
                f.level.tickable = true;
                f.drain();
                assertEquals(List.of(1), f.level.ran);
                assertTrue(f.level.pending.isEmpty());
            }
        }
    }

    @Test
    void heldHeadCannotOvertakeThePreviousTailAtMainPartition() throws Exception {
        for (boolean repost : List.of(false, true)) {
            try (Fixture f = new Fixture(true)) {
                routed(f.island, () -> f.post(0)); // Tail of the previous unit.
                IslandBlockEvents.beginUnitCapture(f.island);
                try {
                    f.post(1);
                    f.post(2);
                } finally {
                    IslandBlockEvents.endUnitCapture(f.level); // Scheduled admission refused.
                }
                assertTrue(IslandBlockEvents.runPartitioned(f.level));
                assertFalse(IslandBlockEvents.enqueue(f.level, f.event(1)));
                IslandBlockEvents.beginUnitCapture(f.island);
                try {
                    if (repost) {
                        f.clear(1);
                        f.post(1);
                    }
                    f.post(3);
                    IslandBlockEvents.runIslandEvents(f.runtime, f.island, f.island.domain);
                } finally {
                    IslandBlockEvents.endUnitCapture(f.level);
                }
                assertEquals(repost ? List.of(0, 2, 1, 3) : List.of(0, 1, 2, 3), f.level.ran);
                assertTrue(f.level.pending.isEmpty());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aHeldHeadStaysBetweenOlderAndNewerSharedPosts(boolean repost) throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.post(0);
            routed(f.island, () -> f.post(1));
            IslandBlockEvents.beginUnitCapture(f.island);
            try { f.post(2); } finally { IslandBlockEvents.endUnitCapture(f.level); }
            f.post(3);
            if (repost) {
                f.clear(2);
                f.post(2);
            }
            f.drain();
            assertEquals(repost ? List.of(0, 1, 3, 2) : List.of(0, 1, 2, 3), f.level.ran);
            assertTrue(f.level.pending.isEmpty());
        }
    }

    @Test
    void aMergeKeepsHeldHeadsInAdmissionOrderRatherThanOwnerOrder() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.enableTopology();
            f.fullCell(0, true);
            f.fullCell(4, true);
            f.runtime.rebuildIslandsIfDirty();
            var owners = f.runtime.islandRegistry.islands().iterator();
            var later = owners.next();
            var earlier = owners.next();
            for (var owner : List.of(earlier, later)) {
                int x = (int) owner.cells.iterator().nextLong() * 128;
                IslandBlockEvents.beginUnitCapture(owner);
                try {
                    f.level.blockEvent(new BlockPos(x, 64, 0), f.level.block, owner == earlier ? 1 : 2, 0);
                } finally {
                    IslandBlockEvents.endUnitCapture(f.level);
                }
            }
            f.fullCell(2, true);
            f.runtime.rebuildIslandsIfDirty();
            var merged = f.runtime.islandOwnerOfChunk(0L);
            assertSame(merged, f.runtime.islandOwnerOfChunk(ChunkPos.pack(4 << 3, 0)));
            IslandBlockEvents.runPartitioned(f.level);
            IslandBlockEvents.runIslandEvents(f.runtime, merged, merged.domain);
            assertEquals(List.of(1, 2), f.level.ran);
            assertTrue(f.level.pending.isEmpty());
        }
    }

    @Test
    void aRetiringOwnerReturnsItsHeldHeadBeforeALaterSharedPost() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.enableTopology();
            f.fullCell(0, true);
            f.runtime.rebuildIslandsIfDirty();
            var old = f.runtime.islandOwnerOfChunk(0L);
            IslandBlockEvents.beginUnitCapture(old);
            try { f.post(1); } finally { IslandBlockEvents.endUnitCapture(f.level); }
            f.post(2);
            f.fullCell(0, false);
            f.level.fabricatedGameTime += 100;
            f.runtime.rebuildIslandsIfDirty();
            assertNull(f.runtime.islandOwnerOfChunk(0L));
            f.drain();
            assertEquals(List.of(1, 2), f.level.ran);
            assertTrue(f.level.pending.isEmpty());
        }
    }

    @Test
    void abortedCaptureRetainsItsUnconsumedRolloverExactlyOnce() throws Exception {
        try (Fixture f = new Fixture(true)) {
            IslandBlockEvents.beginUnitCapture(f.island);
            try { f.post(1); } finally { IslandBlockEvents.endUnitCapture(f.level); }
            assertEquals(1, f.level.pending.size());
            assertFalse(IslandBlockEvents.enqueue(f.level, f.event(1)));
            f.drain();
            assertEquals(List.of(1), f.level.ran);
        }
    }

    @Test
    void cancellationAlsoRemovesLaterPhaseNextUnitEvents() throws Exception {
        try (Fixture f = new Fixture(true)) {
            java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                    new java.util.concurrent.atomic.AtomicReference<>();
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                try { f.post(1); } catch (Throwable thrown) { failure.set(thrown); }
            }, "next-unit-block-event");
            worker.currentDomain = f.island.domain;
            worker.start();
            worker.join(3_000);
            assertFalse(worker.isAlive());
            assertNull(failure.get());
            assertEquals(1, f.island.eventStashDepths()[1]);
            assertFalse(IslandBlockEvents.enqueue(f.level, f.event(1)));
            f.clear(1);
            assertEquals(0, f.island.eventStashDepths()[1]);
            f.drain();
            assertTrue(f.level.ran.isEmpty());
        }
    }

    /** FIX11 d12: a routed body runs on Main while its island's coordinator is parked inside
     *  the unit; its post for the island's own position joins the open unit capture, so the
     *  unit's own drain runs it (vanilla: the same tick's runBlockEvents). */
    @Test
    void routedBodyPostJoinsTheOwnersOpenUnitCapture() throws Exception {
        try (Fixture f = new Fixture(true)) {
            IslandBlockEvents.beginUnitCapture(f.island);
            try {
                routed(f.island, () -> f.post(1));
                assertTrue(f.level.events.isEmpty(), "an own-position routed post bypasses the shared set");
                assertEquals(0, f.island.eventStashDepths()[1], "the capture is open: not the next unit");
                IslandBlockEvents.runIslandEvents(f.runtime, f.island, f.island.domain);
                assertEquals(List.of(1), f.level.ran);
            } finally {
                IslandBlockEvents.endUnitCapture(f.level);
            }
            assertTrue(f.level.pending.isEmpty());
        }
    }

    /** FIX11 d12: after the capture closed (vanilla: a post after runBlockEvents) the routed
     *  post waits for the island's next unit, never for Main's partition. */
    @Test
    void routedBodyPostAfterTheCaptureClosedJoinsTheNextUnit() throws Exception {
        try (Fixture f = new Fixture(true)) {
            IslandBlockEvents.beginUnitCapture(f.island);
            IslandBlockEvents.endUnitCapture(f.level);
            routed(f.island, () -> f.post(1));
            assertTrue(f.level.events.isEmpty());
            assertEquals(1, f.island.eventStashDepths()[1]);
            assertFalse(IslandBlockEvents.enqueue(f.level, f.event(1)), "the stash keeps the pending identity");
            f.drain();
            assertEquals(List.of(1), f.level.ran);
            assertTrue(f.level.pending.isEmpty());
        }
    }

    /** FIX11 d12: a routed post for a position its island does not own keeps the shared set. */
    @Test
    void routedBodyPostOutsideItsIslandTakesTheSharedSet() throws Exception {
        try (Fixture f = new Fixture(true)) {
            BlockEventData far = new BlockEventData(new BlockPos(100_000, 64, 0), f.level.block, 7, 0);
            IslandBlockEvents.beginUnitCapture(f.island);
            try {
                routed(f.island, () -> assertTrue(IslandBlockEvents.enqueue(f.level, far)));
            } finally {
                IslandBlockEvents.endUnitCapture(f.level);
            }
            assertEquals(1, f.level.events.size());
            assertEquals(0, f.island.eventStashDepths()[1]);
        }
    }

    /** Main holds every island and runs the command of one of them; it writes into another one,
     *  whose unit is parked before its block events (vanilla: the same tick's runBlockEvents). */
    @Test
    void aMainPostIntoAParkedUnitJoinsItsOpenCapture() throws Exception {
        try (Fixture f = new Fixture(true)) {
            IslandBlockEvents.beginUnitCapture(f.island);
            try {
                asFenceOwner(f, () -> f.post(1));
                assertEquals(0, f.island.eventStashDepths()[1], "not the next unit");
                IslandBlockEvents.runIslandEvents(f.runtime, f.island, f.island.domain);
                assertEquals(List.of(1), f.level.ran);
            } finally {
                IslandBlockEvents.endUnitCapture(f.level);
            }
            asFenceOwner(f, () -> f.post(2));
            assertEquals(1, f.island.eventStashDepths()[1], "after its block events: the next unit");
            f.drain();
            assertEquals(List.of(1, 2), f.level.ran);
        }
    }

    /** Runs {@code post} on a thread that holds every claim of the level. */
    private static void asFenceOwner(Fixture f, Runnable post) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread main = new Thread(() -> {
            try { post.run(); } catch (Throwable thrown) { failure.set(thrown); }
        }, "fence-owner");
        setAllClaimsOwner(f.runtime, main);
        try {
            main.start();
            main.join(3_000);
        } finally {
            field(RegionizedServer.class, "mainAllClaimsOwnership").set(f.runtime, null);
        }
        assertFalse(main.isAlive());
        assertNull(failure.get());
    }

    /** Runs {@code post} on a thread outside any unit (as Main runs a routed body), bound as
     *  a routed body of {@code owner}. */
    private static void routed(IslandRegistry.PIsland owner, Runnable post) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread main = new Thread(() -> {
            IslandRegistry.PIsland outer = IslandBlockEvents.enterRoutedBody(owner);
            try { post.run(); } catch (Throwable thrown) { failure.set(thrown); }
            finally { IslandBlockEvents.exitRoutedBody(outer); }
        }, "routed-body");
        main.start();
        main.join(3_000);
        assertFalse(main.isAlive());
        assertNull(failure.get());
    }

    @Test
    void cancellationDuringCarryCannotResurrectAnEqualNewAdmission() throws Exception {
        try (Fixture f = new Fixture(true)) {
            BlockEventData old = f.event(1);
            assertTrue(IslandBlockEvents.enqueue(f.level, old));
            assertTrue(IslandBlockEvents.runPartitioned(f.level));
            var carried = f.island.takeAllStampedEvents(0);
            assertEquals(1, carried.size());
            f.clear(1);
            BlockEventData successor = f.event(1);
            assertNotSame(old, successor);
            assertTrue(IslandBlockEvents.enqueue(f.level, successor));
            IslandBlockEvents.restorePending(f.runtime, carried);
            assertEquals(0, f.island.eventStashDepths()[0], "the cancelled carry is no longer admitted");
            assertSame(successor, f.level.pending.get(old));
            f.drain();
            assertEquals(List.of(1), f.level.ran);
        }
    }

    @Test
    void nativeAndMixinWiringUseSingleDequeueAndSharedAdmission() throws Exception {
        ClassNode vanilla = read(ServerLevel.class);
        var nativeDrain = vanilla.methods.stream().filter(m -> m.name.equals("runBlockEvents")).findFirst().orElseThrow();
        assertTrue(calls(nativeDrain, "removeFirst"));
        ClassNode mixin = read(com.axalotl.fabrolia.common.mixin.world.ServerLevelMixin.class);
        assertHook(mixin, "overwriteQueueAdd", "enqueue");
        assertHook(mixin, "overwriteQueueRemoveIf", "clearBlockEvents");
        assertHook(mixin, "overwriteQueueRemoveFirst", "pollShared");
        assertHook(mixin, "overwriteQueueAddAll", "requeueShared");
    }

    private static void assertHook(ClassNode node, String hook, String callee) {
        var method = node.methods.stream().filter(m -> m.name.equals(hook)).findFirst().orElseThrow();
        assertTrue(calls(method, callee), hook + " must use the shared pending owner");
    }

    private static boolean calls(org.objectweb.asm.tree.MethodNode method, String name) {
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.name.equals(name)) return true;
        }
        return false;
    }

    private static ClassNode read(Class<?> type) throws Exception {
        ClassNode node = new ClassNode();
        new ClassReader(type.getName()).accept(node, 0);
        return node;
    }

    private static final class EventBlock extends Block {
        private EventBlock() { super(BlockBehaviour.Properties.of()); }
        static EventBlock create(sun.misc.Unsafe unsafe) throws Exception {
            // Registries are frozen after bootstrap. Copy a native plain block
            // and state without registering a new holder; only the state owner
            // changes so the actual native triggerEvent dispatch reaches us.
            EventBlock block = (EventBlock) unsafe.allocateInstance(EventBlock.class);
            copyFields(Blocks.STONE, block, Block.class);
            net.minecraft.core.Holder.Reference<Block> holder = net.minecraft.core.Holder.Reference.createStandAlone(
                    net.minecraft.core.registries.BuiltInRegistries.BLOCK,
                    net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.BLOCK,
                            net.minecraft.resources.Identifier.fromNamespaceAndPath("fabrolia", "test_event_block")));
            Method bind = net.minecraft.core.Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
            bind.setAccessible(true);
            bind.invoke(holder, block);
            field(Block.class, "builtInRegistryHolder").set(block, holder);
            BlockState state = (BlockState) unsafe.allocateInstance(BlockState.class);
            copyFields(Blocks.STONE.defaultBlockState(), state, BlockState.class);
            field(net.minecraft.world.level.block.state.StateHolder.class, "owner").set(state, block);
            field(Block.class, "defaultBlockState").set(block, state);
            assertSame(block, state.getBlock());
            return block;
        }
        @Override protected boolean triggerEvent(BlockState state, Level level, BlockPos pos, int a, int b) {
            TestLevel test = (TestLevel) level;
            BlockEventData event = new BlockEventData(pos, this, a, b);
            test.ran.add(a);
            test.callback.accept(event);
            return false; // Actual doBlockEvent runs; broadcast is irrelevant to the queue contract.
        }
    }

    private static final class TestLevel extends TickDomainsProductionPathTest.TestLevel implements BlockEventQueueAccess {
        MinecraftServer server;
        Object queueLock;
        ObjectLinkedOpenHashSet<BlockEventData> events;
        ObjectLinkedOpenHashSet<BlockEventData> pending;
        Block block;
        List<Integer> ran;
        Consumer<BlockEventData> callback;
        boolean tickable;
        boolean nativeQueue;
        @Override public MinecraftServer getServer() { return server; }
        @Override public Object fabrolia$blockEventLock() { return queueLock; }
        @Override public ObjectLinkedOpenHashSet<BlockEventData> fabrolia$blockEvents() { return events; }
        @Override public ObjectLinkedOpenHashSet<BlockEventData> fabrolia$pendingBlockEventIdentities() { return pending; }
        @Override public boolean shouldTickBlocksAt(BlockPos pos) { return tickable; }
        @Override public BlockState getBlockState(BlockPos pos) { return block.defaultBlockState(); }
        @Override public void blockEvent(BlockPos pos, Block block, int a, int b) {
            if (nativeQueue) super.blockEvent(pos, block, a, b);
            else IslandBlockEvents.enqueue(this, new BlockEventData(pos, block, a, b));
        }
        @Override public void clearBlockEvents(BoundingBox box) {
            if (nativeQueue) super.clearBlockEvents(box);
            else IslandBlockEvents.clearBlockEvents(this, event -> box.isInside(event.pos()));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final TestLevel level;
        final RegionizedServer runtime;
        final IslandRegistry.PIsland island;
        final Map<ServerLevel, RegionizedServer> runtimes;
        final boolean oldActive;
        @SuppressWarnings("unchecked")
        Fixture(boolean owned) throws Exception {
            Field unsafeField = field(sun.misc.Unsafe.class, "theUnsafe");
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
            level = (TestLevel) unsafe.allocateInstance(TestLevel.class);
            level.queueLock = new Object();
            level.events = new ObjectLinkedOpenHashSet<>();
            level.pending = new ObjectLinkedOpenHashSet<>();
            level.block = EventBlock.create(unsafe);
            level.ran = new ArrayList<>();
            level.callback = event -> {};
            level.tickable = true;
            field(ServerLevel.class, "blockEvents").set(level, level.events);
            field(ServerLevel.class, "blockEventsToReschedule").set(level, new ArrayList<BlockEventData>());
            runtime = new RegionizedServer(level, new RegionGrid(3));
            runtime.asyncActive = true;
            Region region = runtime.regionizer().regionForChunk(0L);
            if (owned) {
                runtime.islandRegistry.applyRebuildCells(List.of(new LongArrayList(new long[]{region.gridKey})), 0);
                island = runtime.islandRegistry.byCell(region.gridKey);
                island.level = level;
                region.domain = island.domain;
            } else island = null;
            runtimes = (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
            oldActive = field(RegionScheduler.class, "active").getBoolean(null);
            runtimes.put(level, runtime);
            field(RegionScheduler.class, "active").setBoolean(null, true);
        }
        void enableTopology() throws Exception {
            MinecraftServer server = TestUnsafe.allocate(DedicatedServer.class);
            field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
            field(MinecraftServer.class, "tickRateManager").set(server, new ServerTickRateManager(server));
            field(MinecraftServer.class, "levels").set(server, Map.of(Level.OVERWORLD, level));
            level.server = server;
            level.fabricatedBlockTicks = new TickDomainsProductionPathTest.TestLevelTicks<>();
            level.fabricatedFluidTicks = new TickDomainsProductionPathTest.TestLevelTicks<>();
        }
        void fullCell(int cell, boolean full) {
            runtime.onChunkFullTransition(ChunkPos.pack(cell << 3, 0), full, null);
        }
        BlockEventData event(int n) { return new BlockEventData(new BlockPos(n, 64, 0), level.block, n, 0); }
        void post(int n) {
            BlockEventData event = event(n);
            level.blockEvent(event.pos(), event.block(), event.paramA(), event.paramB());
        }
        void clear(int n) { level.clearBlockEvents(new BoundingBox(n, 64, 0, n, 64, 0)); }
        void drain() {
            assertTrue(IslandBlockEvents.runPartitioned(level));
            if (island != null) {
                IslandBlockEvents.beginUnitCapture(island);
                try { IslandBlockEvents.runIslandEvents(runtime, island, island.domain); }
                finally { IslandBlockEvents.endUnitCapture(level); }
            }
        }
        void drainNative() throws Exception {
            Method method = ServerLevel.class.getDeclaredMethod("runBlockEvents");
            method.setAccessible(true);
            method.invoke(level);
        }
        @Override public void close() throws Exception {
            IslandBlockEvents.endUnitCapture(level);
            runtimes.remove(level);
            field(RegionScheduler.class, "active").setBoolean(null, oldActive);
        }
    }

    private static void copyFields(Object source, Object target, Class<?> start) throws Exception {
        for (Class<?> type = start; type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                field.set(target, field.get(source));
            }
        }
    }
}

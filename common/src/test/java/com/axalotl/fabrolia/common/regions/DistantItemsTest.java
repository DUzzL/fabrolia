package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link DistantItems}: a mod looks at a slot of a player whom another island ticks, and then writes it. */
@Isolated
final class DistantItemsTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static final long LOOK_IDLE = IslandCommands.lookIdleNanos, LOOK_MAX = IslandCommands.lookMaxNanos;

    /** Only the time limit's own test may meet it, on a busy machine too. */
    @BeforeEach
    void holdLonger() {
        IslandCommands.lookIdleNanos = TimeUnit.SECONDS.toNanos(4);
        IslandCommands.lookMaxNanos = TimeUnit.SECONDS.toNanos(60);
    }

    @AfterEach
    void forget() {
        IslandCommands.lookIdleNanos = LOOK_IDLE;
        IslandCommands.lookMaxNanos = LOOK_MAX;
        DistantItems.reset();
    }

    private static final long WAIT = TimeUnit.MILLISECONDS.toNanos(20);

    /** What Main does while the units run: its tasks, or a wait of its own, perhaps for the very island that looks. */
    private static List<Consumer<List<Runnable>>> mains(Fixture f) {
        return List.of(units -> IslandMainCallTest.runUnits(f, units), units -> waiting(f, units));
    }

    private static void waiting(Fixture f, List<Runnable> units) {
        IslandMainCallTest.runUnits(f, units, () -> IslandCommands.drainRoutedBatchUntil(System.nanoTime() + WAIT));
    }

    @Test
    void nothingHappensBetweenTheLookAndTheChange() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            for (Consumer<List<Runnable>> main : mains(f)) {
                main.accept(List.of(() -> {
                    IslandMainCall.look("test look");
                    Object fence = fence();
                    assertNotNull(fence);
                    assertSame(f.main, IslandMainCall.changeSeen("test change", () -> {
                        assertTrue(f.runtime.currentThreadHoldsAllClaims());
                        assertSame(fence, fence(), "Main never let the islands go on since the look");
                        return Thread.currentThread();
                    }));
                }));
            }
            IslandMainCallTest.runUnits(f, List.of(() -> {
                IslandMainCall.look("test look");
                Object fence = fence();
                IslandMainCall.changeSeen("test change", () -> null);
                IslandMainCall.look("the next slot");
                assertNotNull(fence);
                assertSame(fence, fence(), "a row of changes shares the hold");
            }));
            assertNull(f.pool.fatalFailureOrNull());
        }
    }

    /** The end of the wait comes first for whatever is not begun yet. */
    @Test
    void theHoldOutlastsMainsWaitByNoMoreThanTheChange() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            waiting(f, List.of(() -> {
                IslandMainCall.look("test look");
                Object fence = fence();
                assertNotNull(fence);
                for (long over = System.nanoTime() + WAIT; System.nanoTime() < over;) Thread.onSpinWait();
                assertSame(f.main, IslandMainCall.changeSeen("test change", () -> {
                    assertSame(fence, fence());
                    return Thread.currentThread();
                }));
                IslandMainCall.look("the next slot");
                assertNotNull(fence());
                assertNotSame(fence, fence());
            }));
            assertNull(f.pool.fatalFailureOrNull());
        }
    }

    /** Main holds for one island at a time. The other one's look is in the same batch and must not be lost. */
    @Test
    void twoIslandsThatLookAtOnceGetTheHoldOneAfterTheOther() throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            f.pool.start();
            for (Consumer<List<Runnable>> main : mains(f)) {
                CountDownLatch bothRun = new CountDownLatch(2);
                Runnable machine = () -> {
                    bothRun.countDown();
                    RegionPreparationRoutedCommandTest.await(bothRun, "the other island did not start");
                    for (int i = 0; i < 50; i++) {
                        IslandMainCall.look("test look");
                        Object fence = fence();
                        assertSame(f.main, IslandMainCall.changeSeen("test change", () -> {
                            assertSame(fence, fence());
                            return Thread.currentThread();
                        }));
                    }
                };
                main.accept(List.of(machine, machine));
            }
            assertNull(f.pool.fatalFailureOrNull());
        }
    }

    /** The other island's own call is older than the change and waits all the same. */
    @Test
    void aCallOfAnotherIslandWaitsForTheChange() throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            f.pool.start();
            for (Consumer<List<Runnable>> main : mains(f)) {
                AtomicBoolean looking = new AtomicBoolean();
                AtomicBoolean changed = new AtomicBoolean();
                main.accept(List.of(() -> {
                    IslandMainCall.look("test look");
                    looking.set(true);
                    assertSame(f.main, IslandMainCall.changeSeen("test change", () -> {
                        looking.set(false);
                        changed.set(true);
                        return Thread.currentThread();
                    }));
                }, () -> {
                    while (!changed.get()) {
                        IslandMainCall.run("another call", () -> assertFalse(looking.get()));
                    }
                }));
            }
            assertNull(f.pool.fatalFailureOrNull());
        }
    }

    @Test
    void aLookWithoutAChangeHoldsNobodyForLong() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            IslandCommands.lookIdleNanos = LOOK_IDLE;
            IslandMainCallTest.runUnits(f, List.of(() -> {
                IslandMainCall.look("test look");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (fence() != null && System.nanoTime() < deadline) Thread.onSpinWait();
                assertNull(fence());
                assertSame(Thread.currentThread(), IslandMainCall.changeSeen("test change", Thread::currentThread),
                        "a new wait would only make the look older");
            }));
            assertNull(f.pool.fatalFailureOrNull());
        }
    }

    @Test
    void onlyPlayersWhoseSlotsAreWrittenGetTheHold() throws Exception {
        boolean live = (boolean) TestUnsafe.get(RegionScheduler.class, null, "asyncLive");
        try (Fixture f = new Fixture()) {
            TestUnsafe.set(RegionScheduler.class, null, "asyncLive", true);
            f.pool.start();
            ServerPlayer player = player(f);
            IslandMainCallTest.runUnits(f, List.of(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                DistantItems.look(player);
                assertNull(fence(), "most code only looks");
                assertSame(worker, DistantItems.changeSlot(player, Thread::currentThread), "the first write");

                DistantItems.look(player);
                Object fence = fence();
                assertNotNull(fence);
                assertSame(f.main, DistantItems.changeSlot(player, () -> {
                    assertSame(fence, fence());
                    return Thread.currentThread();
                }));
            }));

            IslandMainCallTest.runUnits(f, List.of(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                worker.clearReadMemos();
                assertFalse(DistantItems.onlyGlance(true));
                DistantItems.look(player);
                assertNull(fence(), "the choice of a target changes nothing");
                assertTrue(DistantItems.onlyGlance(false));

                worker.turnPlayer = player;
                DistantItems.look(player);
                assertNull(fence(), "the player's own tick");
                assertSame(worker, DistantItems.changeSlot(player, Thread::currentThread));
                worker.turnPlayer = null;

                DistantItems.look(null);
                assertSame(worker, DistantItems.change(null, Thread::currentThread), "an inventory without a player");
                assertSame(f.main, DistantItems.changeSlot(player, Thread::currentThread), "nobody looked");
                assertSame(f.main, DistantItems.change(player, Thread::currentThread));
            }));
            assertNull(f.pool.fatalFailureOrNull());
        } finally {
            TestUnsafe.set(RegionScheduler.class, null, "asyncLive", live);
        }
    }

    /** A machine that moves items from one distant player to another looks at both before it writes the first slot. */
    @Test
    void theChangesOfTwoPlayersBothFollowTheLook() throws Exception {
        boolean live = (boolean) TestUnsafe.get(RegionScheduler.class, null, "asyncLive");
        try (Fixture f = new Fixture()) {
            TestUnsafe.set(RegionScheduler.class, null, "asyncLive", true);
            f.pool.start();
            ServerPlayer from = player(f), to = player(f);
            IslandMainCallTest.runUnits(f, List.of(() -> {
                DistantItems.look(from);
                DistantItems.look(to);
                assertSame(Thread.currentThread(), DistantItems.changeSlot(from, Thread::currentThread));
                assertSame(Thread.currentThread(), DistantItems.changeSlot(to, Thread::currentThread));
            }));
            IslandMainCallTest.runUnits(f, List.of(() -> {
                DistantItems.look(from);
                Object fence = fence();
                assertNotNull(fence);
                DistantItems.look(to);
                for (ServerPlayer player : new ServerPlayer[]{from, to}) {
                    assertSame(f.main, DistantItems.changeSlot(player, Thread::currentThread));
                    assertSame(fence, fence());
                }
                ((RegionWorkerThread) Thread.currentThread()).clearReadMemos();
                assertEquals(0, ((RegionWorkerThread) Thread.currentThread()).seenPlayers.size());
            }));
            assertNull(f.pool.fatalFailureOrNull());
        } finally {
            TestUnsafe.set(RegionScheduler.class, null, "asyncLive", live);
        }
    }

    /** A charger looks in every tick, also while there is nothing to charge. */
    @Test
    @SuppressWarnings("unchecked")
    void aMachineThatFindsNothingToDoLosesTheHold() throws Exception {
        boolean live = (boolean) TestUnsafe.get(RegionScheduler.class, null, "asyncLive");
        var written = (Map<UUID, Integer>) TestUnsafe.get(DistantItems.class, null, "WRITTEN");
        try (Fixture f = new Fixture()) {
            TestUnsafe.set(RegionScheduler.class, null, "asyncLive", true);
            f.pool.start();
            ServerPlayer player = player(f);
            IslandMainCallTest.runUnits(f, List.of(() -> {
                DistantItems.look(player);
                DistantItems.changeSlot(player, () -> null);
                assertEquals(100, written.get(player.getUUID()));
                DistantItems.look(player);
                DistantItems.look(player);
                assertNotNull(fence());
                assertEquals(99, written.get(player.getUUID()), "the slots of one inventory are one look");
            }));
            written.put(player.getUUID(), 1);
            IslandMainCallTest.runUnits(f, List.of(() -> {
                DistantItems.look(player);
                assertNotNull(fence(), "the last one");
            }));
            IslandMainCallTest.runUnits(f, List.of(() -> {
                DistantItems.look(player);
                assertNull(fence());
                assertNull(written.get(player.getUUID()));
            }));
            assertNull(f.pool.fatalFailureOrNull());
        } finally {
            TestUnsafe.set(RegionScheduler.class, null, "asyncLive", live);
        }
    }

    /** Vanilla's own code that looks at every player of the level, near or far, in every tick. */
    @Test
    void vanillasOwnLooksNeverAskForTheHold() throws Exception {
        String mixins = TestSources.resourceOrThrow("fabrolia.common.mixins.json");
        assertTrue(mixins.contains("\"world.TargetingConditionsMixin\"")
                && mixins.contains("\"entity.PlayerEquipmentMixin\""));
        String target = TestSources.fabroliaSource("common/mixin/world/TargetingConditionsMixin.java");
        assertTrue(target.contains("if (target instanceof Player) DistantItems.onlyGlance(true);")
                && target.contains("if (target instanceof Player) DistantItems.onlyGlance(false);"));
        String map = section(TestSources.fabroliaSource("common/mixin/world/MapItemSavedDataMixin.java"),
                "void fabrolia$lockTickCarriedBy(", "\n    }\n");
        int glance = map.indexOf("boolean outer = DistantItems.onlyGlance(true);");
        assertTrue(glance > 0 && map.indexOf("original.call(player, stack, frame);") > glance
                && map.contains("} finally {\n            DistantItems.onlyGlance(outer);"));
    }

    private static Object fence() {
        return TestUnsafe.getUnchecked(IslandCommands.class, null, "ACTIVE_FENCE");
    }

    /** Far from every island, so that Main ticks them. */
    private static ServerPlayer player(Fixture f) throws Exception {
        ServerPlayer player = TestUnsafe.allocate(ServerPlayer.class);
        TestUnsafe.set(Entity.class, player, "level", f.level);
        TestUnsafe.set(Entity.class, player, "chunkPosition", new ChunkPos(8 * 40, 0));
        TestUnsafe.set(Entity.class, player, "uuid", UUID.randomUUID());
        return player;
    }
}

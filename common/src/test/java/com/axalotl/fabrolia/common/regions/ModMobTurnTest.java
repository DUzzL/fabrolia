package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.compat.mobs.MobAdmission;
import com.axalotl.fabrolia.common.compat.mobs.MobAdmission.Work;
import com.axalotl.fabrolia.common.compat.mobs.MobAnalysis;
import com.axalotl.fabrolia.common.compat.mobs.MobRewrite;
import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.await;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class ModMobTurnTest {
    @BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private final Work first = new Work(Identifier.parse("first:actor"), MobAdmission.Way.COOPERATIVE, "script");
    private final Work second = new Work(Identifier.parse("second:actor"), MobAdmission.Way.COOPERATIVE, "reflection");

    @Test void onlyTheOperationMovesToMainAndItsReturnReachesTheSameTurn(@TempDir Path dir) throws Exception {
        var path = dir.resolve("operations.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(path))) {
            for (var type : List.of(OperationMob.class, ForeignBook.class)) {
                String resource = type.getName().replace('.', '/') + ".class";
                out.putNextEntry(new JarEntry(resource));
                try (var input = type.getResourceAsStream("/" + resource)) { input.transferTo(out); }
            }
        }
        var verdict = MobAnalysis.scan(path).mobs().get(OperationMob.class.getName());
        assertFalse(verdict.cooperative());
        var transform = verdict.changes().getFirst();
        assertEquals(MobAnalysis.Mode.ROUTE, transform.mode());
        var node = new ClassNode();
        new ClassReader(ForeignBook.class.getName()).accept(node, ClassReader.EXPAND_FRAMES);
        assertTrue(MobRewrite.apply(node, transform));
        var writer = new ClassWriter(0);
        node.accept(writer);
        var book = new ClassLoader(getClass().getClassLoader()) {
            Class<?> load(byte[] code) { return defineClass(ForeignBook.class.getName(), code, 0, code.length); }
        }.load(writer.toByteArray());
        var init = book.getDeclaredConstructor();
        init.setAccessible(true);
        var ledger = init.newInstance();
        var reserve = book.getDeclaredMethod("reserve", MinecraftServer.class, int.class, long.class, double.class);
        reserve.setAccessible(true);
        var routed = new Work(Identifier.parse("test:ledger"), MobAdmission.Way.ROUTED, "");
        try (Fixture f = new Fixture()) {
            f.pool.start();
            IslandMainCallTest.runUnits(f, List.of(() -> ModMobTurn.run(f.runtime, f.island, routed, () -> {
                var island = Thread.currentThread();
                assertNotSame(f.main, island);
                assertFalse(ModMobTurn.cooperative());
                assertEquals(8.25, assertDoesNotThrow(() -> reserve.invoke(ledger, f.server, 7, 8L, 0.25)));
                assertEquals(8.25, assertDoesNotThrow(() -> reserve.invoke(ledger, f.server, 7, 9L, 0.5)));
                assertSame(f.main, IslandServerTasks.call(Thread::currentThread));
                assertSame(island, Thread.currentThread());
            })));
            assertEquals(3, routed.requests().sum());
            IslandMainCallTest.runUnits(f, List.of(() -> {
                assertNull(ModMobTurn.current());
                assertEquals(8.25, assertDoesNotThrow(() -> reserve.invoke(ledger, f.server, 7, 1L, 0.5)));
            }));
        }
    }

    @Test void mainCanChangeTheWaitingIslandAtTheHoldersRequest() throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            f.pool.start();
            var entered = new CountDownLatch(1);
            var competing = new CountDownLatch(1);
            var target = new AtomicInteger(5);
            var order = new CopyOnWriteArrayList<String>();
            IslandMainCallTest.runUnits(f, List.of(
                    () -> ModMobTurn.run(f.runtime, f.island, first, () -> {
                        order.add("before");
                        entered.countDown();
                        await(competing, "other island absent");
                        ModMobTurn.run(f.runtime, f.island, second, () -> {
                            int result = IslandMainCall.exact("command", () -> {
                                assertSame(f.main, Thread.currentThread());
                                assertSame(second, ModMobTurn.current());
                                assertTrue(IslandCommands.mainFenceOwns(f.extra.getFirst()));
                                ModMobTurn.run(f.runtime, f.extra.getFirst(), first, () -> {
                                    assertSame(first, ModMobTurn.current());
                                    order.add("command");
                                    target.decrementAndGet();
                                });
                                assertSame(second, ModMobTurn.current());
                                return target.get();
                            });
                            assertEquals(4, result);
                        });
                        assertSame(first, ModMobTurn.current());
                        order.add("after");
                    }), () -> {
                        await(entered, "first island absent");
                        competing.countDown();
                        ModMobTurn.run(f.runtime, f.extra.getFirst(), second, () -> {
                            assertEquals(4, target.get());
                            ModMobTurn.run(f.runtime, f.extra.getFirst(), first, () -> order.add("other island"));
                        });
                    }));
            assertEquals(List.of("before", "command", "after", "other island"), order);
            assertEquals(1, second.requests().sum());
            assertNull(ModMobTurn.current());
            assertFalse(MobAdmission.current().hasQuarantine());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aStoppedContactAndAHeldMobCanEachBorrowMainWhileAnotherIslandNeedsTheLock(int held) throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            var domain = f.island.domain;
            var owners = new Long2ObjectOpenHashMap<EpochDomain>();
            owners.put(0L, domain);
            TestUnsafe.set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", owners);
            var region = new Region(f.level, 0L);
            region.initializeDomainAtCreation(domain);
            domain.epoch = domain.dispatchedEpoch = domain.entityDispatchCutEpoch = 8;
            domain.queueOnlyEntityEpoch = domain.islandEntityQueueEpoch = 8;
            domain.islandEntityQueueBarrier = CompletableFuture.completedFuture(null);
            var actors = new MobTurn[]{new MobTurn(), new MobTurn()};
            for (int i = 0; i < 2; i++) {
                actors[i].contact.include(new AABB(10 * i, 0, 0, 10 * i + 1, 1, 1), Vec3.ZERO, 0, 0);
            }
            actors[held].contact.hold();
            var contacts = new MobContacts();
            contacts.plan(actors, actors.length);
            var locked = new CountDownLatch(1);
            var contending = new CountDownLatch(1);
            var results = new CopyOnWriteArrayList<Integer>();
            f.pool.start();
            IslandMainCallTest.runUnits(f, List.of(() -> {
                var owner = (RegionWorkerThread) Thread.currentThread();
                try (var scope = IslandEntityPhaseScope.enter(f.runtime, f.island)) {
                    assertTrue(region.tryClaimIslandEntityPhase(owner, domain, domain.epoch));
                    scope.selectRegion(region);
                    try {
                        owner.runMobTurns(actors.length, new MobBatch.Turns() {
                            public MobContacts contacts() { return contacts; }
                            public void run(int rank, java.util.function.Consumer<String> gate) {
                                assertNotEquals(held, rank);
                                var worker = (RegionWorkerThread) Thread.currentThread();
                                worker.currentRegion = region;
                                worker.currentDomain = domain;
                                worker.unitRuntime = f.runtime;
                                worker.islandDispatchInFlight = true;
                                actors[rank].enter(worker, owner, gate);
                                try {
                                    assertTrue(ModMobTurn.operation(null));
                                    assertSame(worker, region.currentWorker());
                                    useTurn(rank);
                                } finally {
                                    actors[rank].leave(worker);
                                    worker.currentRegion = null;
                                    worker.currentDomain = null;
                                    worker.unitRuntime = null;
                                    worker.islandDispatchInFlight = false;
                                }
                            }
                            public void apply(int rank, String reason) {
                                assertSame(owner, region.currentWorker());
                                if (rank == held) useTurn(rank);
                                else assertEquals("mod state", reason);
                            }
                            private void useTurn(int rank) {
                                ModMobTurn.run(f.runtime, f.island, first, () -> {
                                    if (rank == 0) {
                                        locked.countDown();
                                        await(contending, "second island did not contest the turn");
                                    }
                                    IslandMainCall.exact("pickup", () -> {
                                        assertSame(f.main, Thread.currentThread());
                                        assertSame(first, ModMobTurn.current());
                                        assertTrue(IslandCommands.mainFenceOwns(f.extra.getFirst()));
                                        return results.add(rank);
                                    });
                                });
                            }
                        });
                        assertSame(owner, f.island.claimHolder);
                    } finally {
                        region.release(owner);
                        region.finishClaimTransaction();
                    }
                }
            }, () -> {
                await(locked, "first ranked turn did not enter");
                contending.countDown();
                ModMobTurn.run(f.runtime, f.extra.getFirst(), second, () -> assertEquals(0, results.getFirst()));
            }));
            assertEquals(List.of(0, 1), results);
            assertEquals(2, first.requests().sum());
            assertFalse(MobAdmission.current().hasQuarantine());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mainWaitingOnTheFirstIslandServesTheTurnHeldOnTheSecond(boolean rebuild) throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            TestUnsafe.set(RegionizedServer.class, f.runtime, "quiescedIslands", new java.util.ArrayList<>());
            var waiting = f.runtime.islandRegistry.islands().iterator().next();
            var holding = waiting == f.island ? f.extra.getFirst() : f.island;
            var entered = new CountDownLatch(1);
            var competing = new CountDownLatch(1);
            var events = new CopyOnWriteArrayList<String>();
            Runnable holder = () -> ModMobTurn.run(f.runtime, holding, first, () -> {
                entered.countDown();
                await(competing, "other island absent");
                assertTrue(IslandMainCall.exact("shared state", () -> {
                    assertSame(f.main, Thread.currentThread());
                    assertSame(first, ModMobTurn.current());
                    return events.add("request");
                }));
            });
            Runnable waiter = () -> {
                await(entered, "no turn holder");
                competing.countDown();
                ModMobTurn.run(f.runtime, waiting, second, () -> events.add("waiter"));
            };
            f.pool.start();
            IslandMainCallTest.runUnits(f, waiting == f.island ? List.of(waiter, holder) : List.of(holder, waiter), () -> {
                if (events.contains("snapshot")) return;
                await(f.published, "no Main request");
                if (rebuild) assertTrue(f.runtime.quiesceAllIslands());
                else IslandCommands.mainClaim(waiting);
                try {
                    events.add("snapshot");
                } finally {
                    if (rebuild) f.runtime.releaseAllIslands();
                    else IslandCommands.mainRelease(waiting);
                }
            });
            assertEquals(List.of("request", "waiter", "snapshot"), events);
            assertFalse(MobAdmission.current().hasQuarantine());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aChunkCallbackCanBorrowTheWaitingUnitWithoutOpeningANestedFence(boolean global) throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 3, new long[]{1L << 20, 2L << 20})) {
            TestUnsafe.set(RegionizedServer.class, f.runtime, "quiescedIslands", new java.util.ArrayList<>());
            var order = List.copyOf(f.runtime.islandRegistry.islands());
            var waiting = order.get(1);
            var holding = order.get(2);
            var started = new CountDownLatch(1);
            var contest = new CountDownLatch(1);
            var request = new CountDownLatch(1);
            var events = new CopyOnWriteArrayList<String>();
            Runnable waiter = () -> {
                await(started, "absent holder");
                contest.countDown();
                ModMobTurn.run(f.runtime, waiting, second, () -> {
                    assertSame(Thread.currentThread(), waiting.claimHolder);
                    assertEquals(9_000L, IslandClock.contextTime());
                    events.add("second");
                });
            };
            Runnable holder = () -> ModMobTurn.run(f.runtime, holding, first, () -> {
                started.countDown();
                await(request, "missing chunk load");
                assertTrue(IslandMainCall.exact("command", () -> events.add("first")));
            });
            Runnable idle = () -> {};
            var bodies = List.of(f.island, f.extra.get(0), f.extra.get(1)).stream()
                    .map(i -> i == waiting ? waiter : i == holding ? holder : idle).toList();
            f.pool.start();
            IslandMainCallTest.runUnits(f, bodies, () -> {
                if (!events.isEmpty()) return;
                await(contest, "no contest");
                assertTrue(f.pool.enqueueGlobalMainOnly(new TicketsOnTheWay().handOver(73L, () -> {
                    request.countDown();
                    await(f.published, "no parked request");
                    boolean took = IslandCommands.mainClaimScoped(waiting);
                    try {
                        assertTrue(IslandCommands.mainHolds(waiting) || IslandCommands.mainFenceOwns(waiting));
                        assertFalse(IslandCommands.fenceWindowHeld());
                        assertTrue(events.isEmpty());
                        events.add("load");
                    } finally {
                        if (took) IslandCommands.mainRelease(waiting);
                    }
                })));
                if (global) {
                    assertTrue(IslandCommands.quiesceAllExcept(null));
                    IslandCommands.releaseAllExcept();
                } else {
                    assertTrue(f.runtime.quiesceAllIslands());
                    f.runtime.releaseAllIslands();
                }
            });
            assertEquals(List.of("load", "first", "second"), events);
            assertFalse(MobAdmission.current().hasQuarantine());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aHolderRequestCannotHideTheMonitorOfMain(boolean global) throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            var holding = f.runtime.islandRegistry.identitySnapshot().getFirst();
            var blocked = holding == f.island ? f.extra.getFirst() : f.island;
            var monitor = new java.util.concurrent.locks.ReentrantLock();
            var contending = new CountDownLatch(1);
            var completed = new AtomicInteger();
            Runnable holder = () -> ModMobTurn.run(f.runtime, holding, first, () ->
                    assertEquals(1, IslandMainCall.exact("command", completed::incrementAndGet).intValue()));
            Runnable waiter = () -> {
                contending.countDown();
                monitor.lock();
                monitor.unlock();
            };
            f.pool.start();
            monitor.lock();
            try {
                IslandMainCallTest.runUnits(f, holding == f.island ? List.of(holder, waiter) : List.of(waiter, holder), () -> {
                    if (monitor.isHeldByCurrentThread()) {
                        await(f.published, "no Main request");
                        await(contending, "no monitor contender");
                        try {
                            if (global) assertFalse(IslandCommands.quiesceAllExcept(null, 20_000_000L));
                            else assertFalse(IslandCommands.mainClaim(blocked, "foreign", new LockCircle.Watch()));
                            assertEquals(0, completed.get());
                            assertFalse(f.runtime.mainClaimsFenceActive());
                        } finally {
                            monitor.unlock();
                        }
                    }
                    IslandCommands.drainRoutedBatch();
                });
            } finally {
                if (monitor.isHeldByCurrentThread()) monitor.unlock();
            }
            assertEquals(1, completed.get());
            assertFalse(MobAdmission.current().hasQuarantine());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSaveInsideTheLoanCanStillFenceTheCopperWindow(boolean borrowExtra) throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20, 2L << 20})) {
            TestUnsafe.set(RegionizedServer.class, f.runtime, "quiescedIslands", new java.util.ArrayList<>());
            var chest = f.extra.get(1);
            var requested = borrowExtra ? chest : f.island;
            var other = borrowExtra ? f.island : chest;
            var holding = f.extra.getFirst();
            var granted = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var observing = new CountDownLatch(1);
            var snapshots = new AtomicInteger();
            f.pool.start();
            IslandMainCallTest.runUnits(f, List.of(() -> {
                await(granted, "missing holder");
                try (var window = new CopperIslandClaims.Window(f.island, false)) {
                    assertTrue(window.test(chest));
                    observing.countDown();
                    ModMobTurn.run(f.runtime, f.island, second, () -> {
                        assertTrue(CopperIslandClaims.ownsExtra(chest, f.island));
                        assertEquals(2, snapshots.get());
                    });
                }
            }, () -> ModMobTurn.run(f.runtime, holding, first, () -> {
                granted.countDown();
                await(release, "loan not granted");
            })), () -> {
                await(observing, "no window");
                if (snapshots.get() != 0) return;
                assertTrue(f.pool.enqueueGlobalMainOnly(new TicketsOnTheWay().handOver(73L, () -> {
                    IslandCommands.mainClaim(requested);
                    try {
                        assertTrue(ModMobTurn.lentToMain(other));
                        release.countDown();
                        assertTrue(f.runtime.quiesceAllIslands());
                        try {
                            assertTrue(f.runtime.currentThreadHoldsAllClaims());
                            snapshots.incrementAndGet();
                        } finally {
                            f.runtime.releaseAllIslands();
                        }
                        assertTrue(IslandCommands.quiesceAllExcept(null));
                        try {
                            assertTrue(IslandCommands.mainHolds(requested));
                            assertTrue(IslandCommands.mainFenceOwns(other));
                            snapshots.incrementAndGet();
                        } finally {
                            IslandCommands.releaseAllExcept();
                        }
                    } finally {
                        IslandCommands.mainRelease(requested);
                    }
                })));
                IslandCommands.drainMainChunkServices();
            });
            assertEquals(2, snapshots.get());
            assertFalse(chest.unitClaim.get());
        }
    }

    @Test void theWatchdogCannotRunAMutationBeforeTheRebaseTransactionCloses() throws Exception {
        var original = MobAdmission.current();
        try (Fixture f = new Fixture()) {
            MobAdmission.start(java.util.stream.Stream.empty(), name -> name);
            var region = new Region(f.level, 0);
            synchronized (region.admissionLock) {
                assertTrue(region.tryOpenMainSafeBodyTransaction(null, 0));
                assertTrue(region.tryCloseClaimTransactionsForDomainRebase());
            }
            var inventory = new AtomicInteger(1);
            f.pool.start();
            IslandMainCallTest.runUnits(f, List.of(() -> ModMobTurn.run(f.runtime, f.island, first, () -> {
                int left = IslandMainCall.exact("pickup", () -> inventory.getAndSet(0));
                assertEquals(0, left);
            })), () -> {
                await(f.published, "no Main request");
                if (region.claimTransactionsDrainedForDomainRebase()) return;
                f.tasks.clear();
                TestUnsafe.setUnchecked(ModMobTurn.class, null, "progress", System.nanoTime() - 3_000_000_000L);
                assertTrue(f.pool.enqueueGlobalMainOnly(new TicketsOnTheWay().handOver(73L, () -> {
                    assertEquals(1, inventory.getAndSet(0));
                    region.finishClaimTransaction();
                })));
                RegionizedServer.awaitClaimTransactionsForDomainRebase(region);
                assertTrue(MobAdmission.current().quarantined(first.id()));
                assertTrue(IslandCommands.hasRoutedPending());
                f.tasks.remove().run();
                assertFalse(IslandCommands.hasRoutedPending());
            });
        } finally {
            TestUnsafe.setStatic(MobAdmission.class, "active", original);
        }
    }

    @Test void theWatchdogPreservesTheLandingClockAndPlayerDeadline() throws Exception {
        var original = MobAdmission.current();
        var env = new LandingGate.ServerEnv(new OrderSlotClock());
        var gate = new LandingGate(env);
        var previous = LandingGate.active();
        try (Fixture f = new Fixture()) {
            MobAdmission.start(java.util.stream.Stream.empty(), name -> name);
            LandingGate.install(gate);
            gate.beginMainFrame(true, 50_000_000L, 70L, System.nanoTime() + 50_000_000L);
            gate.beginTimerTick();
            assertTrue(gate.headTimeBase());
            var calls = new AtomicInteger();
            f.pool.start();
            IslandMainCallTest.runUnits(f, List.of(() -> ModMobTurn.run(f.runtime, f.island, first, () -> {
                assertFalse(IslandMainCall.exact("timer", () -> {
                    calls.incrementAndGet();
                    return gate.headTimeBase();
                }));
            })), () -> {
                await(f.published, "no Main request");
                if (calls.get() != 0) return;
                TestUnsafe.setUnchecked(ModMobTurn.class, null, "progress", System.nanoTime() - 3_000_000_000L);
                env.waitStep(System.nanoTime() - 1L);
                assertTrue(MobAdmission.current().quarantined(first.id()));
                assertEquals(0, calls.get());
                env.waitStep(System.nanoTime() + 1_000_000_000L);
                assertTrue(gate.headTimeBase());
                assertEquals(1, calls.get());
            });
        } finally {
            LandingGate.install(previous);
            TestUnsafe.setStatic(MobAdmission.class, "active", original);
        }
    }

    @Test void aLockOfTheModAroundTheCallSendsItsMobsToMainInsteadOfHanging() throws Exception {
        var original = MobAdmission.current();
        TestUnsafe.setStatic(MobAdmission.class, "active", TestUnsafe.allocate(MobAdmission.class));
        TestUnsafe.set(MobAdmission.class, MobAdmission.current(), "quarantined", ConcurrentHashMap.newKeySet());
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            var modLock = new Object();
            var locked = new CountDownLatch(1);
            var contender = new AtomicReference<Thread>();
            var ran = new CopyOnWriteArrayList<Thread>();
            var holder = new AtomicReference<Thread>();
            f.pool.start();
            IslandMainCallTest.runUnits(f, List.of(() -> ModMobTurn.run(f.runtime, f.island, first, () -> {
                holder.set(Thread.currentThread());
                synchronized (modLock) {
                    locked.countDown();
                    long deadline = System.nanoTime() + 2_000_000_000L;
                    while ((contender.get() == null || contender.get().getState() != Thread.State.BLOCKED)
                            && System.nanoTime() < deadline) Thread.onSpinWait();
                    assertTrue(IslandMainCall.exact("command", () -> ran.add(Thread.currentThread()),
                            () -> ran.add(Thread.currentThread())));
                }
            }), () -> {
                await(locked, "the lock was not taken");
                contender.set(Thread.currentThread());
                synchronized (modLock) { assertEquals(1, ran.size()); }
            }));
            assertEquals(List.of(holder.get()), ran);
            assertTrue(MobAdmission.current().quarantined(first.id()));
            assertFalse(MobAdmission.current().quarantined(second.id()));
            assertNull(f.pool.fatalFailureOrNull());
        } finally {
            TestUnsafe.setStatic(MobAdmission.class, "active", original);
        }
    }

    @Test void saveServicesChunkRequestAndRoutedOperationBeforeTakingTheSnapshot() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            var tickets = new TicketsOnTheWay();
            var chunk = new CompletableFuture<Integer>();
            var start = new CountDownLatch(1);
            var snapshot = new AtomicBoolean();
            var state = new int[2];
            IslandMainCallTest.runUnits(f, List.of(() -> ModMobTurn.run(f.runtime, f.island, first, () -> {
                state[0] = 3;
                assertTrue(f.pool.enqueueGlobalMainOnly(tickets.handOver(73L, () -> {
                    assertSame(f.main, Thread.currentThread());
                    chunk.complete(42);
                })));
                start.countDown();
                var loaded = ChunkBridgeWait.await(chunk, () -> null, true, () -> "plant", () -> fail("stalled chunk load"));
                assertInstanceOf(ChunkBridgeWait.Result.Done.class, loaded);
                state[1] = IslandMainCall.exact("after chunk load", () -> {
                    assertSame(first, ModMobTurn.current());
                    assertEquals(42, chunk.join());
                    return state[0];
                });
            })), () -> {
                await(start, "turn absent");
                if (snapshot.get()) return;
                assertTrue(IslandCommands.quiesceAllExcept(null));
                try {
                    assertArrayEquals(new int[]{3, 3}, state);
                    snapshot.set(true);
                } finally {
                    IslandCommands.releaseAllExcept();
                }
            });
            assertTrue(snapshot.get());
            assertEquals(1, first.requests().sum());
            assertNull(f.pool.fatalFailureOrNull());
        }
    }
}

final class OperationMob extends Mob {
    OperationMob() { super(null, null); }
    @Override public void tick() { new ForeignBook().reserve(level().getServer(), getId(), 3L, .5); }
}

final class ForeignBook {
    private static final Map<Integer, Double> claims = new HashMap<>();
    double reserve(MinecraftServer server, int key, long whole, double fraction) {
        if (!server.isSameThread()) throw new IllegalStateException("not Main");
        if (!claims.containsKey(key)) claims.put(key, whole + fraction);
        return claims.get(key);
    }
}

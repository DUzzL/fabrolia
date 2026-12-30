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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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

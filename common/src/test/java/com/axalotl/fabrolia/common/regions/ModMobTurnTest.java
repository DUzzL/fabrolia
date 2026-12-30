package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.compat.mobs.MobAdmission;
import com.axalotl.fabrolia.common.compat.mobs.MobAdmission.Work;
import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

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
                                order.add("command");
                                return target.decrementAndGet();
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

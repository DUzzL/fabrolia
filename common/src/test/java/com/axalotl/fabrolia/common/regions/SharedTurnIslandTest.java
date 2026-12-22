package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.compat.SharedTurn;
import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import net.minecraft.server.TickTask;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link SharedTurn} between Main and a real pool unit, each of which waits for the other. */
@Isolated
final class SharedTurnIslandTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    /** An app on Main fences the island whose app event waits for its turn. */
    @Test
    void mainGivesItsTurnToTheIslandItWaitsFor() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            List<String> order = new CopyOnWriteArrayList<>();
            SharedTurn.begin();
            try {
                IslandMainCallTest.runUnits(f, List.of(() -> {
                    long asked = System.nanoTime();
                    f.tasks.add(new TickTask(0, () -> {
                        order.add("main waits");
                        IslandCommands.mainClaim(f.island);
                        order.add("main has the island");
                        IslandCommands.mainRelease(f.island);
                    }));
                    SharedTurn.begin();
                    try {
                        order.add("island");
                        assertTrue(System.nanoTime() - asked < TimeUnit.MILLISECONDS.toNanos(900), "it got its turn");
                    } finally {
                        SharedTurn.end();
                    }
                }));
                assertEquals(List.of("main waits", "island", "main has the island"), order);
            } finally {
                SharedTurn.end();
            }
            assertNull(f.pool.fatalFailureOrNull());
        }
    }

    /** The other way round: an island's app calls something far away, whose code on Main needs the turn. */
    @Test
    void anIslandGivesItsTurnToMainWhileItIsParked() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            List<String> order = new CopyOnWriteArrayList<>();
            IslandMainCallTest.runUnits(f, List.of(() -> {
                SharedTurn.begin();
                SharedTurn.begin();
                try {
                    IslandMainCall.run("test call", () -> {
                        long asked = System.nanoTime();
                        SharedTurn.begin();
                        try {
                            order.add("main");
                            assertTrue(System.nanoTime() - asked < TimeUnit.MILLISECONDS.toNanos(900));
                        } finally {
                            SharedTurn.end();
                        }
                    });
                    order.add("island");
                    int depth = SharedTurn.pause();
                    assertEquals(2, depth, "it has its turn back");
                    SharedTurn.resume(depth);
                } finally {
                    SharedTurn.end();
                    SharedTurn.end();
                }
            }));
            assertEquals(List.of("main", "island"), order);
            assertNull(f.pool.fatalFailureOrNull());
        }
    }
}

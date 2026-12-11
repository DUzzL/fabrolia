package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * FIX11 26.4 (owner question 8): the queue rules of {@link FreshBlockEntities}, executed: a drain
 * loads what was queued when it began, in order, once; gone entries are dropped; entries of another
 * owner move; a retired island's queue reaches the orphans even against concurrent appends; the
 * rebuild's carry hands an entry to its new owner before that owner's unit of the tick drains.
 */
class FreshBlockEntitiesTest {

    @Test
    void aDrainLoadsTheQueuedEntriesInOrderOnce() {
        Queue<String> q = new ConcurrentLinkedQueue<>(List.of("a", "b", "c"));
        List<String> loaded = new ArrayList<>();
        FreshBlockEntities.drain(q, s -> false, s -> null, loaded::add);
        assertEquals(List.of("a", "b", "c"), loaded);
        assertTrue(q.isEmpty());
        FreshBlockEntities.drain(q, s -> false, s -> null, loaded::add);
        assertEquals(3, loaded.size(), "nothing loads twice");
    }

    @Test
    void anEntryQueuedDuringTheDrainWaitsForTheNextOne() {
        // NeoForge: a block entity added while the level ticks its block entities goes to the
        // pending list and is loaded at the next tick's head.
        Queue<String> q = new ConcurrentLinkedQueue<>(List.of("a", "b"));
        List<String> loaded = new ArrayList<>();
        FreshBlockEntities.drain(q, s -> false, s -> null, s -> {
            loaded.add(s);
            if (s.equals("a")) q.add("placed-by-a");
        });
        assertEquals(List.of("a", "b"), loaded);
        assertEquals(List.of("placed-by-a"), new ArrayList<>(q));
        FreshBlockEntities.drain(q, s -> false, s -> null, loaded::add);
        assertEquals(List.of("a", "b", "placed-by-a"), loaded);
    }

    @Test
    void aRemovedEntryIsNotLoaded() {
        Queue<String> q = new ConcurrentLinkedQueue<>(List.of("a", "removed", "c"));
        List<String> loaded = new ArrayList<>();
        FreshBlockEntities.drain(q, s -> s.equals("removed"), s -> null, loaded::add);
        assertEquals(List.of("a", "c"), loaded);
    }

    @Test
    void anEntryOfAnotherOwnerMovesToItsQueue() {
        Queue<String> mine = new ConcurrentLinkedQueue<>(List.of("a", "theirs", "c"));
        Queue<String> theirs = new ConcurrentLinkedQueue<>();
        List<String> loaded = new ArrayList<>();
        FreshBlockEntities.drain(mine, s -> false, s -> s.equals("theirs") ? theirs : null, loaded::add);
        assertEquals(List.of("a", "c"), loaded);
        assertEquals(List.of("theirs"), new ArrayList<>(theirs));
        // The new owner loads it at its own drain.
        List<String> loadedThere = new ArrayList<>();
        FreshBlockEntities.drain(theirs, s -> false, s -> null, loadedThere::add);
        assertEquals(List.of("theirs"), loadedThere);
    }

    @Test
    void aCarrySendsEachEntryToItsOwnerAndKeepsTheOrderOfThoseThatStay() {
        Queue<String> global = new ConcurrentLinkedQueue<>(List.of("g1", "x1", "g2", "x2"));
        Queue<String> island = new ConcurrentLinkedQueue<>(List.of("x0"));
        int moved = FreshBlockEntities.carry(global, s -> s.startsWith("x") ? island : global);
        assertEquals(2, moved);
        assertEquals(List.of("g1", "g2"), new ArrayList<>(global));
        assertEquals(List.of("x0", "x1", "x2"), new ArrayList<>(island), "a carried entry goes behind the queued ones");
        // A carry loads and drops nothing: a second one with the same owners changes nothing.
        assertEquals(0, FreshBlockEntities.carry(global, s -> global));
        assertEquals(0, FreshBlockEntities.carry(island, s -> island));
        assertEquals(List.of("g1", "g2"), new ArrayList<>(global));
        assertEquals(List.of("x0", "x1", "x2"), new ArrayList<>(island));
    }

    @Test
    void anEntryQueuedBeforeTheRebuildIsLoadedByTheIslandUnitOfThatTick() {
        // A chunk loaded from disk while no island owned its cell: its entry waits in the global
        // queue. The rebuild at the level's tick head gives the cell to an island. The island's unit
        // of that tick drains before Main's block-entity phase (Main publishes the tick after the
        // overworld's head).
        Function<String, Queue<String>> none = s -> null;

        // Without the carry: the island's unit of this tick finds nothing, Main's phase moves the
        // entry, the island's next unit loads it (one island tick later than NeoForge).
        Queue<String> global = new ConcurrentLinkedQueue<>(List.of("disk"));
        Queue<String> island = new ConcurrentLinkedQueue<>();
        List<String> unitOfTick = new ArrayList<>();
        FreshBlockEntities.drain(island, s -> false, none, unitOfTick::add);
        FreshBlockEntities.drain(global, s -> false, s -> island, s -> fail("loaded on Main"));
        List<String> nextUnit = new ArrayList<>();
        FreshBlockEntities.drain(island, s -> false, none, nextUnit::add);
        assertEquals(List.of(), unitOfTick);
        assertEquals(List.of("disk"), nextUnit);

        // With the carry at the rebuild: the island's unit of this tick loads it, Main has nothing left.
        Queue<String> global2 = new ConcurrentLinkedQueue<>(List.of("disk"));
        Queue<String> island2 = new ConcurrentLinkedQueue<>();
        assertEquals(1, FreshBlockEntities.carry(global2, s -> island2));
        List<String> unitOfTick2 = new ArrayList<>();
        FreshBlockEntities.drain(island2, s -> false, none, unitOfTick2::add);
        FreshBlockEntities.drain(global2, s -> false, s -> island2, s -> fail("loaded on Main"));
        assertEquals(List.of("disk"), unitOfTick2);
        assertTrue(global2.isEmpty() && island2.isEmpty());
    }

    @Test
    void theRebuildCarriesAfterTheDomainAssignmentAndBeforeItReturns() throws Exception {
        String source = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/RegionizedServer.java"));
        int start = source.indexOf("private void rebuildIslandsBody() {");
        int end = source.indexOf("\n    }\n", start);
        assertTrue(start >= 0 && end > start);
        String body = source.substring(start, end);
        String call = "if (asyncActive) {\n            FreshBlockEntities.carryAtRebuild(this);\n        }";
        int carry = body.indexOf(call);
        assertTrue(carry >= 0, "the rebuild carries the onLoad queues while async islands run");
        assertEquals(body.indexOf("FreshBlockEntities.carryAtRebuild("),
                body.lastIndexOf("FreshBlockEntities.carryAtRebuild("), "one carry");
        assertEquals(1, source.split("FreshBlockEntities\\.carryAtRebuild\\(", -1).length - 1,
                "no other caller");
        int registry = body.indexOf("islandRegistry.applyRebuild(");
        int domains = body.indexOf("completeTopologyDomainRebaseFixedPoint(");
        int links = body.indexOf("CrossDimLinks.onRebuild(this);");
        assertTrue(registry >= 0 && registry < domains && domains < carry,
                "the carry reads the owners after the registry and the cell domains committed");
        assertTrue(carry < links, "inside the rebuild's quiesce window");
    }

    @Test
    void anAppendAfterTheRetirementGoesToTheOrphans() {
        Queue<Integer> island = new ConcurrentLinkedQueue<>(List.of(1, 2));
        Queue<Integer> orphans = new ConcurrentLinkedQueue<>();
        AtomicBoolean retired = new AtomicBoolean();
        retired.set(true);
        assertEquals(2, FreshBlockEntities.moveAll(island, orphans));
        FreshBlockEntities.enqueue(island, retired::get, orphans, 3);
        assertTrue(island.isEmpty());
        assertEquals(List.of(1, 2, 3), new ArrayList<>(orphans));
    }

    @Test
    void everyEntryIsLoadedExactlyOnceAcrossARetirementWithConcurrentAppends() throws Exception {
        for (int round = 0; round < 20; round++) {
            Queue<Integer> island = new ConcurrentLinkedQueue<>();
            Queue<Integer> orphans = new ConcurrentLinkedQueue<>();
            AtomicBoolean retired = new AtomicBoolean();
            ConcurrentHashMap<Integer, AtomicInteger> loads = new ConcurrentHashMap<>();
            int writers = 4;
            int perWriter = 5_000;
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                int base = w * perWriter;
                Thread t = new Thread(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    for (int i = 0; i < perWriter; i++) {
                        FreshBlockEntities.enqueue(island, retired::get, orphans, base + i);
                    }
                });
                threads.add(t);
                t.start();
            }
            // The island's unit drains while it lives; it is not running when the rebuild retires it.
            AtomicBoolean unitStop = new AtomicBoolean();
            Thread unit = new Thread(() -> {
                while (!unitStop.get()) {
                    FreshBlockEntities.drain(island, s -> false, s -> null,
                            s -> loads.computeIfAbsent(s, k -> new AtomicInteger()).incrementAndGet());
                }
            });
            unit.start();
            start.countDown();
            Thread.sleep(2);
            unitStop.set(true);
            unit.join();
            // The rebuild (Main, island quiesced) retires it while the writers keep appending.
            retired.set(true);
            FreshBlockEntities.moveAll(island, orphans);
            for (Thread t : threads) t.join();
            // Main drains the orphans.
            FreshBlockEntities.drain(orphans, s -> false, s -> null,
                    s -> loads.computeIfAbsent(s, k -> new AtomicInteger()).incrementAndGet());
            assertTrue(island.isEmpty(), "round " + round + ": the retired island kept " + island.size());
            assertEquals(writers * perWriter, loads.size(), "round " + round);
            for (var e : loads.entrySet()) {
                assertEquals(1, e.getValue().get(), "round " + round + " entry " + e.getKey());
            }
        }
    }
}

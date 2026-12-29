package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.ObjLongConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The light engine hears of an island's block changes between two of its ticks. */
@Isolated
class OwedLightTest {
    private static final BlockPos LAMP = new BlockPos(5, 70, 9);
    private static final BlockPos ROOF = new BlockPos(6, 90, 9);
    /** In the cell of the fixture's second island. */
    private static final BlockPos FAR = new BlockPos(16 * 8 * 5 + 3, 70, 9);

    @BeforeAll
    static void bootstrap() {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @BeforeEach
    void clock() {
        assumeTrue(MainClock.ENABLED, "Main clock on (default)");
        MainClock.resetForTest();
    }

    @AfterEach
    void reset() {
        MainClock.resetForTest();
    }

    @Test
    void theEngineHearsOfEachBlockOnceAndOfTheLastStateOfASection() throws Exception {
        try (World w = new World()) {
            OwedLight light = w.f.island.light;
            long section = SectionPos.asLong(LAMP);
            light.addBlock(LAMP.asLong(), 7L);
            light.addSection(section, false, 7L);
            light.addBlock(LAMP.asLong(), 7L);
            light.addSection(section, true, 7L);
            light.handOver(w.f.runtime);
            light.handOver(w.f.runtime);
            assertEquals(List.of(section(LAMP, true), block(LAMP), "start"), w.engine.heard);
        }
    }

    /** The queue of vanilla's engine keeps the order of the tasks of one chunk, not of the tasks of two chunks. */
    @Test
    void theEngineHearsOfTheLastStateOfASectionLast() throws Exception {
        try (World w = new World()) {
            Queue<Runnable> dispatcherThread = new ArrayDeque<>(), lightThread = new ArrayDeque<>();
            ChunkTaskDispatcher queue =
                    new ChunkTaskDispatcher(new ConsecutiveExecutor(lightThread::add, "light"), dispatcherThread::add);
            // As ThreadedLevelLightEngineMixin.
            w.engine.queue = (chunkKey, task) -> queue.submit(task, chunkKey, () -> 0);
            Map<SectionPos, Boolean> last = new HashMap<>();
            Random random = new Random(26_4);
            for (int tick = 0; tick < 60; tick++) {
                for (int change = 0; change < 4; change++) {
                    BlockPos pos = LAMP.offset(16 * random.nextInt(4), 0, 16 * random.nextInt(4));
                    boolean empty = random.nextBoolean();
                    w.f.island.light.addBlock(pos.asLong(), tick);
                    w.f.island.light.addSection(SectionPos.asLong(pos), empty, tick);
                    last.put(SectionPos.of(pos), empty);
                }
                w.f.island.light.handOver(w.f.runtime);
                while (!dispatcherThread.isEmpty()) dispatcherThread.poll().run();
                // The light engine is a few ticks behind.
                if (tick % 5 == 4 && !lightThread.isEmpty()) lightThread.poll().run();
            }
            while (!dispatcherThread.isEmpty() || !lightThread.isEmpty()) {
                (dispatcherThread.isEmpty() ? lightThread : dispatcherThread).poll().run();
            }
            assertEquals(last, w.engine.sections);
        }
    }

    @Test
    void twoThreadsThatHandOverDoNotOvertakeEachOther() throws Exception {
        try (World w = new World()) {
            OwedLight light = w.f.island.light;
            Thread sweep = new Thread(() -> {
                light.addSection(SectionPos.asLong(LAMP), false, 11L);
                light.handOver(w.f.runtime);
            });
            w.engine.onHearing = () -> {
                w.engine.onHearing = () -> {};
                sweep.start();
                while (sweep.getState() != Thread.State.BLOCKED && sweep.getState() != Thread.State.TERMINATED) {
                    Thread.onSpinWait();
                }
            };
            light.addSection(SectionPos.asLong(LAMP), true, 10L);
            light.handOver(w.f.runtime);
            sweep.join();
            assertEquals(List.of(section(LAMP, true), "start", section(LAMP, false), "start"), w.engine.heard);
        }
    }

    @Test
    void theServerThreadsChangesAheadOfAnIslandsTickWaitForItsEnd() throws Exception {
        try (World w = new World()) {
            w.f.island.logicalTick = 10L;
            MainClock.publishForTest(10L, 0L, 50L);
            assertFalse(OwedLight.checkLater(w.f.level, LAMP), "between two ticks the engine starts at once, as in vanilla");
            // The packets of players come right ahead of the tick.
            MainClock.notePackets();
            assertTrue(OwedLight.checkLater(w.f.level, LAMP), "a player's command ahead of tick 11");
            MainClock.noteTickStart(w.f.server);
            assertTrue(OwedLight.checkLater(w.f.level, LAMP), "ahead of tick 11");
            assertTrue(OwedLight.sectionLater(w.f.level, ROOF, false));
            MainClock.publishForTest(11L, 0L, 50L);
            assertTrue(OwedLight.checkLater(w.f.level, ROOF), "the island did not run tick 11 yet");
            assertFalse(OwedLight.checkLater(w.f.level, new BlockPos(100_000, 70, 0)), "no island has this chunk");
            assertEquals(List.of(), w.engine.heard);

            w.f.island.light.handOver(w.f.runtime);
            w.f.island.logicalTick = 11L;
            assertEquals(List.of(section(ROOF, false), block(LAMP), block(ROOF), "start"), sorted(w.engine.heard));
            assertFalse(OwedLight.checkLater(w.f.level, LAMP), "what comes after the island's tick 11 shows in tick 12");
            w.f.island.domain.unitGameTime = 12L;
            assertTrue(OwedLight.checkLater(w.f.level, LAMP), "for an island in the middle of a tick, as in a sprint of its own");
            assertEquals(4, w.engine.heard.size());
        }
        String server = TestSources.fabroliaSource("common/mixin/server/MinecraftServerMixin.java");
        String packets = "@Inject(method = \"processPacketsAndTick(Z)V\", at = @At(\"HEAD\"))\n"
                + "    private void fabrolia$noteThePacketsOfTheTick(boolean sprinting, CallbackInfo ci) {\n"
                + "        MainClock.notePackets();";
        assertTrue(server.contains(packets));
    }

    @Test
    void whereNoTickIsToComeTheEngineHearsOfItAtOnce() throws Exception {
        try (World w = new World()) {
            MainClock.publishForTest(10L, 0L, 50L);
            assertTrue(OwedLight.checkLater(w.f.level, LAMP));
            w.runs(false);
            assertFalse(OwedLight.checkLater(w.f.level, LAMP), "a frozen server");
            w.runs(true);
            AtomicBoolean later = new AtomicBoolean(true);
            Thread mod = new Thread(() -> later.set(OwedLight.checkLater(w.f.level, LAMP)));
            mod.start();
            mod.join();
            assertFalse(later.get(), "a mod's thread");
            w.f.runtime.asyncActive = false;
            assertFalse(OwedLight.checkLater(w.f.level, LAMP), "no clocks of their own");
        }
    }

    @Test
    void aChangeThatTheEngineHearsOfAtOnceComesBehindWhatStillWaitsForItsChunk() throws Exception {
        try (World w = new World()) {
            BlockPos next = LAMP.east(16);
            MainClock.publishForTest(10L, 0L, 50L);
            assertTrue(OwedLight.sectionLater(w.f.level, LAMP, true), "the last block of a section goes");
            assertTrue(OwedLight.checkLater(w.f.level, LAMP));
            assertTrue(OwedLight.checkLater(w.f.level, next));
            w.runs(false);
            assertFalse(OwedLight.sectionLater(w.f.level, LAMP, false), "a frozen server: the block comes back");
            assertEquals(List.of(section(LAMP, true), block(LAMP), "start"), w.engine.heard);
            assertFalse(OwedLight.checkLater(w.f.level, LAMP));
            assertEquals(3, w.engine.heard.size());
            assertFalse(OwedLight.checkLater(w.f.level, next));
            assertEquals(List.of(block(next), "start"), w.engine.heard.subList(3, 5));
        }
    }

    @Test
    void anIslandsOwnChangesWaitInItsTickOnly() throws Exception {
        try (World w = new World()) {
            w.f.pool.start();
            MainClock.publishForTest(10L, 0L, 50L);
            w.f.island.logicalTick = 10L;
            List<Boolean> later = new ArrayList<>();
            IslandMainCallTest.runUnits(w.f, List.of(() -> {
                later.add(OwedLight.checkLater(w.f.level, LAMP));
                later.add(OwedLight.checkLater(World.OTHER_LEVEL, LAMP));
                w.f.island.domain.unitGameTime = 10L;
                later.add(OwedLight.checkLater(w.f.level, LAMP));
            }));
            assertEquals(List.of(true, false, false), later);
        }
    }

    @Test
    void nothingStaysWithAnIslandThatStandsStill() throws Exception {
        try (World w = new World()) {
            MainClock.publishForTest(10L, 0L, 50L);
            MainClock.notePackets();
            assertTrue(OwedLight.checkLater(w.f.level, LAMP));
            MainClock.publishForTest(11L, 0L, 50L);
            MainClock.noteTickEnd();
            assertEquals(List.of(), w.engine.heard, "its tick 11 is to come");
            w.tick(10L + OwedLight.LONGEST_WAIT);
            assertEquals(List.of(), w.engine.heard, "a slow island");
            w.tick(11L + OwedLight.LONGEST_WAIT);
            assertEquals(2, w.engine.heard.size(), "it does not get on");

            assertTrue(OwedLight.checkLater(w.f.level, LAMP));
            w.runs(false);
            w.f.island.unitClaim.set(true);
            w.tick(12L + OwedLight.LONGEST_WAIT);
            assertEquals(2, w.engine.heard.size(), "its last tick before the freeze still runs");
            w.f.island.unitClaim.set(false);
            w.tick(12L + OwedLight.LONGEST_WAIT);
            assertEquals(4, w.engine.heard.size(), "a frozen server");

            w.runs(true);
            assertTrue(OwedLight.checkLater(w.f.level, LAMP));
            w.f.island.logicalTick = 12L + OwedLight.LONGEST_WAIT;
            MainClock.notePackets();
            assertTrue(OwedLight.checkLater(w.f.level, ROOF), "a console command while an empty server pauses");
            MainClock.noteTickEnd();
            assertEquals(7, w.engine.heard.size());
            assertFalse(OwedLight.checkLater(w.f.level, ROOF), "a task of a mod between two ticks of the pause");
        }
    }

    @Test
    void aRebuildCarriesTheChangesToTheIslandThatHasTheChunkNow() throws Exception {
        try (World w = new World()) {
            IslandRegistry.PIsland first = w.f.island, second = w.f.extra.getFirst();
            MainClock.publishForTest(10L, 0L, 50L);
            second.logicalTick = 10L;
            // The first island keeps LAMP. FAR was its too, and is the second one's now, which has run tick 10 already.
            first.light.addBlock(LAMP.asLong(), 9L);
            first.light.addBlock(FAR.asLong(), 9L);
            first.light.addSection(SectionPos.asLong(FAR), false, 9L);
            OwedLight.carryAtRebuild(w.f.runtime);
            assertEquals(List.of(section(FAR, false), block(FAR), "start"), w.engine.heard, "no tick 10 to wait for");
            MainClock.notePackets();
            // An island that ended in this rebuild, and the one that goes on, for the same chunk.
            w.f.runtime.islandRegistry.lightOfEndedIslands.addSection(SectionPos.asLong(FAR), false, 9L);
            w.f.runtime.islandRegistry.lightOfEndedIslands.addBlock(FAR.above().asLong(), 9L);
            first.light.addBlock(FAR.asLong(), 10L);
            first.light.addSection(SectionPos.asLong(FAR), true, 10L);
            OwedLight.carryAtRebuild(w.f.runtime);
            assertEquals(3, w.engine.heard.size());
            second.light.handOver(w.f.runtime);
            assertEquals(4, w.engine.heard.size() - 3, "at the end of the second island's tick 11");
            assertEquals(section(FAR, true), w.engine.heard.get(3), "the later state");
            first.light.handOver(w.f.runtime);
            assertEquals(List.of(block(LAMP), "start"), w.engine.heard.subList(7, 9));
            OwedLight.carryAtRebuild(w.f.runtime);
            assertEquals(9, w.engine.heard.size(), "carried once");
        }
    }

    @Test
    void aRebuildDoesNotChangeTheAgeOfAChange() throws Exception {
        try (World w = new World()) {
            IslandRegistry.PIsland first = w.f.island, second = w.f.extra.getFirst();
            MainClock.publishForTest(30L, 0L, 50L);
            BlockPos next = LAMP.east(16);
            first.light.addBlock(LAMP.asLong(), 5L);
            first.light.addBlock(next.asLong(), 30L);
            second.light.addBlock(FAR.asLong(), 30L);
            OwedLight.carryAtRebuild(w.f.runtime);
            OwedLight.sweep(false);
            assertEquals(List.of(block(LAMP), block(next), "start"), w.engine.heard, "the island that does not get on, only");
        }
    }

    @Test
    void anIslandThatEndsLeavesItsChangesToTheRebuild() throws Exception {
        try (World w = new World()) {
            MainClock.publishForTest(10L, 0L, 50L);
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            IslandRegistry registry = w.f.runtime.islandRegistry;
            registry.applyRebuildCells(List.of(LongArrayList.of(w.cell(FAR))), 10L);
            assertTrue(w.f.island.retired);
            w.f.island.light.handOver(w.f.runtime);
            assertEquals(List.of(), w.engine.heard, "it has nothing left itself");
            w.f.runtime.regionizer().regionForGridKey(w.cell(LAMP)).domain = w.f.runtime.globalDomain;
            OwedLight.carryAtRebuild(w.f.runtime);
            assertEquals(List.of(block(LAMP), "start"), w.engine.heard);
            OwedLight.carryAtRebuild(w.f.runtime);
            assertEquals(2, w.engine.heard.size());
        }
    }

    @Test
    void whoNeedsTheLightOfAChunkGetsItsChangesFirst() throws Exception {
        try (World w = new World()) {
            BlockPos next = LAMP.east(16);
            long chunk = ChunkPos.containing(LAMP).pack();
            assertFalse(OwedLight.tellOfChunk(w.f.level, chunk));
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            w.f.island.light.addSection(SectionPos.asLong(LAMP), false, 10L);
            w.f.island.light.addBlock(next.asLong(), 10L);
            w.f.island.light.addSection(SectionPos.asLong(next), false, 10L);
            assertFalse(OwedLight.tellOfChunk(w.f.level, ChunkPos.containing(FAR).pack()));
            assertFalse(OwedLight.tellOfChunk(w.f.level, ChunkPos.containing(LAMP.west(16)).pack()));
            assertEquals(List.of(), w.engine.heard, "other chunks");
            assertTrue(OwedLight.tellOfChunk(w.f.level, chunk));
            assertEquals(List.of(section(LAMP, false), block(LAMP), "start"), w.engine.heard);
            w.f.island.light.handOver(w.f.runtime);
            assertEquals(List.of(section(next, false), block(next), "start"), w.engine.heard.subList(3, 6));

            assertTrue(OwedLight.tellOfChunk(w.f.level, ChunkPos.containing(next).pack()), "the engine can still be at it");
            assertFalse(OwedLight.tellOfChunk(w.f.level, ChunkPos.containing(next).pack()));
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            assertTrue(OwedLight.tellOfChunk(w.f.level, chunk));
            assertFalse(OwedLight.tellOfChunk(w.f.level, chunk));
            w.f.island.light.handOver(w.f.runtime);
            assertEquals(8, w.engine.heard.size(), "nothing is left");
        }
        String engine = TestSources.fabroliaSource("common/mixin/server/ThreadedLevelLightEngineMixin.java");
        assertTrue(engine.contains("@Inject(method = \"updateChunkStatus\", at = @At(\"HEAD\"))"));
        // Vanilla's own engine: one task for all of a chunk, not one for each change (scenes with lamps in sections that empty).
        assertTrue(engine.contains("() -> changes.tell(super::updateSectionStatus, super::checkBlock));"));
        // The exit portal of the End, and C2ME's way to save a chunk.
        String map = TestSources.fabroliaSource("common/mixin/server/ChunkMapMixin.java");
        assertTrue(map.contains("@Inject(method = \"waitForLightBeforeSending\", at = @At(\"HEAD\"))"));
        String c2me = TestSources.fabroliaSource("common/mixin/c2me/FabroliaC2meChunkTeardownMixin.java");
        assertTrue(c2me.indexOf("OwedLight.tellOfChunk(level, chunkKey);") < c2me.indexOf("return original.call(lightEngine"));
        assertTrue(c2me.contains("tick == null ? light.get() : tick.thenCompose(over -> light.get()"));
    }

    /** ChunkMap saves a chunk with the light that the engine has for it at that moment. */
    @Test
    void aChunkIsSavedOnceTheEngineKnowsItsLastChanges() throws Exception {
        try (World w = new World()) {
            w.f.pool.start();
            Unloads unloads = new Unloads(w);
            Runnable unload = unloads.of(LAMP);
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            unload.run();
            assertEquals(Map.of(ChunkPos.containing(LAMP).pack(), unload), unloads.unloading, "the engine finds it here");
            unloads.atProcessHead();
            assertEquals(List.of(block(LAMP), "start"), w.engine.heard);
            unloads.atProcessHead();
            assertEquals(0, unloads.saved, "the engine has not worked it in yet");
            assertFalse(w.f.island.unitClaim.get(), "the island goes on");
            assertEquals(List.of(unload), List.copyOf(unloads.deferred), "a level save would find it");
            w.engine.done.complete(null);
            unloads.atProcessHead();
            assertEquals(1, unloads.saved);
            assertTrue(unloads.deferred.isEmpty());
            assertTrue(unloads.unloading.isEmpty());

            // A level save holds all islands and leaves no unload behind.
            unloads.of(LAMP).run();
            w.engine.done = new CompletableFuture<>();
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            unloads.atProcessHead();
            assertEquals(1, unloads.deferred.size());
            unloads.levelSave();
            assertEquals(2, unloads.saved);
            assertTrue(unloads.deferred.isEmpty());
        }
        // To vanilla's engine a chunk that it does not see is full of bedrock. This one is out of the map already.
        assertTrue(TestSources.fabroliaSource("common/mixin/server/ServerChunkCacheMixin.java")
                .contains("@ModifyExpressionValue(method = \"getChunkForLighting\""));
    }

    /** The server has no time for unloads, the chunk comes back in the meantime and leaves again. */
    @Test
    void theLastOfTwoUnloadsOfAChunkWaitsForTheLight() throws Exception {
        try (World w = new World()) {
            w.f.pool.start();
            Unloads unloads = new Unloads(w);
            Runnable first = unloads.of(LAMP), second = unloads.again(LAMP);
            first.run();
            second.run();
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            unloads.atProcessHead();
            assertEquals(List.of(block(LAMP), "start"), w.engine.heard);
            assertEquals(0, unloads.saved, "the engine has not worked it in yet");
            assertEquals(List.of(second), List.copyOf(unloads.deferred));
            assertEquals(1, unloads.unloading.size(), "the engine still finds the chunk");
            w.engine.done.complete(null);
            unloads.atProcessHead();
            assertEquals(1, unloads.saved);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReplacementUnloadInheritsTheLightAlreadySentToTheEngine(boolean retireFirst) throws Exception {
        try (World w = new World()) {
            w.f.pool.start();
            Unloads unloads = new Unloads(w);
            unloads.of(LAMP).run();
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            unloads.atProcessHead();
            assertEquals(List.of(block(LAMP), "start"), w.engine.heard);
            long key = ChunkPos.containing(LAMP).pack();
            ChunkHolder holder = unloads.pending.remove(key);
            if (retireFirst) unloads.atProcessHead();
            unloads.pending.put(key, holder);
            unloads.again(LAMP).run();
            unloads.atProcessHead();
            assertEquals(0, unloads.saved, "the first task consumed the notice, not the work");
            w.engine.done.complete(null);
            unloads.atProcessHead();
            assertEquals(1, unloads.saved);
            assertTrue(unloads.unloading.isEmpty());
        }
    }

    /** In vanilla a save comes between two unloads, never into one. */
    @Test
    void aLevelSaveInTheWaitForAnIslandUnloadsWhatWaits() throws Exception {
        try (World w = new World()) {
            w.f.pool.start();
            Unloads unloads = new Unloads(w);
            unloads.of(LAMP).run();
            unloads.of(LAMP.east(16)).run();
            assertEquals(2, unloads.deferred.size());
            AtomicBoolean ticks = new AtomicBoolean();
            AtomicInteger savedInTheWait = new AtomicInteger();
            IslandMainCallTest.runUnits(w.f, List.of(() -> {
                ticks.set(true);
                IslandMainCall.run("a save", () -> {
                    unloads.levelSave();
                    savedInTheWait.set(unloads.saved);
                });
            }), () -> {
                if (ticks.get()) unloads.atProcessHead();
            });
            assertEquals(2, savedInTheWait.get());
            assertEquals(2, unloads.saved, "each once");
            assertTrue(unloads.deferred.isEmpty());
        }
        String map = TestSources.fabroliaSource("common/mixin/server/ChunkMapMixin.java");
        assertTrue(map.contains("if (deferred == null || draining && !levelSave) return;"));
        assertTrue(map.contains("fabrolia$drainingOwnerUnloads = draining;"));
    }

    @Test
    void aListenerOfAnUnloadMaySaveTheLevel() throws Exception {
        try (World w = new World()) {
            w.f.pool.start();
            Unloads unloads = new Unloads(w);
            unloads.listener = () -> {
                unloads.listener = () -> {};
                unloads.levelSave();
            };
            unloads.of(LAMP).run();
            unloads.of(LAMP.east(16)).run();
            unloads.atProcessHead();
            assertEquals(2, unloads.saved);
            assertTrue(unloads.deferred.isEmpty());
        }
    }

    /** Vanilla saves all chunks after a failure. This one is in no other place any more. */
    @Test
    void anUnloadThatDidNotBeginOutlivesAFailure() throws Exception {
        World w = new World();
        try {
            w.f.pool.start();
            Unloads unloads = new Unloads(w);
            Runnable waits = unloads.of(LAMP), comes = unloads.of(LAMP.east(16));
            waits.run();
            RegionScheduler.publishFatalFailure(new IllegalStateException("an island failed"));
            assertThrows(IllegalStateException.class, unloads::atProcessHead);
            assertThrows(IllegalStateException.class, comes::run);
            assertEquals(List.of(waits, comes), List.copyOf(unloads.deferred));
            assertEquals(0, unloads.saved);
        } finally {
            try {
                w.close();
            } catch (Throwable failed) {
                // The pool stops with the failure.
            }
        }
    }

    /** It took the chunk out of the map before it failed. */
    @Test
    void anUnloadThatFailedIsNotTriedAgain() throws Exception {
        World w = new World();
        try {
            w.f.pool.start();
            Unloads unloads = new Unloads(w);
            unloads.of(LAMP).run();
            unloads.listener = () -> {
                throw new AssertionError("a listener of a mod");
            };
            assertThrows(AssertionError.class, unloads::atProcessHead);
            assertEquals(1, unloads.saved);
            unloads.atProcessHead();
            assertEquals(1, unloads.saved);
            assertTrue(unloads.deferred.isEmpty());
        } finally {
            try {
                w.close();
            } catch (Throwable failed) {
                // The pool stops with the failure.
            }
        }
    }

    /** ScalableLux without C2ME passes what it hears on to the server thread. A later change there is not to overtake it. */
    @Test
    void anEngineOfTheServerThreadHearsOfTheChangesInTheirOrder() throws Exception {
        try (World w = new World()) {
            w.engine.everywhere = false;
            w.sees(LAMP);
            MainClock.publishForTest(10L, 0L, 50L);
            IslandRegistry.PIsland island = w.f.island;
            island.light.addSection(SectionPos.asLong(LAMP), false, 9L);
            onAWorker(() -> island.light.handOver(w.f.runtime));
            island.light.addSection(SectionPos.asLong(LAMP), true, 10L);
            island.light.addBlock(LAMP.asLong(), 10L);
            onAWorker(() -> island.light.handOver(w.f.runtime));
            island.logicalTick = 10L;
            assertEquals(List.of("start", "start"), w.engine.heard, "not on this thread");
            assertEquals(1, w.mainsChunkTasks.size(), "one task for both");
            assertFalse(OwedLight.sectionLater(w.f.level, LAMP, false), "a console command: the tick of the island is over");
            assertEquals(List.of(section(LAMP, true), block(LAMP), "start"), w.engine.heard.subList(2, 5), "ahead of that");
            w.mainsChunkTasks.poll().run();
            assertEquals(5, w.engine.heard.size(), "nothing is left");
            island.light.addBlock(LAMP.asLong(), 11L);
            onAWorker(() -> assertTrue(OwedLight.tellOfChunk(w.f.level, ChunkPos.containing(LAMP).pack())));
            assertEquals(1, w.mainsChunkTasks.size());
            w.mainsChunkTasks.poll().run();
            assertEquals(List.of(block(LAMP), "start"), w.engine.heard.subList(6, 8));
        }
        String engine = TestSources.fabroliaSource("common/mixin/server/ThreadedLevelLightEngineMixin.java");
        assertTrue(engine.contains(
                "return ((Object) this).getClass() == ThreadedLevelLightEngine.class || ScalableLuxTickets.ON_ANY_THREAD;"));
    }

    /** ScalableLux drops a change of a chunk that is out of sight. In vanilla the change itself holds the chunk. */
    @Test
    void aChunkComesBackForTheLightOfItsLastChanges() throws Exception {
        try (World w = new World()) {
            w.engine.everywhere = false;
            w.f.pool.start();
            MainClock.publishForTest(10L, 0L, 50L);
            Unloads unloads = new Unloads(w);
            unloads.of(LAMP.east(16)).run();
            unloads.of(LAMP).run();
            // The island's tick switches the lamp and ends, while the server thread takes the chunks out of the map.
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            onAWorker(() -> w.f.island.light.handOver(w.f.runtime));
            w.mainsChunkTasks.poll().run();
            // /save-off stops the unloads, not the clock.
            w.tick(11L + OwedLight.LONGEST_WAIT);
            assertEquals(List.of("start"), w.engine.heard);
            unloads.atProcessHead();
            assertEquals(List.of(block(LAMP), "start"), w.engine.heard.subList(1, 3));
            assertTrue(unloads.pending.isEmpty(), "it is loaded again");
            assertEquals(1, unloads.saved, "the other one owes nothing");
            unloads.atProcessHead();
            assertEquals(1, unloads.saved, "it unloads anew once the engine lets it go");
            assertTrue(unloads.deferred.isEmpty());

            // Somebody else brings it back.
            unloads.of(LAMP);
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            w.f.island.light.handOver(w.f.runtime);
            OwedLight.sweep(false);
            assertEquals(4, w.engine.heard.size());
            w.sees(LAMP);
            OwedLight.sweep(false);
            assertEquals(List.of(block(LAMP), "start"), w.engine.heard.subList(4, 6));

            // A level save takes it as it is.
            unloads.of(LAMP).run();
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            w.f.island.light.handOver(w.f.runtime);
            unloads.levelSave();
            assertEquals(2, unloads.saved);
            OwedLight.sweep(false);
            assertEquals(List.of("start", block(LAMP), "start"), w.engine.heard.subList(6, 9), "nothing is kept for good");

            // The server stops.
            unloads.of(LAMP);
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            OwedLight.handOverAll(w.f.runtime);
            assertEquals(List.of("start", block(LAMP), "start"), w.engine.heard.subList(9, 12));
            assertTrue(unloads.pending.isEmpty(), "it is loaded again");
        }
    }

    /** Main empties the list between an island's look at it and its request. */
    @Test
    void aRequestThatComesTooLateDoesNotSwallowTheNextOne() throws Exception {
        try (World w = new World()) {
            w.engine.everywhere = false;
            w.sees(LAMP);
            LitLevel level = (LitLevel) w.f.level;
            Thread main = Thread.currentThread();
            AtomicInteger asked = new AtomicInteger();
            CompletableFuture<Void> looked = new CompletableFuture<>(), emptied = new CompletableFuture<>();
            level.onChunkSource = () -> {
                // First for the engine, then behind the look at the list.
                if (Thread.currentThread() == main || asked.incrementAndGet() != 2) return;
                looked.complete(null);
                emptied.join();
            };
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            Thread worker = new Thread(() -> w.f.island.light.handOver(w.f.runtime));
            worker.start();
            looked.get(10, TimeUnit.SECONDS);
            OwedLight.sweep(false);
            emptied.complete(null);
            worker.join();
            level.onChunkSource = null;
            assertTrue(w.engine.heard.contains(block(LAMP)));
            while (!w.mainsChunkTasks.isEmpty()) w.mainsChunkTasks.poll().run();
            w.f.island.light.addBlock(LAMP.asLong(), 11L);
            onAWorker(() -> w.f.island.light.handOver(w.f.runtime));
            assertEquals(1, w.mainsChunkTasks.size(), "the server thread is asked again");
        }
    }

    @Test
    void theStopLeavesNothingBehind() throws Exception {
        try (World w = new World()) {
            w.f.island.light.addBlock(LAMP.asLong(), 10L);
            w.f.extra.getFirst().light.addBlock(FAR.asLong(), 10L);
            OwedLight.handOverAll(w.f.runtime);
            assertEquals(4, w.engine.heard.size());
        }
        String scheduler = TestSources.fabroliaSource("common/regions/RegionScheduler.java");
        String end = scheduler.substring(scheduler.indexOf("Throwable finishQuiescedRuntime("));
        assertTrue(end.substring(0, end.indexOf("return failure;")).contains("OwedLight.handOverAll(rs)"));
        String rebuild = TestSources.fabroliaSource("common/regions/RegionizedServer.java");
        assertTrue(rebuild.indexOf("OwedLight.carryAtRebuild(this)") > rebuild.indexOf("islandRegistry.applyRebuild(result"));
        String server = TestSources.fabroliaSource("common/mixin/server/MinecraftServerMixin.java");
        assertTrue(server.indexOf("MainClock.noteTickEnd()") > server.indexOf("MainClock.noteTickStart(server)"));
    }

    private static void onAWorker(Runnable body) throws Exception {
        CompletableFuture.runAsync(body, task -> new Thread(task, "an island's worker").start()).get(10, TimeUnit.SECONDS);
    }

    private static String section(BlockPos pos, boolean empty) {
        return "section " + SectionPos.of(pos).toShortString() + (empty ? " empty" : " filled");
    }

    private static String block(BlockPos pos) {
        return "block " + pos.toShortString();
    }

    /** The blocks of a chunk come in no certain order. */
    private static List<String> sorted(List<String> heard) {
        List<String> sorted = new ArrayList<>(heard);
        int blocks = 0;
        while (!sorted.get(blocks).startsWith("block")) blocks++;
        sorted.subList(blocks, sorted.size() - 1).sort(null);
        return sorted;
    }

    /** Two islands, whose chunks have regions, in a level with a light engine that notes what it hears. */
    private static final class World implements AutoCloseable {
        static final ServerLevel OTHER_LEVEL = TickDomainsProductionPathTest.TestLevel.alloc();
        final Fixture f = new Fixture(LitLevel.class, 1, new long[] {new RegionGrid(RegionGrid.DEFAULT_SHIFT).keyFor(ChunkPos.pack(FAR))});
        final Engine engine = Engine.create();
        final Long2ObjectLinkedOpenHashMap<ChunkHolder> visible = new Long2ObjectLinkedOpenHashMap<>();
        final Queue<Runnable> mainsChunkTasks = new ConcurrentLinkedQueue<>();

        World() throws Exception {
            LitChunks chunks = TestUnsafe.allocate(LitChunks.class);
            LitChunkMap map = TestUnsafe.allocate(LitChunkMap.class);
            ServerChunkCache.MainThreadExecutor executor = TestUnsafe.allocate(ServerChunkCache.MainThreadExecutor.class);
            TestUnsafe.set(ServerChunkCache.class, chunks, "lightEngine", engine);
            TestUnsafe.set(ServerChunkCache.class, chunks, "chunkMap", map);
            TestUnsafe.set(ServerChunkCache.class, chunks, "mainThread", Thread.currentThread());
            TestUnsafe.set(ServerChunkCache.class, chunks, "mainThreadProcessor", executor);
            TestUnsafe.set(ChunkMap.class, map, "visibleChunkMap", visible);
            TestUnsafe.set(ServerChunkCache.MainThreadExecutor.class, executor, "this$0", chunks);
            TestUnsafe.set(BlockableEventLoop.class, executor, "pendingRunnables", mainsChunkTasks);
            ((LitLevel) f.level).chunks = chunks;
            f.runtime.regionizer().regionForGridKey(cell(LAMP)).domain = f.island.domain;
            f.runtime.regionizer().regionForGridKey(cell(FAR)).domain = f.extra.getFirst().domain;
        }

        long cell(BlockPos pos) {
            return f.runtime.regionizer().grid.keyFor(ChunkPos.pack(pos));
        }

        void sees(BlockPos pos) throws Exception {
            visible.put(ChunkPos.containing(pos).pack(), TestUnsafe.allocate(ChunkHolder.class));
        }

        void runs(boolean normally) throws Exception {
            TestUnsafe.set(TickRateManager.class, f.server.tickRateManager(), "runGameElements", normally);
        }

        /** Main's whole tick {@code tick}, in which no island gets on. */
        void tick(long tick) {
            MainClock.notePackets();
            MainClock.publishForTest(tick, 0L, 50L);
            MainClock.noteTickEnd();
        }

        @Override
        public void close() throws Exception {
            f.close();
        }
    }

    /** ChunkMap's unloads, out of sight already, with the task that waits for their island. */
    private static final class Unloads {
        final Long2ObjectLinkedOpenHashMap<ChunkHolder> pending = new Long2ObjectLinkedOpenHashMap<>();
        final Queue<Runnable> deferred = new ConcurrentLinkedQueue<>();
        final World world;
        final Constructor<?> task;
        final Method due;
        final ConcurrentHashMap<Long, Runnable> unloading = new ConcurrentHashMap<>();
        int saved;
        Runnable listener = () -> {};

        Unloads(World world) throws Exception {
            this.world = world;
            TestUnsafe.set(RegionizedServer.class, world.f.runtime, "quiescedIslands", new ArrayList<>());
            LitChunks chunks = (LitChunks) world.f.level.getChunkSource();
            chunks.pending = pending;
            chunks.visible = world.visible;
            ((LitChunkMap) chunks.chunkMap).unloads = this;
            Class<?> type = Class.forName("com.axalotl.fabrolia.common.mixin.server.ChunkMapMixin$FabroliaOwnerSafeUnloadTask");
            task = type.getDeclaredConstructor(ServerLevel.class, long.class, ChunkHolder.class,
                    Long2ObjectLinkedOpenHashMap.class, ConcurrentLinkedQueue.class, ConcurrentHashMap.class, Runnable.class);
            task.setAccessible(true);
            due = type.getDeclaredMethod("runDue", ConcurrentLinkedQueue.class);
            due.setAccessible(true);
        }

        Runnable of(BlockPos pos) throws Exception {
            long chunk = ChunkPos.containing(pos).pack();
            world.visible.remove(chunk);
            pending.put(chunk, TestUnsafe.allocate(ChunkHolder.class));
            return again(pos);
        }

        Runnable again(BlockPos pos) throws Exception {
            long chunk = ChunkPos.containing(pos).pack();
            ChunkHolder holder = pending.get(chunk);
            return (Runnable) task.newInstance(world.f.level, chunk, holder, pending, deferred, unloading, (Runnable) () -> {
                if (!pending.remove(chunk, holder)) return;
                saved++;
                listener.run();
            });
        }

        void atProcessHead() {
            try {
                due.invoke(null, deferred);
            } catch (InvocationTargetException failed) {
                FailStops.<RuntimeException>rethrow(failed.getCause());
            } catch (IllegalAccessException impossible) {
                throw new AssertionError(impossible);
            }
        }

        void levelSave() {
            boolean took = world.f.runtime.quiesceAllIslands();
            try {
                atProcessHead();
            } finally {
                if (took) world.f.runtime.releaseAllIslands(null);
            }
        }
    }

    private static final class LitChunks extends ServerChunkCache {
        Long2ObjectLinkedOpenHashMap<ChunkHolder> pending, visible;

        private LitChunks() {
            super(null, null, null, null, null, null, 0, 0, false, null);
        }

        /** As vanilla's: the ticket brings a chunk back whose unload has not begun. */
        @Override
        public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean load) {
            assertTrue(load && status == ChunkStatus.FULL);
            ChunkHolder holder = pending.remove(ChunkPos.pack(x, z));
            if (holder != null) visible.put(ChunkPos.pack(x, z), holder);
            return null;
        }
    }

    private static final class LitChunkMap extends ChunkMap implements RegionTickingAccess {
        Unloads unloads;

        private LitChunkMap() {
            super(null, null, null, null, null, null, null, null, null, null, 0, false);
        }

        @Override
        public ChunkHolder fabrolia$unloading(long chunkKey) {
            return unloads != null && unloads.unloading.containsKey(chunkKey) ? unloads.pending.get(chunkKey) : null;
        }

        @Override
        public Iterable<ChunkHolder> fabrolia$visibleHolders() {
            throw new AssertionError();
        }

        @Override
        public void fabrolia$flushDeferredOwnerUnloads() {
            throw new AssertionError();
        }

        @Override
        public void fabrolia$forEachSpawnCountedPlayer(ObjLongConsumer<ServerPlayer> action) {
            throw new AssertionError();
        }

        @Override
        public boolean fabrolia$playerCloseEnoughForSpawning(ServerPlayer player, ChunkPos pos) {
            throw new AssertionError();
        }
    }

    private static final class LitLevel extends ServerLevel {
        ServerChunkCache chunks;
        volatile Runnable onChunkSource;

        private LitLevel() {
            super(null, null, null, null, null, null, null, false);
        }

        @Override
        public ServerChunkCache getChunkSource() {
            Runnable hook = onChunkSource;
            if (hook != null) hook.run();
            return chunks;
        }
    }

    static final class Engine extends ThreadedLevelLightEngine implements OwedLight.Starter {
        List<String> heard;
        Map<SectionPos, Boolean> sections;
        Runnable onHearing;
        /** How the engine takes the changes of a chunk in. */
        BiConsumer<Long, Runnable> queue;
        CompletableFuture<Void> done;
        boolean everywhere;

        private Engine() {
            super(null, null, false, null, null);
        }

        static Engine create() {
            try {
                Engine engine = TestUnsafe.allocate(Engine.class);
                engine.heard = new ArrayList<>();
                engine.sections = new HashMap<>();
                engine.onHearing = () -> {};
                engine.queue = (chunkKey, task) -> task.run();
                engine.done = new CompletableFuture<>();
                engine.everywhere = true;
                return engine;
            } catch (InstantiationException impossible) {
                throw new AssertionError(impossible);
            }
        }

        private void note(String what) {
            onHearing.run();
            heard.add(what);
        }

        @Override
        public void checkBlock(BlockPos pos) {
            note(block(pos));
        }

        @Override
        public void updateSectionStatus(SectionPos pos, boolean empty) {
            note(section(pos.origin(), empty));
            sections.put(pos, empty);
        }

        @Override
        public void fabrolia$hear(long chunkKey, OwedLight.Changes changes) {
            queue.accept(chunkKey, () -> changes.tell(this::updateSectionStatus, this::checkBlock));
        }

        @Override
        public void fabrolia$startBehindQueue(long chunkKey) {
            note("start");
        }

        @Override
        public boolean fabrolia$hearsEverywhere() {
            return everywhere;
        }

        @Override
        public CompletableFuture<?> waitForPendingTasks(int chunkX, int chunkZ) {
            return done;
        }
    }
}

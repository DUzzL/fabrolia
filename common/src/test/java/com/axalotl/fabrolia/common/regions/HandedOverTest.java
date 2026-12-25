package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.*;

/** What an island left to Main comes before a command block of the next tick, and after one of the same tick. */
@Timeout(20)
class HandedOverTest {

    private final IslandRegistry.PIsland pearls = new IslandRegistry.PIsland(1L, 0L);
    private final IslandRegistry.PIsland commands = new IslandRegistry.PIsland(2L, 0L);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void theWorkOfTheLastTickPrecedesACommandBlock() {
        assertTrue(new HandedOver(5L, pearls).precedes(6L, commands));
        assertFalse(new HandedOver(6L, pearls).precedes(6L, commands), "the entities of a tick follow its command blocks");
        assertTrue(new HandedOver(6L, commands).precedes(6L, commands), "a command block minecart follows a pearl");
        assertFalse(new HandedOver(7L, pearls).precedes(6L, commands), "an island can be ahead");
        assertTrue(new HandedOver(5L, null).precedes(6L, null));
        assertFalse(new HandedOver(6L, null).precedes(6L, null));
        assertFalse(HandedOver.here().fromIsland(), "Main runs no island tick");
    }

    /** Vanilla ends the Overworld's tick before the Nether's begins. */
    @Test
    @SuppressWarnings("unchecked")
    void theSameTickOfAnEarlierLevelPrecedesACommandBlock() throws Exception {
        var overworld = (ServerLevel) TestUnsafe.unsafe().allocateInstance(ServerLevel.class);
        var nether = (ServerLevel) TestUnsafe.unsafe().allocateInstance(ServerLevel.class);
        var field = CommandLevelOrder.class.getDeclaredField("ORDER");
        field.setAccessible(true);
        var order = (java.util.Map<ServerLevel, Integer>) field.get(null);
        order.put(overworld, 0);
        order.put(nether, 1);
        try {
            pearls.level = overworld;
            commands.level = nether;
            assertTrue(new HandedOver(6L, pearls).precedes(6L, commands));
            assertFalse(new HandedOver(7L, pearls).precedes(6L, commands), "an island can be ahead");
            assertFalse(new HandedOver(6L, commands).precedes(6L, pearls), "the Nether's tick follows the Overworld's");
            assertTrue(new HandedOver(5L, commands).precedes(6L, pearls));
        } finally {
            order.remove(overworld);
            order.remove(nether);
        }
    }

    @Test
    void aCommandBlockTakesOnlyTheEarlierWorkFromTheLane() throws Exception {
        RegionWorkerPool pool = new RegionWorkerPool(1);
        TestUnsafe.setBooleanUnchecked(RegionWorkerPool.class, pool, "running", true);
        TestUnsafe.setBooleanUnchecked(RegionWorkerPool.class, pool, "accepting", true);
        List<String> ran = new ArrayList<>();
        assertTrue(pool.enqueueGlobalMainOnly(() -> ran.add("main")));
        inTick(pearls, 6L, () -> assertTrue(pool.enqueueGlobalMainOnly(() -> ran.add("pearl of tick 6"))));
        inTick(pearls, 5L, () -> assertTrue(pool.enqueueGlobalMainOnly(() -> {
            ran.add("pearl of tick 5");
            pool.drainMainOnlyBefore(6L, commands);
        })));
        inTick(commands, 5L, () -> assertTrue(pool.enqueueGlobalMainOnly(() -> ran.add("ticket of tick 5"))));

        pool.drainMainOnlyBefore(6L, commands);
        assertEquals(List.of("pearl of tick 5", "ticket of tick 5"), ran);

        pool.drainMainSafeAll(true);
        assertEquals(List.of("pearl of tick 5", "ticket of tick 5", "main", "pearl of tick 6"), ran);
        pool.stop();
    }

    /** Main has taken a pearl's landing from the lane and waits for its fence. There it runs command blocks. */
    @Test
    void aChangeThatWaitsForItsFenceIsMadeOnceAndBeforeALaterCommandBlock() {
        List<String> ran = new ArrayList<>();
        assertNull(HandedOver.beforeFence(() -> ran.add("no island left it")));
        new HandedOver(5L, pearls).run(() -> {
            HandedOver.Waiting landing = HandedOver.beforeFence(() -> ran.add("landing"));
            HandedOver.runWaitingBefore(5L, commands);
            assertEquals(List.of(), ran, "a command block of the same tick comes first");
            HandedOver.runWaitingBefore(6L, commands);
            ran.add("tp");
            HandedOver.runWaitingBefore(6L, commands);
            landing.ends();
            landing.runOnce();
        });
        assertEquals(List.of("landing", "tp"), ran);
        new HandedOver(5L, pearls).run(() -> {
            HandedOver.Waiting landing = HandedOver.beforeFence(() -> ran.add("second landing"));
            landing.ends();
            HandedOver.runWaitingBefore(6L, commands);
            landing.runOnce();
        });
        assertEquals(List.of("landing", "tp", "second landing"), ran);
        assertNull(HandedOver.beforeFence(() -> {}));
    }

    @Test
    void aRoutedCommandBlockSettlesBeforeItsBody() throws Exception {
        String source = TestSources.fabroliaSourceOrThrow("common/regions/IslandCommands.java");
        String execute = section(source, "private static void execute(RoutedCmd rc)", "private static void settleBefore(");
        int settled = execute.indexOf("settleBefore(rc);");
        assertTrue(settled > 0 && settled < execute.indexOf("rc.inv.enter()"));
        String settle = section(source, "private static void settleBefore(", "\n    }\n");
        int waiting = settle.indexOf("HandedOver.runWaitingBefore(");
        int lane = settle.indexOf("RegionScheduler.drainMainOnlyBefore(");
        int rewards = settle.indexOf("AdvancementBuffer.applyPreceding(");
        assertTrue(settle.contains("!fenceWindowHeld()") && waiting > 0 && lane > waiting && rewards > lane, settle);
        String inline = section(TestSources.fabroliaSourceOrThrow("common/regions/CommandState.java"),
                "static Boolean tryIslandInline(", "private static void endRunHold(");
        assertTrue(inline.indexOf("AdvancementBuffer.hasPreceding(") > 0
                && inline.indexOf("AdvancementBuffer.hasPreceding(") < inline.indexOf("lockWrite("));
    }

    private static void inTick(IslandRegistry.PIsland island, long tick, Runnable body) throws Exception {
        Throwable[] failure = new Throwable[1];
        RegionWorkerThread worker = new RegionWorkerThread(() -> {
            try {
                body.run();
            } catch (Throwable thrown) {
                failure[0] = thrown;
            }
        }, "handed-over-test");
        island.domain.unitGameTime = tick;
        worker.currentDomain = island.domain;
        worker.start();
        worker.join();
        assertNull(failure[0]);
    }
}

package com.axalotl.fabrolia.common.regions;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerPlayer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;

/** FIX11: storage bound, level order and the shape of the Main command-state window. */
@Isolated
class CommandStateWindowTest {

    // ------------------------------------------------------------------ storage bound (step 8)

    @Test
    void weightCountsEveryTagAndArraysByThirtyTwo() {
        CompoundTag root = new CompoundTag();
        assertEquals(1, CommandState.weight(root, 100));
        root.putInt("a", 1);
        ListTag list = new ListTag();
        for (int i = 0; i < 10; i++) list.add(IntTag.valueOf(i));
        root.put("l", list);
        root.put("arr", new IntArrayTag(new int[64]));
        CompoundTag nested = new CompoundTag();
        nested.putString("s", "x");
        root.put("n", nested);
        // root 1 + a 1 + l 1 + 10 elements + arr 1 (+64/32) + n 1 + s 1
        assertEquals(1 + 1 + 1 + 10 + 1 + 2 + 1 + 1, CommandState.weight(root, 1_000));
    }

    @Test
    void weightStopsAtTheLimit() {
        CompoundTag root = new CompoundTag();
        for (int i = 0; i < 10_000; i++) root.putInt("k" + i, i);
        int w = CommandState.weight(root, 4096);
        assertEquals(4097, w, "the walk stops right after the limit");
        assertEquals(10_001, CommandState.weight(root, Integer.MAX_VALUE));
    }

    @Test
    void storageBoundDefaultsTo4096() {
        assertEquals(4096, CommandState.STORAGE_MAX_TAGS);
    }

    // ------------------------------------------------------------------ level order (step 7)

    @Test
    void anIslandWaitsForEarlierLevelsOfItsTickAndLaterLevelsOfThePreviousTick() {
        // overworld = 0, nether = 1, end = 2; the nether island at tick 100
        assertTrue(CommandLevelOrder.mustWait(1, 100, 0, 99), "the overworld has not completed 100");
        assertFalse(CommandLevelOrder.mustWait(1, 100, 0, 100), "the overworld completed 100");
        assertTrue(CommandLevelOrder.mustWait(1, 100, 2, 98), "the end has not completed 99");
        assertFalse(CommandLevelOrder.mustWait(1, 100, 2, 99), "the end completed 99");
        assertFalse(CommandLevelOrder.mustWait(0, 100, 1, 99), "the overworld never waits for the nether of 100");
    }

    @Test
    void theOrderHasNoCycle() {
        // Island a (order 0) at tick La, island b (order 1) at tick Lb, both in their units, so
        // each has completed one tick less. They never wait for each other at the same time.
        for (long la = 90; la <= 110; la++) {
            for (long lb = 90; lb <= 110; lb++) {
                boolean aWaits = CommandLevelOrder.mustWait(0, la, 1, lb - 1);
                boolean bWaits = CommandLevelOrder.mustWait(1, lb, 0, la - 1);
                assertFalse(aWaits && bWaits, "a at " + la + ", b at " + lb);
            }
        }
    }

    @Test
    void anIslandOnAnotherTimelineIsNotWaitedFor() {
        assertFalse(CommandLevelOrder.lagging(1, 100, 0, 99));
        assertFalse(CommandLevelOrder.lagging(1, 100, 0, 98));
        assertTrue(CommandLevelOrder.lagging(1, 100, 0, 97), "three ticks behind: another timeline");
        assertTrue(CommandLevelOrder.lagging(1, 100, 2, 96));
    }

    // ------------------------------------------------------------------ window shape (steps 3, 5)

    private static FunctionPlanFixture scoreboardTickTag() {
        return new FunctionPlanFixture()
                .function("t:first", "scoreboard players add #first o 1")
                .function("t:second", "scoreboard players add #second o 1")
                .tag("minecraft:tick", "t:first", "t:second");
    }

    @Test
    void aStaleTagProofDoesNotEnterTheBodyOrPoisonTheNextWindow() {
        var fixture = scoreboardTickTag();
        var proof = fixture.plan().commandStateTickTag(List.of(fixture.fn("t:first"), fixture.fn("t:second")));
        List<String> events = new ArrayList<>();
        assertFalse(CommandState.tryMainTickTag(proof, () -> {
            events.add("stale");
            return false;
        }, () -> events.add("stale body")));
        assertTrue(CommandState.tryMainTickTag(proof, () -> {
            events.add("fresh");
            return true;
        }, () -> events.add("fresh body")));
        assertEquals(List.of("stale", "fresh", "fresh body"), events);
    }

    @Test
    void foreignCallbackCannotEnterTheMainWriterEvenWhenTheServerHasStopped() throws Exception {
        var server = allocate(TestDedicatedServer.class);
        var previous = RegionScheduler.getServer();
        var fixture = scoreboardTickTag();
        var proof = fixture.plan().commandStateTickTag(List.of(fixture.fn("t:first"), fixture.fn("t:second")));
        var calls = new ArrayList<String>();
        TestUnsafe.set(net.minecraft.server.MinecraftServer.class, server, "serverThread", Thread.currentThread());
        try {
            TestUnsafe.set(RegionScheduler.class, null, "server", server);
            var attempt = new java.util.concurrent.FutureTask<>(() -> CommandState.tryMainTickTag(
                    proof, () -> true, () -> calls.add("foreign")));
            Thread.ofVirtual().start(attempt);
            assertFalse(attempt.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(CommandState.tryMainTickTag(proof, () -> true, () -> calls.add("main")));
            assertEquals(List.of("main"), calls);
        } finally {
            TestUnsafe.set(RegionScheduler.class, null, "server", previous);
        }
    }

    @Test
    void reentrantDispatchCannotBorrowTheTagsHolderOrStorageProof() throws InstantiationException {
        var fixture = scoreboardTickTag()
                .function("t:mod_callback", "scoreboard players add TagPeer o 1")
                .function("t:uuid", "scoreboard players add 00000000-0000-0000-0000-000000000001 o 1")
                .function("t:storage", "data get storage t:s payload");
        var plan = fixture.plan();
        var proof = plan.commandStateTickTag(List.of(fixture.fn("t:first"), fixture.fn("t:second")));
        var callback = plan.commandState(fixture.fn("t:mod_callback"));
        var uuid = plan.commandState(fixture.fn("t:uuid"));
        var storage = plan.commandState(fixture.fn("t:storage"));
        assertTrue(uuid.ok());
        assertTrue(storage.ok());
        ServerPlayer player = allocate(TagPeer.class);
        var previous = FunctionPlayerSnapshot.players();
        FunctionPlayerSnapshot.publish(List.of());
        try {
            assertTrue(CommandState.tryMainTickTag(proof, () -> true, () -> {
                assertTrue(CommandState.tickTagFunctionAllowed(callback));
                assertFalse(CommandState.tickTagFunctionAllowed(uuid));
                assertFalse(CommandState.tickTagFunctionAllowed(storage));
                assertFalse(CommandState.nestedAllowed("data get storage t:s payload"));
                FunctionPlayerSnapshot.publish(List.of(player));
                assertFalse(CommandState.tickTagFunctionAllowed(callback));
            }));
        } finally {
            FunctionPlayerSnapshot.publish(previous);
        }
    }

    private static final class TagPeer extends ServerPlayer {
        private TagPeer() { super(null, null, null, null); }
        @Override public String getScoreboardName() { return "TagPeer"; }
    }

    @Test
    void theWindowLandsClaimsLocksAndChecksStorageBeforeTheBody() throws Exception {
        String state = TestSources.commonSourceWithFallback("regions/CommandState.java");
        String window = section(state, "private static boolean runMainWindow(", "private static boolean claimWriters(");
        int holders = window.indexOf("holderOwnable(h)");
        int land = window.indexOf("LandingGate.commandStateLandingBegins()");
        int claims = window.indexOf("claimWriters(claimed, kind)");
        int lock = window.indexOf("lockWrite(MAIN_WAIT_NANOS)");
        int storage = window.indexOf("storagesWithinBound(RegionScheduler.getServer(), storages, storageLines)");
        int held = window.indexOf("LandingGate.commandStateLandingHeld()");
        int flag = window.indexOf("MAIN_WINDOW.set(window)");
        int body = window.indexOf("RegionScheduler.runSuccessBodyIfHealthy(body)");
        int unlock = window.indexOf("LOCK.writeLock().unlock()");
        int release = window.indexOf("IslandCommands.mainRelease(island)");
        int end = window.indexOf("if (entered && landed) LandingGate.commandStateLandingEnds()");
        assertTrue(holders > 0 && land > holders && claims > land && lock > claims && storage > lock
                        && held > storage && flag > held && body > flag && unlock > body && release > unlock
                        && end > release,
                "holders, landing, claims, write side, storage bound, body; release in reverse");
        String claim = section(state, "private static boolean claimOne(", "private static final ThreadLocal<MainWindow> MAIN_WINDOW");
        assertTrue(claim.contains("island.announceClaimInterest()") && claim.contains("island.withdrawClaimInterest()"));
        assertTrue(claim.contains("IslandCommands.drainMainChunkServices()"), "every Main claim spin pumps");
        assertTrue(claim.contains("island.hasRoutedWaiter()") && claim.contains("island.playerOrderPark() != null"),
                "an island that waits for Main (itself or through a container window) is not waited for");
        assertTrue(claim.contains("System.nanoTime() - deadline > 0"), "the claims are bounded");
    }

    @Test
    void theMainCommandPathIsAbsentAndFunctionsAreOn() throws Exception {
        String state = TestSources.commonSourceWithFallback("regions/CommandState.java");
        String mixin = TestSources.commonSourceWithFallback("mixin/commands/CommandsMixin.java");
        assertFalse(state.contains("tryMainInline"));
        assertFalse(mixin.contains("tryMainInline"));
        assertTrue(state.contains("System.getProperty(\"fabrolia.d12.functions\", \"true\")"));
        assertTrue(state.contains("System.getProperty(\"fabrolia.d12.levelOrder\", \"true\")")
                || TestSources.commonSourceWithFallback("regions/CommandLevelOrder.java").contains(
                        "System.getProperty(\"fabrolia.d12.levelOrder\", \"true\")"));
    }

    @Test
    void noFenceAndNoBlockingClaimInsideTheWindow() throws Exception {
        String commands = TestSources.commonSourceWithFallback("regions/IslandCommands.java");
        String quiesce = section(commands, "public static boolean quiesceAllExcept(IslandRegistry.PIsland except, long spinBudgetNanos)",
                "GlobalFenceFrame frame = null;");
        assertTrue(quiesce.contains("CommandState.forbidInMainWindow(\"all-island fence\")"));
        String claim = section(commands, "public static void mainClaim(IslandRegistry.PIsland owner)",
                "if (mainHolds(owner) || mainFenceOwns(owner))");
        assertTrue(claim.contains("CommandState.forbidInMainWindow(\"blocking mainClaim\")"));
        String mixin = TestSources.commonSourceWithFallback("mixin/commands/CommandsMixin.java");
        assertEquals(2, TestSources.occurrences(mixin, "CommandState.nestedAllowed(command)"),
                "both dispatch overloads check a command nested in the window");
    }

    @Test
    void functionsTakeTheWindowAfterTheNestedChecksAndBeforeTheFence() throws Exception {
        String mixin = TestSources.commonSourceWithFallback("mixin/commands/ServerFunctionManagerMixin.java");
        String fence = section(mixin, "fabrolia$fenceFunction(", "\n    }\n");
        int held = fence.indexOf("if (IslandCommands.fenceWindowHeld()) {");
        int nested = fence.indexOf("CommandState.mainWindowHeld()");
        int sticky = fence.indexOf("boolean sticky = ");
        int window = fence.indexOf("CommandState.tryMainFunction(");
        int quiesce = fence.indexOf("boolean took = cleanMainRoot");
        assertTrue(held > 0 && nested > held && sticky > nested && window > sticky && quiesce > window);
        assertTrue(fence.contains("if (!sticky && com.axalotl.fabrolia.common.regions.CommandState.tryMainFunction("),
                "an advancement reward batch keeps its sticky fence");
    }
}

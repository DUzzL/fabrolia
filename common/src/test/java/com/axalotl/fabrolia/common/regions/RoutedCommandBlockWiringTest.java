package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;

/**
 * Source pins for routed island command blocks (night campaign 2026-11-18).
 *
 * <p>R1: the routed batch has exactly one execution lane, under the all-island
 * fence. A selector-free {@code scoreboard} line once ran fenceless on Main
 * while island workers iterated the same objective lists.
 */
class RoutedCommandBlockWiringTest {

    @Test
    void routedBatchExecutesNoBodyBeforeTheAllIslandFence() throws Exception {
        String commands = TestSources.fabroliaSourceOrThrow("common/regions/IslandCommands.java");
        assertFalse(commands.contains("isGlobalNoFence"),
                "no routed command may be classified as fenceless");
        assertFalse(commands.contains("boolean fenceless") || commands.contains(".fenceless"),
                "the routed batch has no fenceless lane");
        // FIX11 item 4: ridden-tree bodies run before this batch, each under its own island's lent
        // claim (runLentRiddenBodies, pinned by RiddenTreeLendWiringTest); this pins the batch's own.
        String drain = section(commands, "private static void fabrolia$drainRoutedBatchEntered",
                "private static void execute");
        int fence = drain.indexOf("acquireRoutedFence(Long.MAX_VALUE)");
        int firstExecute = drain.indexOf("execute(");
        assertTrue(fence > 0, "the routed batch takes the all-island fence");
        assertTrue(firstExecute > fence,
                "every routed body executes after the all-island fence was taken");
        assertEquals(1, TestSources.occurrences(drain, "execute("),
                "the fenced loop is the only routed execution site");
    }

    @Test
    void routedDrainStaysAScheduledTickTaskSkippedOnceDone() throws Exception {
        // f068a2e: MinecraftServer.execute runs inline on a stopped server, which
        // drained on the routing region worker during shutdown.
        String commands = TestSources.fabroliaSourceOrThrow("common/regions/IslandCommands.java");
        String park = section(commands, "private static boolean routeAndPark",
                "private static boolean parkCommandWaiterForGlobalFence");
        // FIX11 Design 12 p3: the self-nudge is a plain Main boundary, so its batch may keep the
        // fence as the island's lease.
        assertTrue(park.contains("scheduleRoutedDrain(sv, fut, true)"),
                "routeAndPark must schedule the routed drain via scheduleRoutedDrain");
        assertFalse(park.contains("sv.execute("), "never execute the routed drain inline");

        String helper = section(commands, "private static void scheduleRoutedDrain(",
                "private static void runLentRiddenBodies(");
        assertTrue(helper.contains("server.schedule(new TickTask(server.getTickCount(), () -> {")
                        && helper.contains("if (!receipt.isDone()) drainRoutedBatch(mayLease);"),
                "the routed drain nudge is a tick task skipped once its receipt is done");
        assertFalse(helper.contains("server.execute("), "never execute the routed drain inline");
    }

    @Test
    void routedBodiesBindTheRoutingIslandClockOnMain() throws Exception {
        String commands = TestSources.fabroliaSourceOrThrow("common/regions/IslandCommands.java");
        String park = section(commands, "private static boolean routeAndPark",
                "private static boolean parkCommandWaiterForGlobalFence");
        int capture = park.indexOf("long ownerTime = IslandClock.contextTime();");
        int command = park.indexOf(
                "RoutedCmd command = new RoutedCmd(inv, body, fut, null, ownerTime, IslandClock.beforeTick() != 0L,");
        int publish = park.indexOf("ROUTED.add(command);");
        assertTrue(capture >= 0 && command > capture && publish > command,
                "the coordinator captures the clock its inline bodies read before publishing");
        String execute = section(commands, "private static void execute(RoutedCmd rc)",
                "private static Throwable failAcceptedRouted");
        assertTrue(execute.contains(
                        "rc.inv.result = IslandClock.callWithRoutedOwnerTime(rc.ownerTime, rc.beforeTick, rc.body) ? 1 : 0;"),
                "Main binds the routing island's clock around exactly the routed body");
        assertEquals(1, TestSources.occurrences(commands, "rc.body.getAsBoolean()") + TestSources.occurrences(commands, "rc.body)"),
                "the routed body has a single entry point");
    }

    @Test
    void commandBlockTickGuardAndGametimeQueryReadTheBoundIslandClock() throws Exception {
        String block = TestSources.fabroliaSourceOrThrow("common/mixin/commands/BaseCommandBlockMixin.java");
        String guard = section(block, "@WrapOperation(method = \"performCommand\"", "\n    }\n");
        assertTrue(guard.contains("target = \"Lnet/minecraft/server/level/ServerLevel;getGameTime()J\"")
                        && guard.contains("require = 2, allow = 2")
                        && guard.contains("long owner = IslandClock.routedOwnerTime();")
                        && guard.contains("return owner >= 0L ? owner : original.call(level);"),
                "both reads of vanilla's once-per-tick guard use the routed island clock");

        String time = TestSources.fabroliaSourceOrThrow("common/mixin/commands/TimeCommandMixin.java");
        String query = section(time, "@WrapOperation(method = \"queryGameTime\"", "\n    }\n");
        assertTrue(query.contains("target = \"Lnet/minecraft/server/level/ServerLevel;getGameTime()J\"")
                        && query.contains("require = 1, allow = 1")
                        && query.contains("private static long fabrolia$routedOwnerGameTime")
                        && query.contains("return owner >= 0L ? owner : original.call(level);"),
                "`time query gametime` reads the routed island clock");
        assertTrue(TestSources.resourceOrThrow("fabrolia.common.mixins.json").contains("\"commands.TimeCommandMixin\""),
                "the gametime query mixin is registered for both loaders");

        String schedule = TestSources.fabroliaSourceOrThrow("common/mixin/commands/ScheduleCommandMixin.java");
        assertTrue(schedule.contains("@ModifyExpressionValue(method = \"schedule\"")
                        && schedule.contains("target = \"Lnet/minecraft/server/level/ServerLevel;getGameTime()J\"")
                        && schedule.contains("require = 1, allow = 1")
                        && schedule.contains("return IslandClock.scheduleBase(wall, delay);"),
                "`schedule` counts from the routed island clock");
        assertTrue(TestSources.resourceOrThrow("fabrolia.common.mixins.json").contains("\"commands.ScheduleCommandMixin\""),
                "the schedule mixin is registered for both loaders");

        // W stays W: worldborder (global) is not wrapped.
        String clock = TestSources.fabroliaSourceOrThrow("common/regions/IslandClock.java");
        String contextTime = section(clock, "public static long contextTime()", "\n    }\n");
        assertFalse(contextTime.contains("routedOwnerTime") || contextTime.contains("ROUTED_OWNER_TIME"),
                "the routed binding never becomes Main's context clock");
    }

    @Test
    void vanillaReadsTheWrappedGameTimeExactlyWhereThePinsExpect() throws Exception {
        assertEquals(2, gameTimeReads("net/minecraft/world/level/BaseCommandBlock", "performCommand"));
        assertEquals(1, gameTimeReads("net/minecraft/server/commands/TimeCommand", "queryGameTime"));
        assertEquals(1, gameTimeReads("net/minecraft/server/commands/ScheduleCommand", "schedule"));
    }

    private static int gameTimeReads(String owner, String method) throws Exception {
        byte[] bytes;
        try (var in = RoutedCommandBlockWiringTest.class.getClassLoader()
                .getResourceAsStream(owner + ".class")) {
            assertNotNull(in, owner);
            bytes = in.readAllBytes();
        }
        org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(bytes).accept(node, 0);
        int reads = 0;
        boolean found = false;
        for (org.objectweb.asm.tree.MethodNode m : node.methods) {
            if (!m.name.equals(method)) continue;
            found = true;
            for (var insn : m.instructions) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && call.owner.equals("net/minecraft/server/level/ServerLevel")
                        && call.name.equals("getGameTime") && call.desc.equals("()J")) {
                    reads++;
                }
            }
        }
        assertTrue(found, () -> owner + "." + method + " not found");
        return reads;
    }
}

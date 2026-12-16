package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;

/**
 * Fence B1: a command block's plain {@code tellraw @a} runs on Main under its parked island's lent
 * claim (the ridden-tree lend) instead of the all-island fence. Pins the only place a body is marked
 * a lendable broadcast, the guard Main checks before it lends, and the keyed pass through both
 * {@code CommandsMixin} wrappers ahead of their fence.
 */
class BroadcastLendWiringTest {

    @Test
    void onlyRouteCommandBlockMarksAPlainBroadcastLendable() throws Exception {
        String commands = TestSources.commonRegionsSource("IslandCommands.java");
        assertEquals(1, TestSources.overlappingOccurrences(commands, "inv.broadcastLend = "));
        String route = section(commands, "public static boolean routeCommandBlock(",
                "static IslandRegistry.PIsland exclusiveCoordinatorIsland(");
        int gate = route.indexOf("if (RIDDEN_LEND && PlayerObservation.plainBroadcast(command)) {");
        int window = route.indexOf("if (holdsContainerWindow(rs, owner)) {", gate);
        int guard = route.indexOf("inv.lendGuard = () -> command.equals(block.getCommand());", window);
        int mark = route.indexOf("inv.broadcastLend = true;", guard);
        int park = route.indexOf("return routeAndPark(rs, owner, inv, original, \"routed command\");", mark);
        assertTrue(gate > 0 && window > gate && guard > window && mark > guard && park > mark,
                "a plain broadcast of a unit without a copper window is marked, with its guard, before it parks");
    }

    @Test
    void mainLendsABroadcastOnlyWhileItsBlockHoldsTheRoutedCommand() throws Exception {
        String commands = TestSources.commonRegionsSource("IslandCommands.java");
        String runner = section(commands, "private static void runLentRiddenBodies(", "private static boolean lendable(");
        int lendable = runner.indexOf("if (!lendable(next.inv) || next.owner() == null || next.waiter() == null) continue;");
        int guard = runner.indexOf("if (guard != null && !guard.getAsBoolean()) {", lendable);
        int open = runner.indexOf("if (!tryOpenLend(next.inv.lend)) continue;", guard);
        assertTrue(lendable > 0 && guard > lendable && open > guard, "the guard is read before the receipt is taken");
        String lend = section(commands, "private static void lendAndExecute(", "private static String lentDispatch;");
        int key = lend.indexOf("lentDispatch = rc.inv.broadcastLend ? Commands.trimOptionalPrefix(rc.inv.command) : null;");
        int run = lend.indexOf("runUnderLentClaim(rc.owner(), rc.waiter(), rc.inv.lend,", key);
        int clear = lend.indexOf("lentDispatch = null;", run);
        assertTrue(key > 0 && run > key && clear > run, "the dispatch key lives exactly as long as the lend");
    }

    @Test
    void bothCommandsMixinWrappersPassTheLentBroadcastBeforeTheirFence() throws Exception {
        String mixin = TestSources.commonSource("mixin/commands/CommandsMixin.java");
        String prefixed = section(mixin, "private void fabrolia$fenceMainCommands(",
                "private static void fabrolia$fenceParsedMainCommands(");
        String parsed = section(mixin, "private static void fabrolia$fenceParsedMainCommands(",
                "IslandCommands.releaseAllExceptAndPropagate(failure);");
        for (String wrapper : new String[]{prefixed, parsed}) {
            int worker = wrapper.indexOf("|| IslandCommands.inRoutedBatch()");
            int lent = wrapper.indexOf("if (IslandCommands.lentBroadcastDispatch(command)) {", worker);
            int fence = wrapper.indexOf("IslandCommands.quiesceAllExcept(null", lent);
            assertTrue(worker > 0 && lent > worker && fence > lent,
                    "the keyed pass comes after the worker/batch pass and before the fence");
        }
    }
}

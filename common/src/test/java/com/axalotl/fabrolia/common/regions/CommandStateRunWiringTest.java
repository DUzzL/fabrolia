package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 c2 (review B1): the run scopes are wired where vanilla's atomic units run. A command-block
 * tick is one island run, a function head pass holds the read side whole, and the routed park ends
 * a run's write hold first.
 */
class CommandStateRunWiringTest {
    private static String source(String path) throws Exception {
        return Files.readString(Path.of("src/main/" + path));
    }

    @Test
    void aCommandBlockTickIsOneRun() throws Exception {
        String mixin = source("java/com/axalotl/fabrolia/common/mixin/orderid/CommandBlockRunMixin.java");
        assertTrue(mixin.contains("@Mixin(CommandBlock.class)"));
        assertTrue(mixin.contains("@WrapMethod(method = \"tick\")"));
        assertTrue(mixin.contains("CommandState.islandRun(() -> {\n            original.call(state, level, pos, random);"));
        assertTrue(source("resources/fabrolia.common.mixins.json").contains("\"orderid.CommandBlockRunMixin\""));
    }

    @Test
    void aFunctionHeadPassHoldsTheReadSideWhole() throws Exception {
        String head = source("java/com/axalotl/fabrolia/common/regions/IslandFunctionHead.java");
        int hold = head.indexOf("CommandState.readValue(() -> runPassLines(armed.plan(), steps, source, pass, server))");
        int park = head.indexOf("IslandCommands.routeFencedIslandBody(rs, island, \"function head from \"");
        assertTrue(hold > 0 && park > hold, "the escalation parks after the pass's hold ended");
    }

    @Test
    void theRoutedParkEndsARunsWriteHoldFirst() throws Exception {
        String commands = source("java/com/axalotl/fabrolia/common/regions/IslandCommands.java");
        int route = commands.indexOf("private static boolean routeAndPark(");
        int release = commands.indexOf("CommandState.beforeIslandPark();", route);
        int lease = commands.indexOf("Lease lease = LEASE;", route);
        assertTrue(route > 0 && release > route && release < lease, "released before the lease or queue park");
    }
}

package com.axalotl.fabrolia.common.regions;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;

import java.util.Map;

/** Reward functions that the active plan proves owner-local, for the tests of other packages. */
public final class OwnerLocalFunctions {

    private OwnerLocalFunctions() {}

    /** A datapack with nothing but this reward function; {@link #clear} takes it away again. */
    public static CommandFunction<CommandSourceStack> reward(MinecraftServer server, String id, String... lines)
            throws Exception {
        FunctionPlanFixture pack = new FunctionPlanFixture().function(id, lines).reward(id);
        FunctionAnalyzer.activateInitial(FunctionAnalyzer.emptyPrepared(), pack.plan());
        CommandFunction<CommandSourceStack> function = pack.fn(id);
        FunctionPartitionedExecutionTest.installFunctions(server, Map.of(Identifier.parse(id), function));
        return function;
    }

    public static void clear() {
        FunctionAnalyzer.clear();
    }
}

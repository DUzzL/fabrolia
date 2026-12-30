package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseBox;
import net.minecraft.world.entity.Entity;

import java.util.List;
import java.util.Set;

/**
 * Commands that the code of another mod runs inside an island's tick. A command can reach every block
 * and entity of the server, so Main runs it ({@link IslandMainCall}). The island runs the ones itself
 * that cannot: a command block's own command, which {@link IslandCommands#routeCommandBlock} proved for
 * the island, one that only sends packets, and one that changes only the entity that runs it.
 */
public final class IslandModCommands {

    /** Commands that only send packets, whomever they select. */
    private static final Set<String> MESSAGES = Set.of("particle", "playsound", "stopsound", "title", "tellraw",
            "msg", "tell", "w", "say", "me", "tm", "teammsg");
    private static final List<String> EXECUTE_WRITES = List.of("store", "summon", "function");
    /** Commands that change nothing but the entities they select. */
    private static final Set<String> SELECTED = Set.of("give", "clear", "effect", "xp", "experience", "attribute",
            "enchant", "tag");

    private IslandModCommands() {}

    public enum Route { INLINE, IMMEDIATE_MAIN, MAIN }

    public static Route route(CommandSourceStack source, ParseBox.Result parsed, String command) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return Route.INLINE;
        if (command.equals(worker.provenCommand)) {
            worker.provenCommand = null;
            return Route.INLINE;
        }
        if (!IslandMainCall.onIslandThread()) return Route.INLINE;
        List<FunctionIR.Stage> stages;
        try {
            stages = FunctionIR.stagesOf(parsed.unpack());
        } catch (CommandSyntaxException syntax) {
            return Route.INLINE; // Vanilla only tells the source about it.
        }
        Entity self = source.getEntity();
        return route(stages, self != null && !ForeignEntityEffects.isForeign(self));
    }

    static Route route(List<FunctionIR.Stage> stages, boolean ownsSource) {
        int run = 0;
        boolean checksSlots = false;
        boolean executes = isLiteral(stages.getFirst().nodes(), "execute");
        if (executes) {
            while (!stages.get(run).hasLiteral("run")) {
                var stage = stages.get(run);
                if (EXECUTE_WRITES.stream().anyMatch(stage::hasLiteral)) return Route.MAIN;
                checksSlots |= stage.hasLiteral("items") || stage.hasLiteral("slots");
                if (++run == stages.size()) return Route.MAIN;
            }
            run++;
        }
        // An alias such as xp is a stage of its own in front of the command that it redirects to.
        List<FunctionIR.Node> nodes = stages.subList(run, stages.size()).stream()
                .flatMap(stage -> stage.nodes().stream()).toList();
        if (nodes.isEmpty() || !nodes.getFirst().literal()) return Route.MAIN;
        String root = nodes.getFirst().name();
        // Checking slots can unpack loot, but a formerly inline message must not run later.
        if (MESSAGES.contains(root)) return checksSlots ? Route.IMMEDIATE_MAIN : Route.INLINE;
        return ownsSource && !executes && SELECTED.contains(root) && selectsSourceOnly(root, nodes)
                ? Route.INLINE : Route.MAIN;
    }

    private static boolean isLiteral(List<FunctionIR.Node> nodes, String name) {
        return !nodes.isEmpty() && nodes.getFirst().literal() && nodes.getFirst().name().equals(name);
    }

    private static boolean selectsSourceOnly(String root, List<FunctionIR.Node> nodes) {
        boolean self = root.equals("clear") && nodes.size() == 1
                || root.equals("effect") && nodes.size() == 2 && nodes.getLast().name().equals("clear");
        for (FunctionIR.Node node : nodes) {
            if (node.literal() || node.text().indexOf('@') < 0) continue;
            if (!node.text().equals("@s")) return false;
            self = true;
        }
        return self;
    }
}

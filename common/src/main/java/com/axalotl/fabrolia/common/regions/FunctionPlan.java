package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.context.ContextChain;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.execution.UnboundEntryAction;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Immutable execution plan of one activated function generation. Per-tick roots
 * ({@code #minecraft:tick} and unconditional 1t self-rearming loops) split into {@code PARTITION}
 * (owner-local fan-out), {@code ESCALATE} (fan-out match runs on fenced Main for this partition's
 * entities), {@code REARM} (1t self-schedule on Main), or {@code GLOBAL} (whole root stays on
 * fenced Main; also used when cross-island ordering with other functions matters).
 */
public final class FunctionPlan {

    public enum LineKind { PARTITION, ESCALATE, REARM, GLOBAL }

    public enum Role { TICK, LOOP }

    public record LinePlan(int index, int sourceLine, String text, LineKind kind, String reason,
                           int fanOutStage, EntitySelector fanOut, long requiredTag,
                           List<FunctionEffects.FakeScore> fakeReads, boolean playerSnapshot,
                           List<String> acceptedReads,
                           ContextChain<CommandSourceStack> chain,
                           UnboundEntryAction<CommandSourceStack> entry) {}

    public record RootPlan(Identifier id, CommandFunction<CommandSourceStack> function, Role role,
                           boolean partitioned, String blocking, List<LinePlan> lines) {}

    static final FunctionPlan EMPTY = new FunctionPlan(List.of(), Map.of(),
            Collections.newSetFromMap(new IdentityHashMap<>()), Set.of(), List.of());

    /** Every {@code #minecraft:tick} root in tag order. */
    public final List<RootPlan> tickRoots;
    public final Map<Identifier, RootPlan> loops;
    private final Set<CommandFunction<?>> ownerLocalFunctions;
    private final Set<Identifier> ownerLocalIds;
    public final List<String> notes;

    private final Map<CommandFunction<?>, CommandStateFunctions.Verdict> commandStateFunctions;
    private final Map<Identifier, CommandStateFunctions.Verdict> commandStateIds;
    private final Map<String, Set<Identifier>> timerLoops;
    private final boolean partitionedTick;
    public final boolean partitionedLoops;

    FunctionPlan(List<RootPlan> tickRoots, Map<Identifier, RootPlan> loops,
                 Set<CommandFunction<?>> ownerLocalFunctions, Set<Identifier> ownerLocalIds,
                 List<String> notes) {
        this(tickRoots, loops, ownerLocalFunctions, ownerLocalIds, notes, new IdentityHashMap<>(), Map.of(), Map.of());
    }

    FunctionPlan(List<RootPlan> tickRoots, Map<Identifier, RootPlan> loops,
                 Set<CommandFunction<?>> ownerLocalFunctions, Set<Identifier> ownerLocalIds,
                 List<String> notes,
                 Map<CommandFunction<?>, CommandStateFunctions.Verdict> commandStateFunctions,
                 Map<Identifier, CommandStateFunctions.Verdict> commandStateIds, Map<String, Set<Identifier>> timerLoops) {
        this.tickRoots = tickRoots;
        this.loops = loops;
        this.ownerLocalFunctions = ownerLocalFunctions;
        this.ownerLocalIds = ownerLocalIds;
        this.notes = notes;
        this.commandStateFunctions = commandStateFunctions;
        this.commandStateIds = commandStateIds;
        this.timerLoops = timerLoops;
        partitionedTick = tickRoots.stream().anyMatch(RootPlan::partitioned);
        partitionedLoops = loops.values().stream().anyMatch(RootPlan::partitioned);
    }

    public CommandStateFunctions.Verdict commandState(CommandFunction<?> function) {
        return commandStateFunctions.get(function);
    }

    public boolean commandStateOk(CommandFunction<?> function) {
        CommandStateFunctions.Verdict v = commandStateFunctions.get(function);
        return v != null && v.ok();
    }

    public boolean ownerLocal(CommandFunction<?> function) {
        return ownerLocalFunctions.contains(function);
    }

    public boolean ownerLocal(Identifier id) {
        return ownerLocalIds.contains(id);
    }

    public RootPlan partitionedTickRoot(CommandFunction<?> function) {
        for (RootPlan r : tickRoots) {
            if (r.function() == function) return r.partitioned() ? r : null;
        }
        return null;
    }

    public boolean anyPartitionedTickRoot() {
        return partitionedTick;
    }

    /** True if a scheduled function/tag may run before islands' tick functions of the same tick. */
    public boolean looseTimer(Identifier id, boolean tag) {
        if (!tag && partitionedLoop(id) != null) return true;
        Set<Identifier> needed = timerLoops.get(tag ? "#" + id : id.toString());
        return needed != null && needed.isEmpty();
    }

    /** Unknown callbacks, like tick-tag conflicts, need ordering against any active island work. */
    public boolean orderedWith(Identifier id, boolean tag, Set<Identifier> dueLoops) {
        Set<Identifier> needed = timerLoops.get(tag ? "#" + id : id.toString());
        return needed == null ? partitionedTick || !dueLoops.isEmpty() : !Collections.disjoint(needed, dueLoops);
    }

    public RootPlan partitionedLoop(Identifier id) {
        RootPlan r = loops.get(id);
        return r != null && r.partitioned() ? r : null;
    }

    public List<String> describe() {
        ArrayList<String> out = new ArrayList<>();
        for (RootPlan r : tickRoots) describeRoot(out, "#minecraft:tick", r);
        for (RootPlan r : loops.values()) describeRoot(out, "1t loop", r);
        if (tickRoots.isEmpty() && loops.isEmpty()) out.add("no per-tick roots");
        int state = 0;
        for (CommandStateFunctions.Verdict v : commandStateIds.values()) if (v.ok()) state++;
        if (!commandStateIds.isEmpty()) {
            out.add("command-state functions (command-state window instead of the fence): " + state
                    + " of " + commandStateIds.size());
        }
        out.addAll(notes);
        return out;
    }

    private static void describeRoot(List<String> out, String role, RootPlan r) {
        out.add(role + " " + r.id() + ": "
                + (r.partitioned() ? "PARTITIONED (island heads + Main remainder, no fence)"
                : "MAIN-RESIDENT (fenced): " + r.blocking()));
        for (LinePlan l : r.lines()) {
            StringBuilder sb = new StringBuilder("  L").append(l.sourceLine()).append(' ')
                    .append(l.kind().name().toLowerCase(Locale.ROOT));
            if (l.reason() != null) sb.append(" [").append(l.reason()).append(']');
            if (!l.acceptedReads().isEmpty()) {
                sb.append(" {≤1-tick reads of Main-written ").append(String.join(", ", l.acceptedReads())).append('}');
            }
            sb.append(": ").append(l.text());
            out.add(sb.toString());
        }
    }
}

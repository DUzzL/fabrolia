package com.axalotl.fabrolia.mobprocessor;

import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ClassProcessorIds;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.tree.ClassNode;

import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** The loader layer has ASM but cannot link against game classes. Publish the callbacks at mixin selection. */
public final class MobClassProcessor implements ClassProcessor {
    private static final ProcessorName NAME = new ProcessorName("fabrolia", "mob_state");
    private static volatile Map<String, Predicate<ClassNode>> plans = Map.of();

    public static void install(Map<String, Predicate<ClassNode>> selected) { plans = Map.copyOf(selected); }

    @Override public ProcessorName name() { return NAME; }
    @Override public Set<ProcessorName> runsAfter() { return Set.of(ClassProcessorIds.MIXIN); }

    @Override public boolean handlesClass(SelectionContext context) {
        return !plans.isEmpty() && plans.containsKey(context.type().getClassName());
    }

    @Override public ComputeFlags processClass(TransformationContext context) {
        var plan = plans.get(context.type().getClassName());
        return plan != null && plan.test(context.node()) ? ComputeFlags.COMPUTE_MAXS : ComputeFlags.NO_REWRITE;
    }
}

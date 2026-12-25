package com.axalotl.fabrolia.common.regions;

import net.minecraft.resources.Identifier;

/**
 * Lock-free query of the active {@link FunctionPlan} generation: {@link #ownerLocal} returns whether
 * a function's call-graph closure (with {@code @s} bound to a player at {@code @s}) touches only
 * state owned by the executing entity's island and reads no fake-player score, so it may run
 * synchronously on the owner thread instead of taking the fenced Main path.
 */
public final class FunctionPlans {
    private FunctionPlans() {}

    public static boolean ownerLocal(Identifier functionId) {
        return FunctionAnalyzer.plan().ownerLocal(functionId);
    }
}

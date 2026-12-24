package com.axalotl.fabrolia.common.utils;

import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;

/**
 * The target conditions of all sensors, once for each thread.
 *
 * <p>Vanilla has one set in static fields. Each sensor gives them the range of its own mob right before it looks
 * around. With mobs on several threads a warden would see only as far as a villager that looks around elsewhere in
 * that moment. As in vanilla, whoever asks between two looks finds the range of the last one, here of this thread.
 */
public final class SensorConditions {

    private static final ThreadLocal<Reference2ObjectArrayMap<TargetingConditions, TargetingConditions>> OWN =
            ThreadLocal.withInitial(() -> new Reference2ObjectArrayMap<>(6));

    private SensorConditions() {
    }

    public static TargetingConditions ofThisThread(TargetingConditions shared) {
        Reference2ObjectArrayMap<TargetingConditions, TargetingConditions> own = OWN.get();
        TargetingConditions conditions = own.get(shared);
        if (conditions == null) own.put(shared, conditions = shared.copy());
        return conditions;
    }
}

package com.axalotl.fabrolia.common.mixin.entity.behavior;

import com.axalotl.fabrolia.common.utils.RunningMarks;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Reports a behavior's start to its brain's {@link RunningMarks}. The three {@code tryStart}
 * methods are final and hold the only writes of RUNNING. A start must not go unreported, so the
 * injection is required. The priority lets it apply over another mod's replacement of one of them.
 */
@Mixin(value = {Behavior.class, OneShot.class, GateBehavior.class}, priority = 1500)
public class BehaviorRunningMarkMixin implements RunningMarks.Source {

    @Unique
    private RunningMarks fabrolia$marks;

    @Unique
    private int fabrolia$slot;

    @Override
    public boolean fabrolia$reportTo(RunningMarks marks, int slot) {
        if (!marks.takesOver(fabrolia$marks)) return false;
        fabrolia$marks = marks;
        fabrolia$slot = slot;
        return true;
    }

    @ModifyExpressionValue(
            method = "tryStart(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;J)Z",
            at = @At(value = "FIELD", opcode = Opcodes.GETSTATIC,
                    target = "Lnet/minecraft/world/entity/ai/behavior/Behavior$Status;RUNNING:Lnet/minecraft/world/entity/ai/behavior/Behavior$Status;"),
            require = 1)
    private Behavior.Status fabrolia$markRunning(Behavior.Status running) {
        if (fabrolia$marks != null) fabrolia$marks.started(fabrolia$slot);
        return running;
    }
}

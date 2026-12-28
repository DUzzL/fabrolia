package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.utils.RunningBehaviorMarks;
import com.axalotl.fabrolia.common.utils.RunningBehaviorMarks.Slot;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

@Mixin(value = {Behavior.class, OneShot.class, GateBehavior.class}, priority = 1500)
public abstract class BehaviorRunningMarkMixin implements RunningBehaviorMarks.Source {
    @Unique
    private static final AtomicReferenceFieldUpdater<BehaviorRunningMarkMixin, Slot> BINDING =
            AtomicReferenceFieldUpdater.newUpdater(BehaviorRunningMarkMixin.class, Slot.class, "fabrolia$binding");
    @Unique
    private volatile Slot fabrolia$binding;

    @Override
    public void fabrolia$bindRunningMark(Slot slot) {
        for (;;) {
            Slot previous = fabrolia$binding;
            if (previous == null) {
                if (BINDING.compareAndSet(this, null, slot)) return;
            } else {
                slot.alwaysAsk();
                if (previous == RunningBehaviorMarks.SHARED) return;
                previous.alwaysAsk();
                if (BINDING.compareAndSet(this, previous, RunningBehaviorMarks.SHARED)) return;
            }
        }
    }

    @Override
    public void fabrolia$unbindRunningMark(int[] marks) {
        Slot slot = fabrolia$binding;
        if (slot != null && slot.marks() == marks) BINDING.compareAndSet(this, slot, null);
    }

    // Behavior.start and GateBehavior's child starts can reenter a brain before tryStart returns.
    @Inject(method = "tryStart", at = {
            @At(value = "FIELD", opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER,
                    target = "Lnet/minecraft/world/entity/ai/behavior/Behavior;status:Lnet/minecraft/world/entity/ai/behavior/Behavior$Status;"),
            @At(value = "FIELD", opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER,
                    target = "Lnet/minecraft/world/entity/ai/behavior/OneShot;status:Lnet/minecraft/world/entity/ai/behavior/Behavior$Status;"),
            @At(value = "FIELD", opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER,
                    target = "Lnet/minecraft/world/entity/ai/behavior/GateBehavior;status:Lnet/minecraft/world/entity/ai/behavior/Behavior$Status;")
    }, require = 1, allow = 1)
    private void fabrolia$markStart(CallbackInfoReturnable<Boolean> cir) {
        Slot slot = fabrolia$binding;
        if (slot != null && slot != RunningBehaviorMarks.SHARED) slot.started();
    }
}

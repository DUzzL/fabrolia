package com.axalotl.fabrolia.common.mixin.entity.behavior;

import com.axalotl.fabrolia.common.parallelised.utils.PathSearchCompatibility;
import com.axalotl.fabrolia.common.utils.FlatBehaviors;
import com.axalotl.fabrolia.common.utils.MemoryGate;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.ShufflingList;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Vanilla's gate loops without the stream pipelines. Every running gate of every brain mob builds
 * two or three of them per tick, and nearly all of the gate's own time went into that machinery.
 *
 * <p>A behavior's callback can change the status of its siblings, so each status is read right
 * before that behavior is called, as the lazy stream filter does, and {@code tickOrStop} looks
 * for a running behavior only after all of them have ticked.
 *
 * <p>When Lithium is installed, its gate optimizations keep control instead.
 */
@Mixin(value = GateBehavior.class, priority = 900)
public class GateBehaviorMixin<E extends LivingEntity> {

    @Shadow
    @Final
    private Set<MemoryModuleType<?>> exitErasedMemories;

    @Shadow
    @Final
    private ShufflingList<BehaviorControl<? super E>> behaviors;

    @Shadow
    private Behavior.Status status;

    @Shadow
    @Final
    private Map<MemoryModuleType<?>, MemoryStatus> entryCondition;

    @Unique
    private MemoryGate fabrolia$entryGate;

    @WrapMethod(method = "hasRequiredMemories")
    private boolean fabrolia$checkFlat(LivingEntity body, Operation<Boolean> original) {
        if (PathSearchCompatibility.nativeGates()) {
            MemoryGate gate = fabrolia$entryGate;
            if (gate == null) fabrolia$entryGate = gate = MemoryGate.of(this.entryCondition);
            if (gate != MemoryGate.UNCACHEABLE) return gate.holds(body.getBrain());
        }
        return original.call(body);
    }

    @WrapMethod(method = "tickOrStop")
    void fabrolia$tickGate(ServerLevel level, E body, long timestamp, Operation<Void> original) {
        if (!PathSearchCompatibility.nativeGates()) {
            original.call(level, body, timestamp);
            return;
        }
        List<ShufflingList.WeightedEntry<BehaviorControl<? super E>>> entries = fabrolia$gateEntries();
        for (ShufflingList.WeightedEntry<BehaviorControl<? super E>> entry : entries) {
            BehaviorControl<? super E> behavior = entry.getData();
            if (FlatBehaviors.status(behavior) == Behavior.Status.RUNNING) {
                behavior.tickOrStop(level, body, timestamp);
            }
        }
        // Not foldable into the loop above: a later behavior can stop or start an earlier one.
        for (ShufflingList.WeightedEntry<BehaviorControl<? super E>> entry : entries) {
            if (FlatBehaviors.status(entry.getData()) == Behavior.Status.RUNNING) return;
        }
        fabrolia$stopChildren(level, body, timestamp);
    }

    @WrapMethod(method = "doStop")
    void fabrolia$stopGate(ServerLevel level, E body, long timestamp, Operation<Void> original) {
        if (PathSearchCompatibility.nativeGates()) fabrolia$stopChildren(level, body, timestamp);
        else original.call(level, body, timestamp);
    }

    @Unique
    private void fabrolia$stopChildren(ServerLevel level, E body, long timestamp) {
        this.status = Behavior.Status.STOPPED;
        for (ShufflingList.WeightedEntry<BehaviorControl<? super E>> entry : fabrolia$gateEntries()) {
            BehaviorControl<? super E> behavior = entry.getData();
            if (FlatBehaviors.status(behavior) == Behavior.Status.RUNNING) {
                behavior.doStop(level, body, timestamp);
            }
        }
        Brain<?> brain = body.getBrain();
        for (MemoryModuleType<?> memory : this.exitErasedMemories) {
            brain.eraseMemory(memory);
        }
    }

    /** Both vanilla policies; {@code behaviorStream} is lazy, so leaving it unused has no effect. */
    @WrapOperation(method = "tryStart", require = 0, allow = 1,
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/behavior/GateBehavior$RunningPolicy;apply(Ljava/util/stream/Stream;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;J)V"))
    private void fabrolia$startWithoutStream(GateBehavior.RunningPolicy policy,
            Stream<BehaviorControl<? super E>> behaviorStream, ServerLevel level, E body, long timestamp,
            Operation<Void> original) {
        boolean runOne = policy == GateBehavior.RunningPolicy.RUN_ONE;
        if (!PathSearchCompatibility.nativeGates() || (!runOne && policy != GateBehavior.RunningPolicy.TRY_ALL)) {
            original.call(policy, behaviorStream, level, body, timestamp);
            return;
        }
        for (ShufflingList.WeightedEntry<BehaviorControl<? super E>> entry : fabrolia$gateEntries()) {
            BehaviorControl<? super E> behavior = entry.getData();
            if (FlatBehaviors.status(behavior) == Behavior.Status.STOPPED
                    && FlatBehaviors.tryStart(behavior, level, body, timestamp) && runOne) {
                return;
            }
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private List<ShufflingList.WeightedEntry<BehaviorControl<? super E>>> fabrolia$gateEntries() {
        return ((ShufflingListEntriesAccessor<BehaviorControl<? super E>>) this.behaviors).fabrolia$entries();
    }
}

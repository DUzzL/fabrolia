package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.api.utils.AtomicMemoryStorage;
import com.axalotl.fabrolia.common.regions.CopperContainerFootprint;
import com.axalotl.fabrolia.common.utils.JobSiteNeighbors;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.schedule.Activity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Mixin(value = Brain.class, priority = 1500)
public class BrainMixin<E extends LivingEntity> implements CopperContainerFootprint.RetainedTarget {

    // Flattened (activity, behaviors[], mayRun[]) snapshot in vanilla iteration order (priority, activity, insertion).
    // Rebuilt lazily after addActivity/removeAllBehaviors; activeActivities and STOPPED status stay live.
    // A behavior only begins to run in tryStart, so one without mayRun is not asked: most belong to idle activities.
    @Unique
    private volatile Object[] fabrolia$flatBehaviors;

    // Whether the starts since the last look at the running behaviors went through fabrolia$startEachFlat.
    @Unique
    private boolean fabrolia$startsSeen;

    // Behaviors whose status is their own business are asked every tick.
    @Unique
    private static final ClassValue<Boolean> fabrolia$PLAIN_STATUS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                Class<?> owner = type.getMethod("getStatus").getDeclaringClass();
                return owner == Behavior.class || owner == OneShot.class || owner == GateBehavior.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    @Shadow
    @Final
    private Map<Integer, Map<Activity, Set<BehaviorControl<? super E>>>> availableBehaviorsByPriority;

    @Shadow
    @Final
    private Set<Activity> activeActivities;

    @Inject(method = "addActivity*", at = @At("RETURN"))
    private void fabrolia$invalidateFlatOnAdd(CallbackInfo ci) {
        fabrolia$flatBehaviors = null;
    }

    @Inject(method = "removeAllBehaviors", at = @At("RETURN"))
    private void fabrolia$invalidateFlatOnClear(CallbackInfo ci) {
        fabrolia$flatBehaviors = null;
    }

    @WrapMethod(method = "startEachNonRunningBehavior")
    private void fabrolia$startEachFlat(ServerLevel level, E body, Operation<Void> original) {
        Object[] flat = fabrolia$flat();
        long time = level.getGameTime();
        for (int i = 0, n = flat.length; i < n; i += 3) {
            if (this.activeActivities.contains((Activity) flat[i])) {
                @SuppressWarnings("unchecked")
                var behaviors = (BehaviorControl<? super E>[]) flat[i + 1];
                boolean[] mayRun = (boolean[]) flat[i + 2];
                for (int j = 0; j < behaviors.length; j++) {
                    if (behaviors[j].getStatus() != Behavior.Status.STOPPED || behaviors[j].tryStart(level, body, time)) {
                        mayRun[j] = true;
                    }
                }
            }
        }
        fabrolia$startsSeen = true;
    }

    @Unique
    private Object[] fabrolia$flat() {
        Object[] flat = fabrolia$flatBehaviors;
        if (flat == null) {
            ArrayList<Object> tmp = new ArrayList<>();
            for (var byActivity : this.availableBehaviorsByPriority.values()) {
                for (var entry : byActivity.entrySet()) {
                    tmp.add(entry.getKey());
                    tmp.add(entry.getValue().toArray(new BehaviorControl<?>[0]));
                    boolean[] mayRun = new boolean[entry.getValue().size()];
                    Arrays.fill(mayRun, true);
                    tmp.add(mayRun);
                }
            }
            flat = tmp.toArray();
            fabrolia$flatBehaviors = flat;
        }
        return flat;
    }

    @Override
    public BlockPos fabrolia$retainedCopperContainerPos() {
        // CopperGolemAi installs one native transport behavior directly in its activity.
        // Even STOPPED can retain its target. Read the actual behavior, not a memory proxy.
        Object[] flat = fabrolia$flat();
        for (int i = 1; i < flat.length; i += 3) {
            for (Object behavior : (Object[]) flat[i]) {
                if (behavior instanceof CopperContainerFootprint.RetainedTarget transport) {
                    BlockPos pos = transport.fabrolia$retainedCopperContainerPos();
                    if (pos != null) return pos;
                }
            }
        }
        return null;
    }

    // Lithium's ai.task.launch mixin is cancelled here, so collect RUNNING behaviors across all activities from
    // the flat snapshot in vanilla order; getRunningBehaviors() stays vanilla for other callers.
    @WrapOperation(
            method = "tickEachRunningBehavior",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/Brain;getRunningBehaviors()Ljava/util/List;"))
    private List<BehaviorControl<? super E>> fabrolia$runningFromFlat(
            Brain<E> self, Operation<List<BehaviorControl<? super E>>> original) {
        Object[] flat = fabrolia$flat();
        ObjectArrayList<BehaviorControl<? super E>> running = new ObjectArrayList<>();
        boolean askAll = !fabrolia$startsSeen;
        fabrolia$startsSeen = false;
        for (int i = 1, n = flat.length; i < n; i += 3) {
            @SuppressWarnings("unchecked")
            var behaviors = (BehaviorControl<? super E>[]) flat[i];
            boolean[] mayRun = (boolean[]) flat[i + 1];
            for (int j = 0; j < behaviors.length; j++) {
                if (!mayRun[j] && !askAll) continue;
                boolean runs = behaviors[j].getStatus() == Behavior.Status.RUNNING;
                if (runs) running.add(behaviors[j]);
                mayRun[j] = runs || !fabrolia$PLAIN_STATUS.get(behaviors[j].getClass());
            }
        }
        return running;
    }

    @Inject(method = {"setMemoryInternal(Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;Ljava/lang/Object;)V",
            "setMemoryInternal(Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;Ljava/lang/Object;J)V"}, at = @At("RETURN"))
    private void fabrolia$tellJobSite(CallbackInfo ci, @Local(argsOnly = true) MemoryModuleType<?> type) {
        if (type == MemoryModuleType.JOB_SITE) JobSiteNeighbors.siteGiven();
    }

    @Shadow
    @Final
    @Mutable
    private Map<MemoryModuleType<?>, MemorySlot<?>> memories;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$useAtomicStorage(CallbackInfo ci) {
        if (!(this.memories instanceof AtomicMemoryStorage)) {
            this.memories = new AtomicMemoryStorage(BuiltInRegistries.MEMORY_MODULE_TYPE, this.memories);
        }
    }
}

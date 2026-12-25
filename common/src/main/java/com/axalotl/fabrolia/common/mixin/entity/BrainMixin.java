package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.api.utils.AtomicMemoryStorage;
import com.axalotl.fabrolia.common.regions.CopperContainerFootprint;
import com.axalotl.fabrolia.common.utils.BrainCompatibility;
import com.axalotl.fabrolia.common.utils.FlatBehaviors;
import com.axalotl.fabrolia.common.utils.MemoryGate;
import com.axalotl.fabrolia.common.utils.RunningMarks;
import com.axalotl.fabrolia.common.utils.SmallMembershipSet;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.sensing.SensorType;
import net.minecraft.world.entity.schedule.Activity;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashSet;
import java.util.Map;

@Mixin(value = Brain.class, priority = 1500)
public class BrainMixin<E extends LivingEntity> implements CopperContainerFootprint.RetainedTarget, MemoryGate.Slots {

    // ---- flat behavior snapshot (2026-07-12) --------------------------------
    // startEachNonRunningBehavior walked TreeMap -> HashMap -> LinkedHashSet
    // every tick per brain-mob (1.7 core-ms self just iterating on the
    // 2026-07-11 profiles). The structure only changes in addActivity /
    // removeAllBehaviors, so a flattened snapshot (FlatBehaviors) in the
    // exact original iteration order (TreeMap ascending priority, inner maps'
    // own order, LinkedHashSet insertion order) is observably identical. As in
    // vanilla, activeActivities decides per (priority, activity) entry, before
    // that entry's behaviors; the STOPPED filter stays live per behavior. The
    // entries of the active activities are remembered until the set changes, so
    // the inactive ones are not visited at all.
    @org.spongepowered.asm.mixin.Unique
    private volatile FlatBehaviors fabrolia$flatBehaviors;

    @org.spongepowered.asm.mixin.Unique
    private FlatBehaviors.Plan fabrolia$activePlan;

    @org.spongepowered.asm.mixin.Unique
    private RunningMarks fabrolia$runningMarks;

    @Shadow
    @org.spongepowered.asm.mixin.Final
    private java.util.Map<Integer, java.util.Map<net.minecraft.world.entity.schedule.Activity, java.util.Set<net.minecraft.world.entity.ai.behavior.BehaviorControl<? super E>>>> availableBehaviorsByPriority;

    @Shadow
    @org.spongepowered.asm.mixin.Final
    private java.util.Set<net.minecraft.world.entity.schedule.Activity> activeActivities;

    // Swapped at its creation, before anything can hold the vanilla set: the field stays final and
    // the set returned by getActiveActivities() is the live one, whoever changes it. A set another
    // mod put here instead is kept, and if the creation itself is gone the vanilla lookup stays.
    @ModifyExpressionValue(method = "<init>*",
            at = @At(value = "NEW", target = "java/util/HashSet"),
            slice = @Slice(
                    from = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
                            target = "Lnet/minecraft/world/entity/ai/Brain;coreActivities:Ljava/util/Set;"),
                    to = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
                            target = "Lnet/minecraft/world/entity/ai/Brain;activeActivities:Ljava/util/Set;")),
            require = 0)
    private HashSet<Activity> fabrolia$activeActivitySet(HashSet<Activity> created) {
        return SmallMembershipSet.inPlaceOf(created);
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "addActivity*", at = @org.spongepowered.asm.mixin.injection.At("RETURN"))
    private void fabrolia$invalidateFlatOnAdd(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        fabrolia$flatBehaviors = null;
    }

    @org.spongepowered.asm.mixin.injection.Inject(method = "removeAllBehaviors", at = @org.spongepowered.asm.mixin.injection.At("RETURN"))
    private void fabrolia$invalidateFlatOnClear(org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        fabrolia$flatBehaviors = null;
    }

    @com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod(method = "startEachNonRunningBehavior")
    private void fabrolia$startEachFlat(net.minecraft.server.level.ServerLevel level, E body,
                                        com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
        FlatBehaviors flat = fabrolia$flat();
        long time = level.getGameTime();
        // A set another mod put here cannot say when it changes, so every entry is checked.
        if (!(this.activeActivities instanceof SmallMembershipSet<Activity> active)) {
            fabrolia$startCheckingEach(flat, 0, level, body, time);
            return;
        }
        FlatBehaviors.Plan plan = fabrolia$activePlan;
        if (plan == null || !plan.matches(flat, active)) fabrolia$activePlan = plan = flat.plan(active);
        for (int entry : plan.entries()) {
            flat.startStopped(entry, level, body, time);
            // A behavior changed the activities: they decide anew from the next entry on.
            if (active.version() != plan.version()) {
                fabrolia$startCheckingEach(flat, entry + 1, level, body, time);
                return;
            }
        }
    }

    @org.spongepowered.asm.mixin.Unique
    private void fabrolia$startCheckingEach(FlatBehaviors flat, int from,
                                            net.minecraft.server.level.ServerLevel level, E body, long time) {
        Activity[] activities = flat.activities();
        for (int i = from; i < activities.length; i++) {
            if (this.activeActivities.contains(activities[i])) flat.startStopped(i, level, body, time);
        }
    }

    /** The flat snapshot, rebuilt after addActivity / removeAllBehaviors. */
    @org.spongepowered.asm.mixin.Unique
    private FlatBehaviors fabrolia$flat() {
        FlatBehaviors flat = fabrolia$flatBehaviors;
        if (flat == null) {
            flat = FlatBehaviors.of(this.availableBehaviorsByPriority);
            fabrolia$flatBehaviors = flat;
        }
        return flat;
    }

    @Override
    public BlockPos fabrolia$retainedCopperContainerPos() {
        // CopperGolemAi installs one native transport behavior directly in its activity.
        // Even STOPPED can retain its target. Read the actual behavior, not a memory proxy.
        for (Object behavior : fabrolia$flat().behaviors()) {
            if (behavior instanceof CopperContainerFootprint.RetainedTarget transport) {
                BlockPos pos = transport.fabrolia$retainedCopperContainerPos();
                if (pos != null) return pos;
            }
        }
        return null;
    }

    // ---- running behaviors from the flat snapshot ----------------------------
    // tickEachRunningBehavior asks getRunningBehaviors() every tick, which walks
    // the same TreeMap -> HashMap -> LinkedHashSet structure over the behaviors
    // of every activity (active or not) and collects the RUNNING ones into a new
    // list. Lithium replaces that walk (ai.task.launch), but that mixin is
    // cancelled here (MixinCanceller), so every brain mob paid the vanilla walk:
    // a third of a villager's brain tick on the 2026-11-18 profiles. The flat
    // snapshot holds the same behaviors in the same order, so the list handed to
    // vanilla's loop is identical: complete before the first tickOrStop, same
    // members, same order. RunningMarks skips the behaviors that have not
    // started since they last read STOPPED. getRunningBehaviors() itself stays
    // vanilla for every other caller.
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(
            method = "tickEachRunningBehavior",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/Brain;getRunningBehaviors()Ljava/util/List;"))
    private java.util.List<net.minecraft.world.entity.ai.behavior.BehaviorControl<? super E>> fabrolia$runningFromFlat(
            Brain<E> self,
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<java.util.List<net.minecraft.world.entity.ai.behavior.BehaviorControl<? super E>>> original) {
        net.minecraft.world.entity.ai.behavior.BehaviorControl<?>[] behaviors = fabrolia$flat().behaviors();
        RunningMarks marks = fabrolia$runningMarks;
        if (marks == null || !marks.covers(behaviors)) {
            fabrolia$runningMarks = marks = new RunningMarks(behaviors, marks);
        }
        return marks.running();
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

    @Override
    public AtomicMemoryStorage fabrolia$memorySlots() {
        return this.memories instanceof AtomicMemoryStorage storage ? storage : null;
    }

    // ---- sensors from an array -----------------------------------------------
    // Only the constructor adds sensors, so the values never change while the size is the same.
    @Shadow
    @Final
    private Map<SensorType<? extends Sensor<? super E>>, Sensor<? super E>> sensors;

    @org.spongepowered.asm.mixin.Unique
    private Sensor<? super E>[] fabrolia$sensors;

    @SuppressWarnings("unchecked")
    @com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod(method = "tickSensors")
    private void fabrolia$tickSensorArray(net.minecraft.server.level.ServerLevel level, E body,
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
        if (!BrainCompatibility.nativeBrainReads()) {
            original.call(level, body);
            return;
        }
        Sensor<? super E>[] array = fabrolia$sensors;
        if (array == null || array.length != this.sensors.size()) {
            fabrolia$sensors = array = this.sensors.values().toArray(new Sensor[0]);
        }
        for (Sensor<? super E> sensor : array) sensor.tick(level, body);
    }
}

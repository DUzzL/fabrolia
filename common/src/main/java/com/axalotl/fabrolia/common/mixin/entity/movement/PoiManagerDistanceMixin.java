package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.utils.FabroliaPoiTracker;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/**
 * {@link PoiManager} side of tracker deferral ({@link PoiDistanceTrackerMixin}): defers
 * {@code update} calls and drains before {@code runAllUpdates}, with {@code getLevel} under
 * the tracker monitor.
 */
@Mixin(PoiManager.class)
public abstract class PoiManagerDistanceMixin {

    /** Enqueue instead of notifying the graph inline; {@code level} is recomputed on drain. */
    @WrapOperation(
            method = "setDirty(J)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/village/poi/PoiManager$DistanceTracker;update(JIZ)V"))
    private void fabrolia$deferSetDirty(@Coerce FabroliaPoiTracker tracker,
                                        long sectionPos, int level, boolean decrease,
                                        Operation<Void> original) {
        tracker.fabrolia$enqueueTrackerUpdate(sectionPos);
    }

    @WrapOperation(
            method = "onSectionLoad(Lnet/minecraft/world/entity/ai/village/poi/PoiSection;J)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/village/poi/PoiManager$DistanceTracker;update(JIZ)V"))
    private void fabrolia$deferSectionLoad(@Coerce FabroliaPoiTracker tracker,
                                           long sectionPos, int level, boolean decrease,
                                           Operation<Void> original) {
        tracker.fabrolia$enqueueTrackerUpdate(sectionPos);
    }

    /**
     * Drain right before {@code runAllUpdates()} so {@code super.tick}'s {@code onSectionLoad} enqueues apply this
     * tick.
     */
    @WrapOperation(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/village/poi/PoiManager$DistanceTracker;runAllUpdates()V"))
    private void fabrolia$drainOnTick(@Coerce FabroliaPoiTracker tracker, Operation<Void> original) {
        tracker.fabrolia$drainTrackerUpdates();
        original.call(tracker);
    }

    /** Drain at query time so same-tick POI mutations are visible without forcing chunk loads. */
    @WrapOperation(
            method = "sectionsToVillage",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/village/poi/PoiManager$DistanceTracker;runAllUpdates()V"))
    private void fabrolia$drainOnQuery(@Coerce FabroliaPoiTracker tracker, Operation<Void> original,
                                       SectionPos pos) {
        tracker.fabrolia$drainTrackerUpdates();
        original.call(tracker);
    }

    /** Read {@code getLevel} under the tracker monitor so concurrent relaxation waves cannot tear or rehash the map. */
    @WrapOperation(
            method = "sectionsToVillage",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/village/poi/PoiManager$DistanceTracker;getLevel(J)I"))
    private int fabrolia$readLevelUnderGraphMonitor(@Coerce Object tracker, long sectionPos,
                                                    Operation<Integer> original) {
        synchronized (tracker) {
            return original.call(tracker, sectionPos);
        }
    }
}

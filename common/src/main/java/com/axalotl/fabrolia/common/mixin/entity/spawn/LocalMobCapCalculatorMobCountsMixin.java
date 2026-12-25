package com.axalotl.fabrolia.common.mixin.entity.spawn;

import com.axalotl.fabrolia.api.fastutil.AtomicMobCategoryCounts;
import com.axalotl.fabrolia.api.spawn.FabroliaMobCountsView;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.parallelised.utils.LocalCapSeedBridge;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Replaces {@code MobCounts.counts} with an {@link AtomicMobCategoryCounts} view backed by an
 * {@link AtomicIntegerArray} indexed by {@link MobCategory#ordinal()}, keeping parallel spawn
 * increments, cap checks, and pack reservations on one race-free source of truth.
 */
@Mixin(value = LocalMobCapCalculator.MobCounts.class, priority = 1100)
public abstract class LocalMobCapCalculatorMobCountsMixin implements FabroliaMobCountsView {

    @Mutable
    @Final
    @Shadow
    private Object2IntMap<MobCategory> counts;

    @Unique
    private AtomicIntegerArray fabrolia$atomic;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$initAtomic(CallbackInfo ci) {
        this.fabrolia$atomic = new AtomicIntegerArray(LocalCapSeedBridge.CATS.length);
        this.counts = new AtomicMobCategoryCounts(this.fabrolia$atomic);
    }

    @WrapMethod(method = "add(Lnet/minecraft/world/entity/MobCategory;)V")
    private void fabrolia$atomicAdd(MobCategory category, Operation<Void> original) {
        if (FabroliaConfig.disabled || !FabroliaConfig.enableFabroliaSpawn) {
            original.call(category);
        } else {
            this.fabrolia$atomic.incrementAndGet(category.ordinal());
        }
        LocalCapSeedBridge.recordSeedIncrement((LocalMobCapCalculator.MobCounts) (Object) this);
    }

    @Override
    public void fabrolia$addCopies(int categoryOrdinal, int copies) {
        if (copies <= 0) {
            return;
        }
        MobCategory category = LocalCapSeedBridge.CATS[categoryOrdinal];
        if (FabroliaConfig.disabled || !FabroliaConfig.enableFabroliaSpawn) {
            LocalMobCapCalculator.MobCounts self = (LocalMobCapCalculator.MobCounts) (Object) this;
            for (int i = 0; i < copies; i++) {
                self.add(category);
            }
            return;
        }
        this.fabrolia$atomic.addAndGet(categoryOrdinal, copies);
    }

    @WrapMethod(method = "canSpawn(Lnet/minecraft/world/entity/MobCategory;)Z")
    private boolean fabrolia$atomicCanSpawn(MobCategory category, Operation<Boolean> original) {
        if (FabroliaConfig.disabled || !FabroliaConfig.enableFabroliaSpawn) {
            return original.call(category);
        }
        return this.fabrolia$atomic.get(category.ordinal()) < category.getMaxInstancesPerChunk();
    }

    @Override
    public AtomicIntegerArray fabrolia$countsArray() {
        return this.fabrolia$atomic;
    }
}

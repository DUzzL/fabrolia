package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.caffeinemc.mods.lithium.common.block.TrackedBlockStatePredicate;
import net.caffeinemc.mods.lithium.common.world.section.LithiumSectionData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;

/** The array load must stay with ensureUpdated. A tag rebind changes the version it validates. */
@Mixin(value = LithiumSectionData.SectionData.class, remap = false)
abstract class FabroliaLithiumCrowdCountsMixin {
    @WrapMethod(method = "getBlockCount")
    private short fabrolia$countDuringVisit(int flag, Operation<Short> original) {
        if (!MobTurn.active()) return original.call(flag);
        synchronized (MobTurn.class) {
            return original.call(flag);
        }
    }

    @WrapMethod(method = "maybeHasAnyBlock")
    private boolean fabrolia$testDuringVisit(int flag, Operation<Boolean> original) {
        if (!MobTurn.active()) return original.call(flag);
        synchronized (MobTurn.class) {
            return original.call(flag);
        }
    }
}

@Mixin(value = TrackedBlockStatePredicate.class, remap = false)
abstract class FabroliaLithiumCrowdRebindMixin {
    @WrapMethod(method = "onTagRebind")
    private static void fabrolia$publishVersion(ResourceKey<?> key, Operation<Void> original) {
        synchronized (MobTurn.class) {
            original.call(key);
        }
    }
}

@Mixin(value = LevelChunkSection.class, priority = 1500)
abstract class FabroliaLithiumCrowdSectionMixin {
    @WrapMethod(method = "lithium$getSectionData", remap = false)
    private LithiumSectionData.SectionData fabrolia$initializeOnce(Operation<LithiumSectionData.SectionData> original) {
        if (!MobTurn.active()) return original.call();
        synchronized (MobTurn.class) {
            return original.call();
        }
    }
}

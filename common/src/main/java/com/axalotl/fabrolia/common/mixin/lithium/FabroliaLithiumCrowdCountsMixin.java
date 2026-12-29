package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.SectionReadFence;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.caffeinemc.mods.lithium.common.block.TrackedBlockStatePredicate;
import net.caffeinemc.mods.lithium.common.world.section.LithiumSectionData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** The array load must stay with ensureUpdated. A tag rebind changes the version it validates. */
@Mixin(value = LithiumSectionData.SectionData.class, remap = false)
abstract class FabroliaLithiumCrowdCountsMixin {
    @Shadow LevelChunkSection chunkSection;
    @WrapMethod(method = "getBlockCount")
    private short fabrolia$countDuringVisit(int flag, Operation<Short> original) {
        if (!SectionReadFence.reading()) return original.call(flag);
        synchronized (SectionReadFence.lock(chunkSection)) {
            return original.call(flag);
        }
    }

    @WrapMethod(method = "maybeHasAnyBlock")
    private boolean fabrolia$testDuringVisit(int flag, Operation<Boolean> original) {
        if (!SectionReadFence.reading()) return original.call(flag);
        synchronized (SectionReadFence.lock(chunkSection)) {
            return original.call(flag);
        }
    }
}

@Mixin(value = TrackedBlockStatePredicate.class, remap = false)
abstract class FabroliaLithiumCrowdRebindMixin {
    @WrapMethod(method = "onTagRebind")
    private static void fabrolia$publishVersion(ResourceKey<?> key, Operation<Void> original) {
        SectionReadFence.rebind(() -> original.call(key));
    }
}

@Mixin(value = LevelChunkSection.class, priority = 1500)
abstract class FabroliaLithiumCrowdSectionMixin {
    // The data holder is installed once. A reload invalidates its counts, not the holder.
    @Unique private volatile boolean fabrolia$dataPublished;

    @WrapMethod(method = "lithium$getSectionData", remap = false)
    private LithiumSectionData.SectionData fabrolia$initializeOnce(Operation<LithiumSectionData.SectionData> original) {
        if (!SectionReadFence.reading() || fabrolia$dataPublished) return original.call();
        synchronized (SectionReadFence.lock(this)) {
            var data = original.call();
            fabrolia$dataPublished = true;
            return data;
        }
    }
}

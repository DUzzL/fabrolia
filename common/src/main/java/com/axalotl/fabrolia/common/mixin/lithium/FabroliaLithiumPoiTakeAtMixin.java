package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.utils.PoiStripes;
import com.axalotl.fabrolia.common.utils.FabroliaPoiLoadGate;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.caffeinemc.mods.lithium.common.world.interests.PointOfInterestSetExtended;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Reimplements Lithium's {@code lithium$takeAt} (which bypassed POI stripes, discarded
 * {@code acquireTicket()}'s boolean, and skipped {@code biPredicate}) using
 * {@link PoiStripes#takeTicketAtomically} (single-stripe, resident column lease).
 * Extends {@link SectionStorage} only for superclass {@code getOrLoad} access (dummy constructor
 * is not merged); cancelled by {@code MixinCanceller} without Lithium.
 */
@Mixin(value = PoiManager.class, priority = 2000)
public abstract class FabroliaLithiumPoiTakeAtMixin extends SectionStorage<PoiSection, PoiSection.Packed> {

    private FabroliaLithiumPoiTakeAtMixin() {
        super(null, null, null, null, null, null, null, null);
    }

    @WrapMethod(method = "lithium$takeAt", remap = false)
    private Optional<BlockPos> fabrolia$atomicTakeAt(Predicate<Holder<PoiType>> typeFilter,
                                                     BiPredicate<Holder<PoiType>, BlockPos> biPredicate,
                                                     BlockPos blockPos,
                                                     Operation<Optional<BlockPos>> original) {
        Optional<PoiSection> poiSection = this.getOrLoad(SectionPos.asLong(blockPos));
        if (poiSection.isEmpty()) {
            return Optional.empty();
        }
        PoiRecord record = ((PointOfInterestSetExtended) poiSection.get()).lithium$getAt(blockPos);
        if (record == null
                || !typeFilter.test(record.getPoiType())
                || !biPredicate.test(record.getPoiType(), record.getPos())) {
            return Optional.empty();
        }
        return PoiStripes.takeTicketAtomically((FabroliaPoiLoadGate) this, record);
    }
}

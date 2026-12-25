package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.api.fastutil.ConcurrentLongOpenHashSet;
import com.axalotl.fabrolia.common.utils.FabroliaPoiLoadGate;
import com.axalotl.fabrolia.common.utils.PoiStripes;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Stripes {@link PoiManager} writes by record chunk via {@link PoiStripes}.
 *
 * <p>Queries run lock-free (brain predicates nest queries across centers, so striping queries
 * deadlocks); {@code take} queries lock-free and acquires atomically under {@code stripe(record.pos)}
 * via {@link PoiStripes#takeTicketAtomically}.
 */
@Mixin(PoiManager.class)
public class PoiManagerMixin {

    @Mutable
    @Shadow
    @Final
    private LongSet loadedChunks;

    // Lithium's fast_portals is cancelled, so workers hit vanilla ensureLoadedAndValid on loadedChunks;
    // a monitor would deadlock across getChunk(EMPTY), and SynchronisePlugin rewriting is config-global.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$concurrentLoadedChunks(CallbackInfo ci) {
        this.loadedChunks = new ConcurrentLongOpenHashSet();
    }

    /** Lock-free query followed by atomic ticket acquisition under {@code stripe(record.pos)}. */
    @WrapMethod(method = "take")
    private Optional<BlockPos> fabrolia$atomicTake(Predicate<Holder<PoiType>> typePredicate,
                                                   BiPredicate<Holder<PoiType>, BlockPos> combinedPredicate,
                                                   BlockPos center, int distance,
                                                   Operation<Optional<BlockPos>> original) {
        PoiManager self = (PoiManager) (Object) this;
        return self.getInRange(typePredicate, center, distance, PoiManager.Occupancy.HAS_SPACE)
                .filter(poi -> combinedPredicate.test(poi.getPoiType(), poi.getPos()))
                .findFirst()
                .flatMap(record -> PoiStripes.takeTicketAtomically((FabroliaPoiLoadGate) self, record));
    }

    /** Re-check existence under the column stripe so a concurrent removal answers {@code false} instead of throwing. */
    @WrapMethod(method = "release")
    private boolean fabrolia$syncRelease(BlockPos pos, Operation<Boolean> original) {
        PoiManager self = (PoiManager) (Object) this;
        return PoiStripes.mutateColumn((FabroliaPoiLoadGate) this, pos.getX() >> 4, pos.getZ() >> 4,
                () -> self.exists(pos, type -> true) && original.call(pos));
    }

    @WrapMethod(method = "add")
    private PoiRecord fabrolia$syncAdd(BlockPos pos, Holder<PoiType> type, Operation<PoiRecord> original) {
        return PoiStripes.mutateColumn((FabroliaPoiLoadGate) this, pos.getX() >> 4, pos.getZ() >> 4,
                () -> original.call(pos, type));
    }

    @WrapMethod(method = "remove")
    private void fabrolia$syncRemove(BlockPos pos, Operation<Void> original) {
        PoiStripes.mutateColumn((FabroliaPoiLoadGate) this, pos.getX() >> 4, pos.getZ() >> 4,
                () -> original.call(pos));
    }

    /**
     * Stripes section refresh and {@code getOrCreate} against concurrent {@code add}/{@code remove} on the same chunk.
     */
    @WrapMethod(method = "checkConsistencyWithBlocks")
    private void fabrolia$syncCheckConsistency(SectionPos sectionPos, LevelChunkSection section,
                                               Operation<Void> original) {
        PoiStripes.mutateColumn((FabroliaPoiLoadGate) this, sectionPos.x(), sectionPos.z(),
                () -> original.call(sectionPos, section));
    }
}

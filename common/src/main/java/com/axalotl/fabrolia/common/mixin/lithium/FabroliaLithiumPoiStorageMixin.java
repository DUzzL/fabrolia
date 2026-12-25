package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.api.fastutil.LockedLong2ObjectMap;
import com.axalotl.fabrolia.common.utils.FabroliaPoiLoadGate;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.caffeinemc.mods.lithium.common.util.functions.FunLongAnd5;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.BitSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Predicate;

/**
 * Guards Lithium's {@code columns} sidecar and POI column readers on {@link SectionStorage}.
 * Priority 2000 (after Lithium's 1000); cancelled by {@code MixinCanceller} without Lithium.
 * Only each {@code columns.get} probe takes the storage read lock and clones the {@code BitSet}
 * (holding the read lock across {@code unpackChunk} would self-deadlock {@code StampedLock} or
 * invert {@code loadLock -> storageRW}); a per-column lease spans unpack and synchronous reads,
 * while C2ME unload defers rather than waiting on the lease.
 */
@Mixin(value = SectionStorage.class, priority = 2000)
public abstract class FabroliaLithiumPoiStorageMixin<R> {

    @Shadow
    @Final
    private Long2ObjectMap<Optional<R>> storage;

    @Shadow
    protected abstract void unpackChunk(ChunkPos chunkPos);

    @WrapMethod(method = "lithium$getNonEmptyPOISections", remap = false)
    private BitSet fabrolia$acquireColumnFlags(int chunkX, int chunkZ, Operation<BitSet> original) {
        long chunkKey = ChunkPos.pack(chunkX, chunkZ);
        return ((FabroliaPoiLoadGate) this).fabrolia$acquirePoiColumn(chunkKey, () -> {
            // The column can be partially visible even on the initial hit
            // while another worker is still unpacking its remaining sections.
            this.unpackChunk(ChunkPos.unpack(chunkKey));
            return original.call(chunkX, chunkZ);
        });
    }

    @WrapMethod(method = "lithium$getFirstInRangeInChunkColumn", remap = false)
    private <S, T, U> U fabrolia$acquireMappedColumn(int chunkX, int chunkZ, long deltaYSqMargin,
            BlockPos center, long radiusSq,
            FunLongAnd5<R, BlockPos, Predicate<Holder<S>>, Predicate<BlockPos>, T, U> sectionMapper,
            Predicate<Holder<S>> predicate, Predicate<BlockPos> filter, T status, Operation<U> original) {
        return ((FabroliaPoiLoadGate) this).fabrolia$acquirePoiColumn(ChunkPos.pack(chunkX, chunkZ),
                () -> original.call(chunkX, chunkZ, deltaYSqMargin, center, radiusSq,
                        sectionMapper, predicate, filter, status));
    }

    @WrapMethod(method = "lithium$getInChunkColumn", remap = false)
    private Iterable<R> fabrolia$acquireColumnElements(int chunkX, int chunkZ, Operation<Iterable<R>> original) {
        return ((FabroliaPoiLoadGate) this).fabrolia$acquirePoiColumn(ChunkPos.pack(chunkX, chunkZ), () -> {
            ArrayList<R> elements = new ArrayList<>();
            original.call(chunkX, chunkZ).forEach(elements::add);
            return List.copyOf(elements);
        });
    }

    /**
     * Read-locks and clones both {@code columns.get} probes ({@code require = 2}); {@code unpackChunk} runs unlocked
     * between them.
     */
    @WrapOperation(
            method = "lithium$getNonEmptyPOISections",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;get(J)Ljava/lang/Object;",
                    remap = false),
            require = 2,
            remap = false)
    private Object fabrolia$snapshotColumn(Long2ObjectOpenHashMap<?> columns, long key, Operation<Object> original) {
        if (this.storage instanceof LockedLong2ObjectMap<?> locked) {
            StampedLock lock = locked.lock();
            long stamp = lock.readLock();
            try {
                Object flags = original.call(columns, key);
                return flags == null ? null : ((BitSet) flags).clone();
            } finally {
                lock.unlockRead(stamp);
            }
        }
        return original.call(columns, key);
    }

    /** Weakly-consistent stream probes after lease release expect {@link Optional#empty()}, never null. */
    @WrapOperation(
            method = "lithium$getElementAt",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;get(J)Ljava/lang/Object;",
                    remap = false),
            require = 1,
            remap = false)
    private Object fabrolia$emptyWhenEvicted(Long2ObjectMap<?> storageMap, long key, Operation<Object> original) {
        Object section = original.call(storageMap, key);
        return section == null ? Optional.empty() : section;
    }
}

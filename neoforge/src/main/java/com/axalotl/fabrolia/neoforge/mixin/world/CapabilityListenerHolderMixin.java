package com.axalotl.fabrolia.neoforge.mixin.world;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.capabilities.CapabilityListenerHolder;
import net.neoforged.neoforge.capabilities.ICapabilityInvalidationListener;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * NeoForge keeps the capability caches of a whole level in plain maps
 * ({@code Level.invalidateCapabilities}, {@code BlockCapabilityCache}): every island adds
 * and invalidates while Main invalidates chunks and drops collected caches each tick.
 *
 * <p>The maps are only touched under a lock. The listeners run outside of it: they are mod
 * code and may wait for Main, which takes the same lock every tick. NeoForge calls them in
 * the middle of its walk over the set, so the walk is replaced by a copy taken first.
 */
@Mixin(CapabilityListenerHolder.class)
public abstract class CapabilityListenerHolderMixin {

    @Shadow
    @Final
    private Long2ReferenceMap<Long2ReferenceMap<Set<WeakReference<ICapabilityInvalidationListener>>>>
            byChunkThenBlock;

    @WrapMethod(method = "addListener")
    private void fabrolia$lockedAdd(BlockPos pos, ICapabilityInvalidationListener listener,
                                    Operation<Void> original) {
        synchronized (this.byChunkThenBlock) {
            original.call(pos, listener);
        }
    }

    @WrapMethod(method = "clean")
    private void fabrolia$lockedClean(Operation<Void> original) {
        synchronized (this.byChunkThenBlock) {
            original.call();
        }
    }

    /**
     * @author Fabrolia
     * @reason the listeners run between two steps on the maps
     */
    @Overwrite
    public void invalidatePos(BlockPos pos) {
        fabrolia$invalidate(ChunkPos.pack(pos), pos);
    }

    /**
     * @author Fabrolia
     * @reason the listeners run between two steps on the maps
     */
    @Overwrite
    public void invalidateChunk(ChunkPos chunkPos) {
        fabrolia$invalidate(chunkPos.pack(), null);
    }

    /** Calls the listeners of one block, or of the whole chunk, and drops those that are done. */
    @Unique
    private void fabrolia$invalidate(long chunk, @Nullable BlockPos pos) {
        List<Set<WeakReference<ICapabilityInvalidationListener>>> sets;
        List<List<WeakReference<ICapabilityInvalidationListener>>> listeners;
        synchronized (this.byChunkThenBlock) {
            Long2ReferenceMap<Set<WeakReference<ICapabilityInvalidationListener>>> blocks =
                    this.byChunkThenBlock.get(chunk);
            if (blocks == null) return;
            if (pos == null) {
                sets = new ArrayList<>(blocks.values());
            } else {
                Set<WeakReference<ICapabilityInvalidationListener>> set = blocks.get(pos.asLong());
                if (set == null) return;
                sets = List.of(set);
            }
            listeners = new ArrayList<>(sets.size());
            for (Set<WeakReference<ICapabilityInvalidationListener>> set : sets) {
                listeners.add(new ArrayList<>(set));
            }
        }
        for (int i = 0; i < sets.size(); i++) {
            List<WeakReference<ICapabilityInvalidationListener>> done = null;
            for (WeakReference<ICapabilityInvalidationListener> reference : listeners.get(i)) {
                ICapabilityInvalidationListener listener = reference.get();
                if (listener == null || !listener.onInvalidate()) {
                    if (done == null) done = new ArrayList<>();
                    done.add(reference);
                }
            }
            if (done == null) continue;
            synchronized (this.byChunkThenBlock) {
                for (WeakReference<ICapabilityInvalidationListener> reference : done) {
                    sets.get(i).remove(reference);
                }
            }
        }
    }
}

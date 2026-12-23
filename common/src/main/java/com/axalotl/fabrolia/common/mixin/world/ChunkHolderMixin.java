package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.MainPacketBlockCorrections;
import com.axalotl.fabrolia.common.regions.StopAfterFailure;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Guards the three mutator paths on a {@link ChunkHolder} that can race when random ticks
 * fire on the fabrolia pool: a block update may originate from one chunk's tick and land in a
 * neighbour chunk's holder (fire spread, water flow, falling block landing, …), so two
 * workers can hit {@code blockChanged} on the SAME holder concurrently. A per-instance
 * monitor narrows the contention to that holder — previous code used a single static
 * lock that serialised every block change across the entire server.
 *
 * <p>All three vanilla methods mutate only this-instance fields ({@code changedBlocksPerSection},
 * {@code hasChangedSections}, the two light filter {@link java.util.BitSet}s, and the
 * broadcast bookkeeping), so a per-instance lock is correctness-equivalent to the old
 * global lock while letting N workers update N different holders in parallel.
 */
@Mixin(value = ChunkHolder.class, priority = 1500)
public class ChunkHolderMixin implements MainPacketBlockCorrections.Holder {
    @Shadow @Final private LevelHeightAccessor levelHeightAccessor;
    @Shadow @Final private ShortSet[] changedBlocksPerSection;
    @Shadow private boolean hasChangedSections;

    @Shadow private void broadcastBlockEntity(List<ServerPlayer> players, Level level, BlockPos blockPos) {}

    @WrapMethod(method = "broadcastChanges")
    private void wrapBroadcastChanges(LevelChunk chunk, Operation<Void> original) {
        synchronized (this) {
            original.call(chunk);
        }
    }

    @WrapMethod(method = "blockChanged")
    private boolean wrapBlockChanged(BlockPos pos, Operation<Boolean> original) {
        synchronized (this) {
            if (!MainPacketBlockCorrections.capturing()) return original.call(pos);
            ChunkHolder holder = (ChunkHolder) (Object) this;
            LevelChunk chunk = holder.getTickingChunk();
            if (chunk == null) return original.call(pos);
            int index = levelHeightAccessor.getSectionIndex(pos.getY());
            ShortSet before = changedBlocksPerSection[index];
            short local = SectionPos.sectionRelativePos(pos);
            boolean pending = before != null && before.contains(local);
            boolean result = original.call(pos);
            ShortSet after = changedBlocksPerSection[index];
            if (!pending && after != null && after.contains(local)) {
                MainPacketBlockCorrections.dirty(holder, chunk, pos, after);
            }
            return result;
        }
    }

    @Override
    public synchronized boolean fabrolia$takePacketChange(BlockPos pos, ShortSet generation) {
        int index = levelHeightAccessor.getSectionIndex(pos.getY());
        if (!MainPacketBlockCorrections.take(changedBlocksPerSection, index, pos, generation)) return false;
        if (changedBlocksPerSection[index] == null) {
            for (ShortSet remaining : changedBlocksPerSection) {
                if (remaining != null) return true;
            }
            hasChangedSections = false;
        }
        return true;
    }

    @Override
    public void fabrolia$broadcastBlockEntity(List<ServerPlayer> viewers, Level level, BlockPos pos) {
        broadcastBlockEntity(viewers, level, pos);
    }

    @WrapMethod(method = "sectionLightChanged")
    private boolean wrapSectionLightChanged(LightLayer layer, int chunkY, Operation<Boolean> original) {
        synchronized (this) {
            return original.call(layer, chunkY);
        }
    }

    /** The last save of vanilla's stop waits for every chunk without a limit. */
    @Inject(method = "isReadyForSaving", at = @At("RETURN"), cancellable = true)
    private void fabrolia$saveAsItIs(CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValue() && StopAfterFailure.waitsNoMore()) cir.setReturnValue(true);
    }
}
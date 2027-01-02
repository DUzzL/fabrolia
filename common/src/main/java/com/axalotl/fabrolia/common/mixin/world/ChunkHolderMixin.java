package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.MainPacketBlockCorrections;
import com.axalotl.fabrolia.common.regions.StopAfterFailure;
import com.axalotl.fabrolia.common.regions.WorkerChunkCache;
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
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Synchronizes {@code ChunkHolder}'s mutators per holder so neighbour-chunk block/light updates
 * from concurrent workers do not race on {@code changedBlocksPerSection}, {@code hasChangedSections},
 * or the light filter bitsets.
 */
@Mixin(value = ChunkHolder.class, priority = 1500)
public class ChunkHolderMixin implements MainPacketBlockCorrections.Holder {
    @Shadow @Final private LevelHeightAccessor levelHeightAccessor;
    @Shadow @Final private ShortSet[] changedBlocksPerSection;
    @Shadow private boolean hasChangedSections;

    @Shadow private void broadcastBlockEntity(List<ServerPlayer> players, Level level, BlockPos blockPos) {}

    @Inject(method = {"setTicketLevel", "updateFutures"}, at = @At("HEAD"), require = 2)
    private void fabrolia$beginTicketChange(CallbackInfo ci) {
        if (((Object) this).getClass() == ChunkHolder.class) {
            WorkerChunkCache.beginTransition(((ChunkHolder) (Object) this).getPos().pack());
        }
    }

    @Inject(method = {"setTicketLevel", "updateFutures"}, at = @At("RETURN"), require = 2)
    private void fabrolia$endTicketChange(CallbackInfo ci) {
        if (((Object) this).getClass() == ChunkHolder.class) {
            WorkerChunkCache.endTransition(((ChunkHolder) (Object) this).getPos().pack());
        }
    }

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
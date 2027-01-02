package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.BlockEntityTickerChunk;
import com.axalotl.fabrolia.common.utils.CopyOnWriteInt2ObjectMap;
import com.axalotl.fabrolia.common.regions.ChunkPostProcessing;
import com.axalotl.fabrolia.common.regions.ChunkRegionKeyed;
import com.axalotl.fabrolia.common.regions.EndPortalChunk;
import com.axalotl.fabrolia.common.regions.LevelTicksIslandAccess;
import com.axalotl.fabrolia.common.regions.OwedLight;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.TickDomains;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TheEndPortalBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gameevent.GameEventListenerRegistry;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin implements ChunkRegionKeyed, EndPortalChunk {

    @Shadow @Final private static TickingBlockEntity NULL_TICKER;

    @Inject(method = "<clinit>", at = @At("RETURN"))
    private static void fabrolia$bindRemovedTicker(CallbackInfo ci) {
        BlockEntityTickerChunk.bindRemovedDelegate(NULL_TICKER);
    }

    @Mutable
    @Shadow
    @Final
    private Int2ObjectMap<GameEventListenerRegistry> gameEventListenerRegistrySections;

    @Shadow
    @Final
    private Level level;

    @Shadow
    @Final
    private LevelChunkTicks<Block> blockTicks;

    /** Lazily cached region-grid key; plain fields suffice as grouping is single-threaded and recomputation is pure. */
    @Unique private long fabrolia$regionKey;
    @Unique private int fabrolia$regionShift = -1;

    /** Never cleared while the chunk is loaded; no initializer because the constructor adds block entities. */
    @Unique private volatile boolean fabrolia$heldEndPortal;

    @Override
    public boolean fabrolia$hasHeldEndPortal() {
        return fabrolia$heldEndPortal;
    }

    /** Covers every entry path for block entities: placed, generated, or loaded from disk. */
    @Inject(method = "setBlockEntity", at = @At("HEAD"))
    private void fabrolia$noteEndPortal(BlockEntity blockEntity, CallbackInfo ci) {
        if (blockEntity instanceof TheEndPortalBlockEntity) fabrolia$heldEndPortal = true;
    }

    /** Copy-on-write section map keeps listener registry reads lock-free and updates atomic across threads. */
    @Inject(method = "<init>*", at = @At("RETURN"))
    private void init(CallbackInfo ci) {
        gameEventListenerRegistrySections = new CopyOnWriteInt2ObjectMap<>();
    }

    /**
     * Serializes registry get/remove against Lithium's null-on-empty map swap so a concurrent get
     * cannot populate a discarded map. Lock order: section registry -> chunk -> Lithium storage.
     */
    @WrapMethod(method = "getListenerRegistry")
    private GameEventListenerRegistry fabrolia$serializeRegistryGet(int section, Operation<GameEventListenerRegistry> original) {
        synchronized (this) {
            return original.call(section);
        }
    }

    @WrapMethod(method = "removeGameEventListenerRegistry")
    private void fabrolia$serializeRegistryRemove(int section, Operation<Void> original) {
        synchronized (this) {
            original.call(section);
        }
    }

    /**
     * Anchors loaded pending delays against the container's tagged clock domain ({@link TickDomains#unpackBasis})
     * under the lane's structural stripe, keeping basis resolution and queue population atomic against retags and
     * schedules.
     */
    @WrapOperation(method = "unpackTicks",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/ticks/LevelChunkTicks;unpack(J)V"))
    private void fabrolia$unpackOnTaggedClock(LevelChunkTicks<?> container, long currentTick,
                                              Operation<Void> original) {
        if (!(this.level instanceof ServerLevel sl)) {
            original.call(container, currentTick);
            return;
        }
        LevelTicksIslandAccess<?> lane = (LevelTicksIslandAccess<?>)
                (container == this.blockTicks ? sl.getBlockTicks() : sl.getFluidTicks());
        long chunkKey = ((ChunkAccess) (Object) this).getPos().pack();
        lane.fabrolia$tickStripes().lock(chunkKey);
        try {
            original.call(container, TickDomains.unpackBasis(sl, container, currentTick));
        } finally {
            lane.fabrolia$tickStripes().unlock(chunkKey);
        }
    }

    /** Defers light updates to between island ticks, matching vanilla ({@link OwedLight}). */
    @WrapOperation(method = "setBlockState", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;checkBlock(Lnet/minecraft/core/BlockPos;)V"))
    private void fabrolia$checkLightAfterTheTick(LevelLightEngine engine, BlockPos pos, Operation<Void> original) {
        if (!OwedLight.checkLater(this.level, pos)) {
            original.call(engine, pos);
            OwedLight.submitted(this.level, pos);
        }
    }

    @WrapOperation(method = "setBlockState", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;"
                    + "updateSectionStatus(Lnet/minecraft/core/BlockPos;Z)V"))
    private void fabrolia$noteSectionAfterTheTick(LevelLightEngine engine, BlockPos pos, boolean empty,
                                                  Operation<Void> original) {
        if (!OwedLight.sectionLater(this.level, pos, empty)) {
            original.call(engine, pos, empty);
            OwedLight.submitted(this.level, pos);
        }
    }

    /** Not in sendBlockUpdated: a piston moves its blocks without it. */
    @Inject(method = "setBlockState", at = @At("TAIL"))
    private void fabrolia$petFloorMayChange(BlockPos pos, BlockState state, int flags, CallbackInfoReturnable<BlockState> cir) {
        if (this.level instanceof ServerLevel serverLevel) RegionScheduler.petFloorMayChange(serverLevel, pos);
    }

    @WrapMethod(method = "postProcessGeneration")
    private void fabrolia$postProcessWithTheIsland(ServerLevel level, Operation<Void> original) {
        ChunkPostProcessing.run(level, (LevelChunk) (Object) this, () -> original.call(level));
    }

    @ModifyArg(method = "postProcessGeneration", index = 2, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;setBlock(Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;I)Z"))
    private int fabrolia$sendLatePostProcessing(int flags) {
        return ChunkPostProcessing.updateFlags(flags);
    }

    @Override
    public long fabrolia$regionKey(int shift) {
        if (fabrolia$regionShift != shift) {
            ChunkPos p = ((ChunkAccess) (Object) this).getPos();
            long rx = (p.x() >> shift);
            long rz = (p.z() >> shift);
            fabrolia$regionKey = (rx & 0xFFFFFFFFL) | ((rz & 0xFFFFFFFFL) << 32);
            fabrolia$regionShift = shift;
        }
        return fabrolia$regionKey;
    }

    /** Gates newly ticking chunks so block entities start on the same tick phase vanilla would observe. */
    @com.llamalad7.mixinextras.injector.ModifyReturnValue(method = "isTicking(Lnet/minecraft/core/BlockPos;)Z",
            at = @At("RETURN"))
    private boolean fabrolia$tickFromVanillaPhase(boolean ticking, BlockPos pos) {
        if (!ticking || !(this.level instanceof ServerLevel serverLevel)) return ticking;
        return com.axalotl.fabrolia.common.regions.NewlyTickingChunks.ticksAt(serverLevel, ChunkPos.pack(pos));
    }
}

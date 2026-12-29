package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaRandomStriping;
import com.axalotl.fabrolia.common.regions.BlockEntityTickerAccess;
import com.axalotl.fabrolia.common.regions.CrossRegionGuard;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.FreshBlockEntities;
import com.axalotl.fabrolia.common.regions.IslandBlockEntityTicks;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.CrowdRandom;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.RegionAccessDetector;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.RemoteLinks;
import com.axalotl.fabrolia.common.utils.ContainerQueryOwners;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.List;

@Mixin(value = Level.class, priority = 1500)
public abstract class LevelMixin implements LevelAccessor, AutoCloseable,
        BlockEntityTickerAccess, ContainerQueryOwners.Access {

    @Unique
    private static final Object fabrolia$lock = new Object();

    @Unique
    private final ContainerQueryOwners fabrolia$containerReads = new ContainerQueryOwners();

    @Override
    public ContainerQueryOwners fabrolia$containerQueryOwners() {
        return fabrolia$containerReads;
    }

    @Unique
    private final Object fabrolia$blockEntityTickerLock = new Object();

    @Override
    public Object fabrolia$blockEntityTickerLock() {
        return fabrolia$blockEntityTickerLock;
    }

    @Shadow
    @Final
    private Thread thread;

    @Shadow @Final protected RandomSource random;

    @Inject(method = "<init>*", at = @At("RETURN"))
    private void fabrolia$initializeSharedWorldRandom(CallbackInfo ci) {
        // ServerLevel fields are not initialized yet; inspect only its JVM type and Level.random.
        if ((Object) this instanceof ServerLevel
                && random instanceof FabroliaRandomStriping.SharedWorldSource shared) {
            shared.fabrolia$markSharedWorldRandom();
        }
    }

    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("HEAD"), cancellable = true)
    private void fabrolia$regionAccessProbe(BlockPos pos, BlockState state, int flags, int recursionLeft,
                                            CallbackInfoReturnable<Boolean> cir) {
        if (CrowdRandom.ENABLED) MobTurn.gate("block");
        if (RegionAccessDetector.onBlockWrite((Level) (Object) this, pos)) {
            BlockPos target = pos.immutable();
            boolean[] later = new boolean[1];
            boolean placed = IslandMainCall.call("a block write outside its island",
                    () -> ((Level) (Object) this).setBlock(target, state, flags, recursionLeft), () -> {
                        later[0] = true;
                        return true;
                    });
            CrossRegionGuard.LAST_SETBLOCK_DEFERRED.set(later[0]);
            cir.setReturnValue(placed);
            return;
        }
        // Defer cross-region worker writes to main so they replay after the barrier without racing concurrent regions.
        RegionizedServer rs = CrossRegionGuard.crossRegionTargetOrNull((Level) (Object) this, pos);
        CrossRegionGuard.LAST_SETBLOCK_DEFERRED.set(rs != null);
        if (rs != null) {
            BlockPos target = pos.immutable();
            rs.deferCrossRegion(() -> ((Level) (Object) this).setBlock(target, state, flags, recursionLeft), target);
            cir.setReturnValue(true);
        }
    }

    @Redirect(method = "getBlockEntity", at = @At(value = "INVOKE", target = "Ljava/lang/Thread;currentThread()Ljava/lang/Thread;"))
    private Thread overwriteCurrentThread() {
        return this.thread;
    }

    /** Every block entity reports its changes here, including remote mod writes. */
    @Inject(method = "blockEntityChanged", at = @At("HEAD"))
    private void fabrolia$noticeRemoteStorage(BlockPos pos, CallbackInfo ci) {
        RemoteLinks.onBlockEntityWrite((Level) (Object) this, pos);
        ForeignMainWork.changesBlockEntity((Level) (Object) this, pos);
    }

    @Unique
    private final Object fabrolia$subTickLock = new Object();

    /** Serializes subTickCount increments so parallel schedulers never emit duplicate subTickOrder ties. */
    @WrapMethod(method = "nextSubTickCount")
    private long fabrolia$atomicSubTick(Operation<Long> original) {
        if (CrowdRandom.ENABLED) MobTurn.gate("schedule");
        synchronized (fabrolia$subTickLock) {
            return original.call();
        }
    }

    /**
     * Resolves comparator neighbor probes via ready chunks on region workers so chunk-edge conductor
     * checks cannot trigger blocking chunk loads while holding an island claim or race unloads.
     */
    @WrapOperation(
            method = "updateNeighbourForOutputSignal",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;"
                            + "getBlockState(Lnet/minecraft/core/BlockPos;)"
                            + "Lnet/minecraft/world/level/block/state/BlockState;"),
            require = 2,
            allow = 2)
    private BlockState fabrolia$readLoadedComparatorNeighbor(
            Level instance, BlockPos pos, Operation<BlockState> original) {
        if (Thread.currentThread() instanceof RegionWorkerThread
                && instance instanceof ServerLevel serverLevel) {
            LevelChunk chunk = serverLevel.getChunkSource().getChunkNow(
                    SectionPos.blockToSectionCoord(pos.getX()),
                    SectionPos.blockToSectionCoord(pos.getZ()));
            return chunk == null
                    ? Blocks.AIR.defaultBlockState()
                    : chunk.getBlockState(pos);
        }
        return original.call(instance, pos);
    }

    @WrapMethod(method = "explode(Lnet/minecraft/world/entity/Entity;DDDFZLnet/minecraft/world/level/Level$ExplosionInteraction;)V")
    private void explode(Entity source, double x, double y, double z, float r, boolean fire, Level.ExplosionInteraction blockInteraction, Operation<Void> original) {
        synchronized (FabroliaLocks.tickLockOr(fabrolia$lock)) {
            original.call(source, x, y, z, r, fire, blockInteraction);
        }
    }

    @WrapMethod(method = "explode(Lnet/minecraft/world/entity/Entity;DDDFLnet/minecraft/world/level/Level$ExplosionInteraction;)V")
    private void explode(Entity source, double x, double y, double z, float r, Level.ExplosionInteraction blockInteraction, Operation<Void> original) {
        synchronized (FabroliaLocks.tickLockOr(fabrolia$lock)) {
            original.call(source, x, y, z, r, blockInteraction);
        }
    }

    @WrapMethod(method = "explode(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/damagesource/DamageSource;Lnet/minecraft/world/level/ExplosionDamageCalculator;DDDFZLnet/minecraft/world/level/Level$ExplosionInteraction;)V")
    private void explode(Entity source, DamageSource damageSource, ExplosionDamageCalculator damageCalculator, double x, double y, double z, float r, boolean fire, Level.ExplosionInteraction interactionType, Operation<Void> original) {
        synchronized (FabroliaLocks.tickLockOr(fabrolia$lock)) {
            original.call(source, damageSource, damageCalculator, x, y, z, r, fire, interactionType);
        }
    }

    /**
     * Guards concurrent {@code blockEntityTickers} additions under the level-local ticker lock
     * (shared with pending-list flush and index publication) while keeping vanilla ArrayList iteration.
     */
    @WrapMethod(method = "addBlockEntityTicker")
    private void fabrolia$syncAddBlockEntityTicker(TickingBlockEntity ticker, Operation<Void> original) {
        IslandBlockEntityTicks.registerTicker((Level) (Object) this, ticker, () -> original.call(ticker));
    }

    /**
     * Moves pending-list clear into the addAll transaction so concurrent registrations are not erased.
     * Sliced from {@code pendingBlockEntityTickers} to skip NeoForge's earlier {@code freshBlockEntities} List calls.
     */
    @WrapOperation(method = "tickBlockEntities", at = @At(value = "INVOKE",
            target = "Ljava/util/List;addAll(Ljava/util/Collection;)Z"),
            slice = @Slice(from = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
                    target = "Lnet/minecraft/world/level/Level;pendingBlockEntityTickers:Ljava/util/List;")),
            require = 1, allow = 1)
    private boolean fabrolia$flushPendingTickers(List<?> tickers, Collection<?> pending, Operation<Boolean> original) {
        return IslandBlockEntityTicks.flushPendingTickers((Level) (Object) this);
    }

    @WrapOperation(method = "tickBlockEntities", at = @At(value = "INVOKE",
            target = "Ljava/util/List;clear()V"),
            slice = @Slice(from = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
                    target = "Lnet/minecraft/world/level/Level;pendingBlockEntityTickers:Ljava/util/List;")),
            require = 1, allow = 1)
    private void fabrolia$pendingTickersAlreadyCleared(List<?> pending, Operation<Void> original) {
        // Cleared atomically with addAll above, not again after releasing the gate.
    }

    /** Runs island-partitioned block-entity ticks when active, otherwise falls back to vanilla's flat list. */
    @WrapMethod(method = "tickBlockEntities")
    private void fabrolia$regionizedTickBlockEntities(Operation<Void> original) {
        // Run NeoForge/Balm onLoad for fresh block entities Main owns at the head of this phase.
        FreshBlockEntities.drainMain((Level) (Object) this);
        // Mark Main's block-entity slot so later input changes take effect on the next tick.
        if ((Object) this instanceof ServerLevel serverLevel) {
            com.axalotl.fabrolia.common.regions.NewlyTickingChunks.atMainSlot(serverLevel);
        }
        if (!IslandBlockEntityTicks.tickPartitioned((Level) (Object) this)) {
            Level level = (Level) (Object) this;
            // Vanilla owns the authoritative list; retire its derived index after native removals finish.
            IslandBlockEntityTicks.setTickingBlockEntities(level, true);
            try {
                original.call();
            } finally {
                IslandBlockEntityTicks.setTickingBlockEntities(level, false);
            }
            IslandBlockEntityTicks.maintainIndexOnly(level);
        }
    }
}

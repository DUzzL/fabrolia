package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Makes Lithium's loaded-block-entity lookup answer on the threads that own the
 * block in Fabrolia: the authenticated autonomous island owner turn of an A5 player,
 * and a region worker.
 *
 * <p>Lithium merges the target into {@link Level}:
 * <ul>
 *   <li>{@code lithium$getLoadedExistingBlockEntity}, which reads
 *       {@code Level.thread} directly after calling
 *       {@link Thread#currentThread()} and answers {@code null} on every other
 *       thread.</li>
 * </ul>
 * A5 publishes its exact player/island turn scope; there the thread probe is
 * substituted and the later {@code getChunk} call uses Fabrolia's normal off-main
 * chunk bridge. Netty threads, the tick pool and disabled paths receive Lithium's
 * original value; this hook grants no general physical-main authority.
 *
 * <p>A region worker outside an A5 turn gets the same answer from a loaded-only,
 * non-blocking read ({@code getChunkNow}), see
 * {@link #fabrolia$loadedBlockEntityOnRegionWorker}.
 *
 * <p>This class targets Lithium-merged members and is therefore cancelled by
 * {@code MixinCanceller} when Lithium is absent. Mixin merges all ordinary
 * methods in its MAIN pass before preparing injectors, but forbids a
 * lower-priority injector from modifying a method contributed by a
 * higher-priority mixin. The priority therefore must remain above Lithium's
 * provider (currently the default {@code 1000}). With Lithium present the
 * {@code require = 1} pin deliberately fails startup if a supported Lithium
 * update changes the bytecode seam.
 */
@Mixin(value = Level.class, priority = 2000)
public abstract class FabroliaLithiumLevelActorThreadMixin {

    @Shadow
    @Final
    private Thread thread;

    @ModifyExpressionValue(
            method = "lithium$getLoadedExistingBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/lang/Thread;currentThread()Ljava/lang/Thread;",
                    ordinal = 0),
            require = 1,
            allow = 1,
            remap = false)
    private Thread fabrolia$logicalLoadedBlockEntityThread(Thread original) {
        return AsyncIslandPlayerTicks.inOwnerTurn()
                ? this.thread
                : original;
    }

    /**
     * Lithium's lookup on a region worker (hopper-fed composters consumed every item
     * and produced no bone meal with Lithium; reported 2026-11-14).
     *
     * <p>Lithium's hopper caches the container it inserts into or extracts from. A
     * composter's container belongs to one block state (its level), so Lithium drops
     * that cache when the composter changes: the shape update, {@code neighborChanged}
     * and {@code onPlace} hooks of {@code HopperBlock} look the hopper up through
     * {@code lithium$getLoadedExistingBlockEntity} and invalidate its cache. Lithium
     * answers {@code null} off the server thread, so on a region worker, where an
     * island's block entities and block updates run, the cache was never dropped: the
     * upper hopper kept inserting into the container of the empty composter (every
     * item set the level to 1 again) and the lower hopper kept the empty composter's
     * container (no bone meal). The same lookup serves Lithium's comparator tracking
     * and its update-suppression hopper refresh.
     *
     * <p>The worker running a block update owns the updated block, exactly as for
     * vanilla's {@code Level.getBlockEntity}, whose thread check {@code LevelMixin}
     * removes; Lithium's callers look at most two blocks further. The read is
     * loaded-only like Lithium's: {@code getChunkNow} never parks the worker on Main
     * while it holds its island claim, which {@code getChunk(FULL, false)} can on a
     * miss ({@code LevelMixin.fabrolia$readLoadedComparatorNeighbor} is the same
     * choice). An A5 owner turn keeps the path above.
     */
    @WrapMethod(
            method = "lithium$getLoadedExistingBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;",
            require = 1,
            allow = 1,
            remap = false)
    private BlockEntity fabrolia$loadedBlockEntityOnRegionWorker(BlockPos pos, Operation<BlockEntity> original) {
        if (Thread.currentThread() instanceof RegionWorkerThread
                && !AsyncIslandPlayerTicks.inOwnerTurn()
                && (Object) this instanceof ServerLevel level) {
            if (level.isOutsideBuildHeight(pos)) {
                return null;
            }
            LevelChunk chunk = level.getChunkSource().getChunkNow(
                    SectionPos.blockToSectionCoord(pos.getX()),
                    SectionPos.blockToSectionCoord(pos.getZ()));
            return chunk == null ? null : chunk.getBlockEntity(pos);
        }
        return original.call(pos);
    }
}

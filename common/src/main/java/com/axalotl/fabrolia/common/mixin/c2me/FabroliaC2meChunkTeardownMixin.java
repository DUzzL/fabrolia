package com.axalotl.fabrolia.common.mixin.c2me;

import com.axalotl.fabrolia.common.regions.AfterIslandTick;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.LevelAccess;
import com.axalotl.fabrolia.common.regions.OwedLight;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Before C2ME saves an unloaded chunk and takes it apart it waits for the light engine. Here it first waits for the
 * tick that the chunk's island is in ({@link AfterIslandTick}): the engine hears of that tick's changes only at its end
 * ({@link OwedLight}). C2ME looks afterwards whether somebody wants the chunk again.
 */
@Mixin(targets = "com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk", remap = false)
public abstract class FabroliaC2meChunkTeardownMixin {

    @WrapOperation(
            method = "syncWithLightEngine",
            at = {
                    @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ThreadedLevelLightEngine;"
                            + "waitForPendingTasks(II)Ljava/util/concurrent/CompletableFuture;"),
                    @At(value = "INVOKE", target = "Lcom/ishland/c2me/rewrites/chunksystem/common/LightWork;"
                            + "barrier(Lnet/minecraft/server/level/ThreadedLevelLightEngine;II)"
                            + "Ljava/util/concurrent/CompletableFuture;")
            },
            require = 1, allow = 1)
    private CompletableFuture<?> fabrolia$afterTheIslandTick(ThreadedLevelLightEngine lightEngine, int chunkX,
                                                             int chunkZ, Operation<CompletableFuture<?>> original) {
        ServerLevel level = ((LevelAccess) lightEngine.chunkMap).fabrolia$level();
        long chunkKey = ChunkPos.pack(chunkX, chunkZ);
        Supplier<CompletableFuture<?>> light = () -> {
            OwedLight.tellOfChunk(level, chunkKey);
            return original.call(lightEngine, chunkX, chunkZ);
        };
        CompletableFuture<Void> tick = AfterIslandTick.at(level, chunkKey);
        return tick == null ? light.get() : tick.thenCompose(over -> light.get().thenApply(lit -> null));
    }

    /** FlowSched chains the downgrade directly from this onComplete. On contention, take C2ME's
     *  cancellation path instead: the holder stays loaded and FlowSched rechecks its tickets. */
    @WrapOperation(method = "lambda$preDowngradeFromThis$1",
            at = @At(value = "INVOKE", target = "Lio/reactivex/rxjava3/core/CompletableObserver;onComplete()V"),
            require = 1, allow = 1)
    private void fabrolia$ownTeardown(@Coerce Object observer, Operation<Void> original,
                                      @Coerce Object context, @Coerce Object cancellable) {
        try {
            ServerLevel level = ((LevelAccess) Access.MAP.invoke(context)).fabrolia$level();
            ChunkPos pos = (ChunkPos) Access.KEY.invoke(context);
            if (!AfterIslandTick.tryTeardown(level, pos.pack(), () -> original.call(observer), failure -> {
                try {
                    Access.ERROR.invoke(observer, failure);
                } catch (Throwable notification) {
                    FailStops.<RuntimeException>rethrow(notification);
                }
            })) {
                Access.CANCEL.invoke(cancellable);
                Access.ERROR.invoke(observer, new CancellationException());
            }
        } catch (Throwable failure) {
            IslandCommands.publishAndPropagate(failure);
        }
    }

    private static final class Access {
        static final MethodHandle MAP, KEY, CANCEL, ERROR;

        static {
            try {
                var lookup = MethodHandles.publicLookup();
                var context = Class.forName("com.ishland.c2me.rewrites.chunksystem.common.ChunkLoadingContext");
                var holder = context.getMethod("holder");
                MAP = lookup.unreflect(context.getMethod("tacs"));
                KEY = MethodHandles.filterReturnValue(lookup.unreflect(holder),
                        lookup.unreflect(holder.getReturnType().getMethod("getKey")));
                CANCEL = lookup.unreflect(Class.forName("com.ishland.flowsched.scheduler.Cancellable").getMethod("cancel"));
                ERROR = lookup.unreflect(Class.forName("io.reactivex.rxjava3.core.CompletableObserver")
                        .getMethod("onError", Throwable.class));
            } catch (ReflectiveOperationException changed) {
                throw new ExceptionInInitializerError(changed);
            }
        }
    }
}

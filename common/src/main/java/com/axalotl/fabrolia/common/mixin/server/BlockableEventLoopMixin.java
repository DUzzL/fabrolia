package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.IslandServerTasks;
import com.axalotl.fabrolia.common.regions.ModMobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * A mod that gives the server a task inside an island's tick and waits for it gets vanilla's answer: the
 * task runs inside the call ({@link IslandServerTasks}). Other event loops are not affected.
 */
@Mixin(BlockableEventLoop.class)
public abstract class BlockableEventLoopMixin {

    @WrapMethod(method = "executeBlocking(Ljava/lang/Runnable;)V")
    private void fabrolia$executeBlocking(Runnable task, Operation<Void> original) {
        if (IslandServerTasks.runHere(this)) {
            IslandServerTasks.run(task);
        } else {
            original.call(task);
        }
    }

    @WrapMethod(method = "submit(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;")
    private <V> CompletableFuture<V> fabrolia$submitSupplier(Supplier<V> task, Operation<CompletableFuture<V>> original) {
        return IslandServerTasks.runHere(this)
                ? CompletableFuture.completedFuture(IslandServerTasks.call(task)) : original.call(task);
    }

    @WrapMethod(method = "submit(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;")
    private CompletableFuture<Void> fabrolia$submitRunnable(Runnable task, Operation<CompletableFuture<Void>> original) {
        if (!IslandServerTasks.runHere(this)) {
            return original.call(task);
        }
        IslandServerTasks.run(task);
        return CompletableFuture.completedFuture(null);
    }

    /** An opaque caller can join its own future after execute, not just a CompletableFuture continuation. */
    @WrapMethod(method = "execute(Ljava/lang/Runnable;)V")
    private void fabrolia$execute(Runnable task, Operation<Void> original) {
        if ((ModMobTurn.cooperative() || IslandServerTasks.isAwaited(task)) && IslandServerTasks.runHere(this)) {
            IslandServerTasks.run(task);
        } else {
            original.call(task);
        }
    }
}

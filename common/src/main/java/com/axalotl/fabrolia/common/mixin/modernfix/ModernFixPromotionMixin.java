package com.axalotl.fabrolia.common.mixin.modernfix;

import com.axalotl.fabrolia.common.regions.ChunkPromotionScope;
import com.bawnorton.mixinsquared.TargetHandler;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;

/** Keep ModernFix's scheduler and reentrant reads, not its pre-postload publication to all threads. */
@Mixin(value = ChunkStatusTasks.class, priority = 2000)
abstract class ModernFixPromotionMixin {
    @WrapMethod(method = "lambda$full$0", require = 1, allow = 1)
    private static ChunkAccess fabrolia$promote(ChunkAccess input, WorldGenContext context,
                                                GenerationChunkHolder holder, Operation<ChunkAccess> original) {
        try (var scope = new ChunkPromotionScope(context.level(), input.getPos().pack())) {
            return original.call(input, context, holder);
        }
    }

    // Optional: ModernFix itself disables this handler with C2ME, or by configuration.
    @Dynamic("ModernFix 5.27 chunk_deadlock: early completion immediately before runPostLoad")
    @TargetHandler(mixin = "org.embeddedt.modernfix.common.mixin.bugfix.chunk_deadlock.ChunkMapLoadMixin",
            name = "completeSurrogateFuture", prefix = "handler")
    @WrapOperation(method = "@MixinSquared:Handler", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;complete(Ljava/lang/Object;)Z"),
            remap = false, require = 0, expect = 0, allow = 1)
    private static boolean fabrolia$keepPrivate(CompletableFuture<?> future, Object value,
                                                Operation<Boolean> original) {
        // The handler ignores the boolean. Its outer whenComplete still publishes
        // the true result (including a failed load) after the supplier returns.
        ChunkPromotionScope.exposeToOwner((LevelChunk) value);
        return false;
    }
}

package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.WorkerChunkRegistration;
import com.bawnorton.mixinsquared.TargetHandler;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Only ModernFix's early FULL publication needs a second check on holder hits. */
@Mixin(value = ServerChunkCache.class, priority = 2000)
public abstract class ModernFixHolderMixin {
    @Dynamic("Holder probes added by ServerChunkCacheMixin")
    @ModifyReturnValue(method = {"fabrolia$extractReady", "fabrolia$extractCompleted"},
            at = @At("RETURN"), require = 7, remap = false)
    private static @Nullable ChunkAccess fabrolia$checkHolder(@Nullable ChunkAccess chunk,
                                                             ChunkHolder holder, ChunkStatus status) {
        return WorkerChunkRegistration.registered(chunk, status);
    }

    @Dynamic("Off-thread getChunkNow handler added by ServerChunkCacheMixin")
    @TargetHandler(mixin = "com.axalotl.fabrolia.common.mixin.server.ServerChunkCacheMixin",
            name = "fabrolia$getChunkNow", prefix = "handler")
    @ModifyArg(method = "@MixinSquared:Handler", at = @At(value = "INVOKE",
            target = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;setReturnValue(Ljava/lang/Object;)V"),
            index = 0, require = 4, remap = false)
    private @Nullable Object fabrolia$checkImmediateHolder(@Nullable Object chunk) {
        return WorkerChunkRegistration.registered((ChunkAccess) chunk, ChunkStatus.FULL);
    }
}

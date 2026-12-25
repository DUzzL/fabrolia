package com.axalotl.fabrolia.common.mixin.c2me;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Replaces C2ME's {@code fixes.worldgen.threading_issues...MixinServerWorld} (cancelled by
 * {@code MixinCanceller}), invoking {@link ServerChunkCache#hasEntityWithId(int)} only on the
 * physical {@code Level.thread}. Both this wrapper and its accessor are cancelled without C2ME.
 */
@Mixin(ServerLevel.class)
public abstract class FabroliaC2meServerLevelActorThreadMixin {

    @WrapOperation(
            method = "getNextEntityId()I",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerChunkCache;hasEntityWithId(I)Z"),
            require = 1,
            allow = 1)
    private boolean fabrolia$c2meActorAwareEntityIdCollisionCheck(
            ServerChunkCache chunkSource, int entityId, Operation<Boolean> original) {
        Thread physical = ((FabroliaC2meLevelThreadAccessor) (Object) this)
                .fabrolia$getPhysicalLevelThread();
        if (Thread.currentThread() != physical) {
            return false;
        }
        return original.call(chunkSource, entityId);
    }
}

package com.axalotl.fabrolia.compat.client;

import com.axalotl.fabrolia.compat.smoke.SingleplayerSmoke;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ServerChunkCache.class)
public abstract class MainChunkSimulationMixin {
    @Unique private static final int FABROLIA_COMPAT_MAX_DEFERRED_PLAYER_TICKS = 200;
    @Unique private int fabroliaCompat$deferredPlayerTicks;

    @WrapWithCondition(method = "tickChunks()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V"),
            require = 1, allow = 1)
    private boolean fabroliaCompat$allowMainSimulation(ServerChunkCache cache, ProfilerFiller profiler) {
        var level = (ServerLevel) cache.getLevel();
        if (!SingleplayerSmoke.waitingForIslandSpawn(level)) {
            return true;
        }
        // Defer simulation even before login, but leave ticket, visibility and broadcast work live.
        // Main keeps ticking: an island may need Main to make the player's chunks spawnable.
        if (!level.players().isEmpty() && ++fabroliaCompat$deferredPlayerTicks >= FABROLIA_COMPAT_MAX_DEFERRED_PLAYER_TICKS) {
            throw new IllegalStateException("No island spawn completed while Main's chunk simulation was deferred");
        }
        return false;
    }
}

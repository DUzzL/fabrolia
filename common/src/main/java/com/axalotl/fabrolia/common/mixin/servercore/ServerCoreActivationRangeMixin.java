package com.axalotl.fabrolia.common.mixin.servercore;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.utils.SpawnFutureTaker;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** ServerCore's optional 20-tick scan writes activation state on entities owned by island workers. */
@Pseudo
@Mixin(targets = "me.wesley1808.servercore.common.activation_range.ActivationRange", remap = false)
abstract class ServerCoreActivationRangeMixin {
    @Shadow(remap = false)
    private static void activateEntities(ServerLevel level, int tick) { throw new AssertionError(); }

    @ModifyExpressionValue(method = "activateEntities(Lnet/minecraft/server/level/ServerLevel;I)V",
            at = @At(value = "INVOKE", target = "Lme/wesley1808/servercore/common/config/data/"
                    + "activation_range/ActivationRangeConfig;enabled()Z"),
            remap = false, require = 1, allow = 1)
    private static boolean fabrolia$activateExclusively(boolean enabled, ServerLevel level, int tick) {
        if (!enabled || FabroliaConfig.disabled) return enabled;
        if (!FabroliaConfig.enableRegionThreading || !RegionScheduler.isActive()) {
            // With regions off, a spawn can still be in flight just before EntityTickList.forEach.
            var pending = ((SpawnFutureTaker) level.getChunkSource()).fabrolia$takeSpawnFuture();
            if (pending != null) ParallelProcessor.pumpUntilDone(pending);
            return true;
        }
        var runtime = RegionScheduler.forLevel(level);
        if (runtime == null || !runtime.asyncActive || runtime.currentThreadHoldsAllClaims()
                || IslandCommands.fenceWindowHeld()) return true;
        // Re-enter the actual ServerCore scan under ownership, then skip only the outer
        // scan. Never hold a fence across the entity dispatch that follows it.
        AsyncIslandPlayerTicks.runFencedMainMutation("ServerCore activation range",
                () -> activateEntities(level, tick));
        return false;
    }
}

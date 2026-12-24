package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.util.debug.ServerDebugSubscribers;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(LevelDebugSynchronizers.class)
abstract class CrowdDebugGateMixin implements CrowdPhase.DebugAccess {
    @Shadow @Final private ServerLevel level;
    @Unique private volatile boolean fabrolia$crowdDebugActive;

    @Override
    public boolean fabrolia$crowdDebugActive() {
        return fabrolia$crowdDebugActive;
    }

    @WrapMethod(method = "tick")
    private void fabrolia$publishDebugGate(ServerDebugSubscribers subscribers, Operation<Void> original) {
        boolean enabled = !subscribers.enabledSubscriptions().isEmpty();
        if (!enabled || fabrolia$crowdDebugActive) {
            original.call(subscribers);
            if (!enabled) fabrolia$crowdDebugActive = false;
            return;
        }

        // Close admission before publishing debug registries to an already-running island.
        fabrolia$crowdDebugActive = true;
        var runtime = RegionScheduler.forLevel(level);
        boolean held = runtime != null && runtime.quiesceAllIslands();
        Throwable failure = null;
        try {
            original.call(subscribers);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        } finally {
            if (held) failure = runtime.releaseAllIslands(failure);
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }
}

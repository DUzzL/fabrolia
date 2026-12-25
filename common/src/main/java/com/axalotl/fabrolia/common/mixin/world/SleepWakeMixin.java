package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;

/** Quiesce islands around sleep-skip wake so MAIN does not race with island ticks mutating sleeping players. */
@Mixin(value = ServerLevel.class, priority = 1400)
public abstract class SleepWakeMixin {

    @WrapMethod(method = "wakeUpAllPlayers")
    private void fabrolia$ownerSafeWake(Operation<Void> original) {
        ServerLevel self = (ServerLevel) (Object) this;
        RegionizedServer rs = RegionScheduler.forLevel(self);
        if (rs != null && rs.asyncActive) {
            boolean took = rs.quiesceAllIslands();
            Throwable failure = null;
            try {
                RegionScheduler.runSuccessBodyIfHealthy(original::call);
            } catch (Throwable primary) {
                failure = RegionScheduler.publishFatalAndSelectWinner(primary);
            }
            if (took) failure = rs.releaseAllIslands(failure);
            if (failure == null) {
                try {
                    RegionScheduler.commitSuccessIfHealthy(() -> {});
                } catch (Throwable peerFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
                }
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
        } else {
            RegionScheduler.runSuccessBodyIfHealthy(original::call);
        }
    }
}

package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.LandingGate;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Write landing fence clock for level-wide quiesces (feature off: not applied). Topology/coupling
 * rebuilds and saves hold all islands of a level without opening an {@code IslandCommands} global
 * fence frame; count their duration on {@link LandingGate}'s fence clock so W1/W4 budgets do not
 * charge islands while the level is quiesced.
 */
@Mixin(value = RegionizedServer.class, remap = false)
abstract class RegionizedServerLandingMixin {
    @Unique
    private boolean fabrolia$landingQuiesceNotified;

    @Inject(method = "quiesceAllIslandsInner", require = 1, allow = 1,
            at = @At(value = "INVOKE",
                    target = "Lcom/axalotl/fabrolia/common/regions/RegionizedServer;publishAllIslandClaimIntents(Ljava/util/Collection;)Lcom/axalotl/fabrolia/common/regions/RegionizedServer$AllIslandClaimIntents;"))
    private void fabrolia$levelQuiesceBegins(CallbackInfoReturnable<Boolean> cir) {
        if (!fabrolia$landingQuiesceNotified) {
            fabrolia$landingQuiesceNotified = true;
            LandingGate.levelQuiesceBegins();
        }
    }

    @Inject(method = "releaseAllIslands(Ljava/lang/Throwable;)Ljava/lang/Throwable;",
            require = 1, allow = 1, at = @At("RETURN"))
    private void fabrolia$levelQuiesceEnds(CallbackInfoReturnable<Throwable> cir) {
        if (fabrolia$landingQuiesceNotified) {
            fabrolia$landingQuiesceNotified = false;
            LandingGate.levelQuiesceEnds();
        }
    }
}

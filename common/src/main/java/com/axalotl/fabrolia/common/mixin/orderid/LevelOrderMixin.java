package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.LandingGate;
import com.axalotl.fabrolia.common.regions.OrderIds;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
abstract class LevelOrderMixin implements OrderIds.LevelAccess {
    @Unique private OrderIds.LevelState fabrolia$levelOrder;

    @Override
    public OrderIds.LevelState fabrolia$levelOrder() {
        return fabrolia$levelOrder;
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$registerOrderLevel(CallbackInfo ci) {
        fabrolia$levelOrder = OrderIds.registerLevel((ServerLevel) (Object) this);
    }

    // Vanilla has applied sleep/weather and advanced game time by the tickPending phase.
    @Inject(method = "tick", at = @At(value = "CONSTANT", args = "stringValue=tickPending"),
            require = 1, allow = 1)
    private void fabrolia$publishDetectorEpoch(CallbackInfo ci) {
        OrderIds.publishDetector((ServerLevel) (Object) this);
        LandingGate.levelPublished((ServerLevel) (Object) this);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void fabrolia$closeOrderLevel(CallbackInfo ci) {
        OrderIds.closeLevel((ServerLevel) (Object) this);
    }
}

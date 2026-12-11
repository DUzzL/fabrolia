package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.LandingGate;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.axalotl.fabrolia.common.regions.OrderIdServerAccess;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
abstract class ServerOrderMixin implements OrderIdServerAccess {
    @Unique private final OrderIds fabrolia$orderIds = new OrderIds();

    @Override
    public OrderIds fabrolia$orderIds() {
        return fabrolia$orderIds;
    }

    // runServer advanced nextTickTimeNanos with this period just before; queued packets run
    // next and may change the rate (/tick rate from a player) before the frame begins.
    @Inject(method = "processPacketsAndTick", at = @At("HEAD"))
    private void fabrolia$captureTickRate(boolean sprinting, CallbackInfo ci) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        long nanosPerTick = server.tickRateManager().nanosecondsPerTick();
        fabrolia$orderIds.captureTickRate(nanosPerTick);
        LandingGate.beginFrame(server, nanosPerTick);
    }

    @Inject(method = "processPacketsAndTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;tickServer(Ljava/util/function/BooleanSupplier;)V"))
    private void fabrolia$beginOrderFrame(boolean sprinting, CallbackInfo ci) {
        fabrolia$orderIds.beginWallTick((MinecraftServer) (Object) this, sprinting);
    }

    @Inject(method = "processPacketsAndTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;tickServer(Ljava/util/function/BooleanSupplier;)V",
            shift = At.Shift.AFTER))
    private void fabrolia$finishOrderFrame(CallbackInfo ci) {
        fabrolia$orderIds.finishWallTick();
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void fabrolia$stopOrder(CallbackInfo ci) {
        fabrolia$orderIds.stop();
    }
}

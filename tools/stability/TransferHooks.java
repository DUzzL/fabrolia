package savecheck.mixin;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import savecheck.SaveTransfer;

public class TransferHooks {
    @Mixin(MinecraftServer.class)
    public static class Save {
        @Inject(method = "tickServer", at = @At("HEAD"))
        private void delayUnit(CallbackInfo ci) throws Exception {
            SaveTransfer.delayUnit((MinecraftServer) (Object) this);
        }

        @Inject(method = "saveEverything", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
                target = "Lnet/minecraft/server/players/PlayerList;saveAll()V"))
        private void releaseUnit(CallbackInfoReturnable<Boolean> ci) throws Exception {
            SaveTransfer.releaseUnit((MinecraftServer) (Object) this);
        }

        @Inject(method = "logTickMethodTime", at = @At("HEAD"))
        private void save(CallbackInfo ci) throws Exception {
            SaveTransfer.save((MinecraftServer) (Object) this);
        }
    }

    @Mixin(ServerPlayer.class)
    public static class Transfer {
        @Inject(method = "tick", at = @At("HEAD"))
        private void transfer(CallbackInfo ci) {
            SaveTransfer.transfer((ServerPlayer) (Object) this);
        }
    }
}

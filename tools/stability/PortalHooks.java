package portalcheck.mixin;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import portalcheck.PortalSave;

public class PortalHooks {
    @Mixin(MinecraftServer.class)
    public static class Save {
        @Inject(method = "tickServer", at = @At("HEAD"))
        private void arm(CallbackInfo ci) throws Exception {
            PortalSave.arm();
        }

        @Inject(method = "logTickMethodTime", at = @At("HEAD"))
        private void save(CallbackInfo ci) throws Exception {
            PortalSave.save((MinecraftServer) (Object) this);
        }
    }

    @Mixin(ServerPlayer.class)
    public static class Remove {
        @Inject(method = "tick", at = @At("HEAD"))
        private void remove(CallbackInfo ci) {
            PortalSave.remove((ServerPlayer) (Object) this);
        }
    }
}

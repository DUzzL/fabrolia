package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Keep the mod's own decisions, including inactiveTick and the precise passenger path. */
@Pseudo
@Mixin(targets = "me.wesley1808.servercore.common.activation_range.ActivationRange", remap = false)
abstract class ServerCoreActivationMixin {
    @Shadow private static boolean checkIfActive(Entity actor, int tick) { throw new AssertionError(); }
    @Shadow private static void activateEntities(ServerLevel level, int tick) { throw new AssertionError(); }

    @Inject(method = "<clinit>", at = @At("RETURN"))
    private static void fabrolia$range(CallbackInfo ci) {
        MobTurn.activation(ServerCoreActivationMixin::checkIfActive);
    }

    @Inject(method = "checkIfActive", at = @At("HEAD"), cancellable = true)
    private static void fabrolia$decision(Entity actor, int tick, CallbackInfoReturnable<Boolean> cir) {
        Boolean active = MobTurn.activationFor(actor);
        if (active != null) cir.setReturnValue(active);
    }

    // The enabled scan writes every nearby actor. Re-enter under the fence before inspecting the first player.
    @Inject(method = "activateEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;players()Ljava/util/List;"), cancellable = true)
    private static void fabrolia$activateTogether(ServerLevel level, int tick, CallbackInfo ci) {
        if (!IslandCommands.requiresMainFence() || IslandCommands.fenceWindowHeld()) return;
        if (!IslandCommands.quiesceAllExcept(null)) return;
        Throwable failure = null;
        try {
            activateEntities(level, tick);
        } catch (Throwable thrown) {
            failure = thrown;
        } finally {
            IslandCommands.releaseAllExceptAndPropagate(failure);
        }
        ci.cancel();
    }
}

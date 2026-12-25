package com.axalotl.fabrolia.common.mixin.timer;

import com.axalotl.fabrolia.common.regions.TimerClocks;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Timer clock fix ({@link TimerClocks}): a parrot leaves the shoulder at the next fall, hit or swim once
 * it sat there for 20 ticks. The stamp moves with the player at its first tick on an island. Before that tick,
 * on an island whose clock is behind, the parrot would stay until that clock passed the time it sat down.
 *
 * <p>A command such as {@code /damage} or {@code /gamemode spectator} asks on Main, in W, and does so before the
 * hit stamps anything: the stamps move to W first, or the parrot of an island behind W would leave at once.
 */
@Mixin(ServerPlayer.class)
public abstract class ShoulderParrotTimerClockMixin {

    @Inject(method = "removeEntitiesOnShoulder", at = @At("HEAD"))
    private void fabrolia$askOnCallersClock(CallbackInfo ci) {
        TimerClocks.ensureCurrent((TimerClocks.Stamped) this, ((ServerPlayer) (Object) this).level());
    }

    /** The first parrot to sit down after such a command still finds the stamps in W. */
    @Inject(method = "setEntityOnShoulder", at = @At("HEAD"))
    private void fabrolia$stampOnIslandClock(CompoundTag entityTag, CallbackInfoReturnable<Boolean> cir) {
        TimerClocks.ensureCurrent((TimerClocks.Stamped) this, ((ServerPlayer) (Object) this).level());
    }

    @ModifyExpressionValue(method = "removeEntitiesOnShoulder", at = @At(value = "FIELD",
            target = "Lnet/minecraft/server/level/ServerPlayer;timeEntitySatOnShoulder:J",
            opcode = Opcodes.GETFIELD))
    private long fabrolia$satDownUnderAnotherClock(long satDown) {
        return TimerClocks.shoulderStart(satDown, ((ServerPlayer) (Object) this).level().getGameTime());
    }
}

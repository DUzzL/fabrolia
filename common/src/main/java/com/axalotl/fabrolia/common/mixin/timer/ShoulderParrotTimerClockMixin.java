package com.axalotl.fabrolia.common.mixin.timer;

import com.axalotl.fabrolia.common.regions.TimerClocks;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.server.level.ServerPlayer;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Timer clock fix ({@link TimerClocks}): a parrot leaves the shoulder at the next fall, hit or swim once
 * it sat there for 20 ticks. The stamp moves with the player at its first tick on an island. Before that tick,
 * on an island whose clock is behind, the parrot would stay until that clock passed the time it sat down.
 */
@Mixin(ServerPlayer.class)
public abstract class ShoulderParrotTimerClockMixin {

    @ModifyExpressionValue(method = "removeEntitiesOnShoulder", at = @At(value = "FIELD",
            target = "Lnet/minecraft/server/level/ServerPlayer;timeEntitySatOnShoulder:J",
            opcode = Opcodes.GETFIELD))
    private long fabrolia$satDownUnderAnotherClock(long satDown) {
        return TimerClocks.shoulderStart(satDown, ((ServerPlayer) (Object) this).level().getGameTime());
    }
}

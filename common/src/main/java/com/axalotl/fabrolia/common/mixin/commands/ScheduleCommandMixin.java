package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.IslandClock;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.server.commands.ScheduleCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * {@code schedule} inside a routed island body (a command block or an escalated function line that executes on
 * Main for an island) counts from the tick of that island, as {@code time query gametime} answers there
 * ({@link TimeCommandMixin}). The timer queue runs on Main's clock: with an island that is a tick behind, the
 * delay counted from Main's tick and the function ran a tick late for that island. Outside a routed island body
 * the read is vanilla.
 */
@Mixin(ScheduleCommand.class)
public abstract class ScheduleCommandMixin {

    @ModifyExpressionValue(method = "schedule",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;getGameTime()J"),
            require = 1, allow = 1)
    private static long fabrolia$countFromTheIslandsTick(long wall, @Local(argsOnly = true) int delay) {
        return IslandClock.scheduleBase(wall, delay);
    }
}

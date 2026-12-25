package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.IslandClock;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.commands.TimeCommand;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Inside a routed island body on Main, {@code time query gametime} returns the routing island's
 * clock so consecutive executions of one block differ by one island tick (and {@code #tick}
 * functions see the tick before). Outside a routed body, reads vanilla ({@link ScheduleCommandMixin}
 * uses the same clock).
 */
@Mixin(TimeCommand.class)
public abstract class TimeCommandMixin {

    @WrapOperation(method = "queryGameTime",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;getGameTime()J"),
            require = 1, allow = 1)
    private static long fabrolia$routedOwnerGameTime(ServerLevel level, Operation<Long> original) {
        long owner = IslandClock.routedOwnerTime();
        return owner >= 0L ? owner : original.call(level);
    }
}

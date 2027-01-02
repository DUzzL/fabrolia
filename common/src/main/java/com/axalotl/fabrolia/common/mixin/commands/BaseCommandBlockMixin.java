package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.FunctionAnalyzer;
import com.axalotl.fabrolia.common.regions.IslandClock;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.storage.ValueInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Routes {@link BaseCommandBlock#performCommand} (command blocks and command-block minecarts):
 * in island context, proven-local commands run inline on the island owner thread and others run
 * once on fenced Main while the chain waits for the vanilla boolean result; on Main, vanilla
 * runs and {@code CommandsMixin} fences the nested dispatch.
 */
@Mixin(BaseCommandBlock.class)
public abstract class BaseCommandBlockMixin {

    @WrapMethod(method = "performCommand")
    private boolean fabrolia$islandCommandRoute(ServerLevel level, Operation<Boolean> original) {
        return IslandCommands.routeCommandBlock((BaseCommandBlock) (Object) this, level, () -> original.call(level));
    }

    /**
     * Routed island blocks run on Main, which may drain several island ticks within one Main tick.
     * Read the routing island's clock bound by {@code IslandClock.callWithRoutedOwnerTime} so
     * vanilla's once-per-tick guard ({@code getGameTime() == lastExecution}) does not skip them.
     */
    @WrapOperation(method = "performCommand",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;getGameTime()J"),
            require = 2, allow = 2)
    private long fabrolia$ownerTickGuardClock(ServerLevel level, Operation<Long> original) {
        long owner = IslandClock.routedOwnerTime();
        return owner >= 0L ? owner : original.call(level);
    }

    @Inject(method = "setCommand", at = @At("TAIL"))
    private void fabrolia$noteEditedSchedule(String command, CallbackInfo ci) {
        FunctionAnalyzer.noteCommandBlockCommand(command);
    }

    @Inject(method = "load", at = @At("TAIL"))
    private void fabrolia$noteLoadedSchedule(ValueInput input, CallbackInfo ci) {
        FunctionAnalyzer.noteCommandBlockCommand(((BaseCommandBlock) (Object) this).getCommand());
    }
}

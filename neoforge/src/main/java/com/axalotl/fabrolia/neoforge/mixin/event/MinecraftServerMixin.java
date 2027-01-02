package com.axalotl.fabrolia.neoforge.mixin.event;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.neoforge.compat.BlockUseListeners;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.BooleanSupplier;

/**
 * NeoForge's tick events run the code of other mods on Main ({@link ForeignMainWork}). The event bus is a library that
 * no mixin can change, so all listeners of one event share a window.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {

    @WrapOperation(method = "tickServer(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/event/EventHooks;fireServerTickPre("
                    + "Ljava/util/function/BooleanSupplier;Lnet/minecraft/server/MinecraftServer;)V"))
    private void fabrolia$serverTickPre(BooleanSupplier haveTime, MinecraftServer server, Operation<Void> original) {
        BlockUseListeners.refresh();
        ForeignMainWork.runEvent("ServerTickEvent.Pre", null, () -> original.call(haveTime, server));
    }

    @WrapOperation(method = "tickServer(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/event/EventHooks;fireServerTickPost("
                    + "Ljava/util/function/BooleanSupplier;Lnet/minecraft/server/MinecraftServer;)V"))
    private void fabrolia$serverTickPost(BooleanSupplier haveTime, MinecraftServer server, Operation<Void> original) {
        ForeignMainWork.runEvent("ServerTickEvent.Post", null, () -> original.call(haveTime, server));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/event/EventHooks;fireLevelTickPre("
                    + "Lnet/minecraft/world/level/Level;Ljava/util/function/BooleanSupplier;)V"))
    private void fabrolia$levelTickPre(Level level, BooleanSupplier haveTime, Operation<Void> original) {
        ForeignMainWork.runEvent("LevelTickEvent.Pre", (ServerLevel) level, () -> original.call(level, haveTime));
    }

    @WrapOperation(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/event/EventHooks;fireLevelTickPost("
                    + "Lnet/minecraft/world/level/Level;Ljava/util/function/BooleanSupplier;)V"))
    private void fabrolia$levelTickPost(Level level, BooleanSupplier haveTime, Operation<Void> original) {
        ForeignMainWork.runEvent("LevelTickEvent.Post", (ServerLevel) level, () -> original.call(level, haveTime));
    }
}

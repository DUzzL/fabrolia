package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.LateMainFence;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A login puts the player, their vehicle with its other riders and their ender pearls into the world, one after
 * the other. In vanilla no tick comes in between. An island that went on meanwhile ticked a horse that still had
 * no rider, or a pearl without its owner.
 */
@Mixin(targets = "net.minecraft.server.network.config.PrepareSpawnTask$Ready")
public abstract class PrepareSpawnReadyMixin {

    @Unique private LateMainFence fabrolia$fence;

    @WrapMethod(method = "spawn")
    private ServerPlayer fabrolia$spawnBetweenIslandTicks(Connection connection, CommonListenerCookie cookie,
                                                          Operation<ServerPlayer> original) {
        if (!IslandCommands.requiresMainFence()) return original.call(connection, cookie);
        LateMainFence fence = new LateMainFence("a player's login");
        this.fabrolia$fence = fence;
        return fence.during(() -> original.call(connection, cookie));
    }

    /**
     * Vanilla begins with this wait. The islands need not stand still for it. Ksyxis loads only the player's own
     * chunk and waits for no other.
     */
    @WrapOperation(method = "spawn", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;waitForEntities(Lnet/minecraft/world/level/ChunkPos;I)V"))
    private void fabrolia$fenceAfterTheWait(ServerLevel level, ChunkPos chunk, int radius, Operation<Void> original) {
        original.call(level, chunk, radius);
        if (this.fabrolia$fence != null) this.fabrolia$fence.begin();
    }
}

package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * A login puts the player, their vehicle with its other riders and their ender pearls into the world, one after
 * the other. In vanilla no tick comes in between. An island that went on meanwhile ticked a horse that still had
 * no rider, or a pearl without its owner.
 */
@Mixin(targets = "net.minecraft.server.network.config.PrepareSpawnTask$Ready")
public abstract class PrepareSpawnReadyMixin {

    @Shadow @Final private ServerLevel spawnLevel;
    @Shadow @Final private Vec3 spawnPosition;

    @WrapMethod(method = "spawn")
    private ServerPlayer fabrolia$spawnBetweenIslandTicks(Connection connection, CommonListenerCookie cookie,
                                                          Operation<ServerPlayer> original) {
        if (!IslandCommands.requiresMainFence()) return original.call(connection, cookie);
        // Vanilla begins with this wait. The islands need not stand still for it.
        this.spawnLevel.waitForEntities(ChunkPos.containing(BlockPos.containing(this.spawnPosition)), 3);
        ServerPlayer[] player = new ServerPlayer[1];
        AsyncIslandPlayerTicks.runFencedMainMutation("a player's login",
                () -> player[0] = original.call(connection, cookie));
        return player[0];
    }
}

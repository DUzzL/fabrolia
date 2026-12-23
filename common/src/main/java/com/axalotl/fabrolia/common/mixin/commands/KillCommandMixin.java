package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.commands.KillCommand;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * An entity that waits for its Nether side dies where it waits. In vanilla it has crossed within its tick and the
 * command finds it on the other side; without this it survives the command and crosses. A player's death takes the
 * player's lifecycle lease, which does the same and first settles a crossing whose body has already run.
 */
@Mixin(KillCommand.class)
public abstract class KillCommandMixin {
    @WrapOperation(method = "kill", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;kill(Lnet/minecraft/server/level/ServerLevel;)V"))
    private static void fabrolia$killWaitingEntity(Entity entity, ServerLevel level, Operation<Void> original) {
        if (!(entity instanceof ServerPlayer)) NetherPortalTransfers.cancelForTeleport(entity);
        original.call(entity, level);
    }
}

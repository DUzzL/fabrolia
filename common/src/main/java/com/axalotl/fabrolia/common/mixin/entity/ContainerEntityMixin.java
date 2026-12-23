package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A chest vehicle that waits for its portal crossing keeps its loot table. {@link ContainerVehicleInventoryReservationMixin}
 * lets no item in at that time, so loot drawn now would be lost.
 */
@Mixin(ContainerEntity.class)
public interface ContainerEntityMixin {

    @Inject(method = "unpackChestVehicleLootTable", at = @At("HEAD"), cancellable = true)
    private void fabrolia$keepReservedLootTable(Player player, CallbackInfo ci) {
        if (NetherPortalTransfers.isSourceMutationBlocked(this)) ci.cancel();
    }
}

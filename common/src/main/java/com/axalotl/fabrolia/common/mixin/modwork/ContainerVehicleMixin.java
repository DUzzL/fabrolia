package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** What {@link ContainerBlockEntityMixin} does, for chest boats and minecarts with a container. */
@Mixin(value = ContainerEntity.class, priority = 900)
public interface ContainerVehicleMixin {

    @ModifyVariable(method = "getChestVehicleItem(I)Lnet/minecraft/world/item/ItemStack;", at = @At("HEAD"), argsOnly = true)
    private int fabrolia$modLooksIntoVehicle(int slot) {
        if (ForeignMainWork.open() && this instanceof Entity vehicle) ForeignMainWork.readsLoad(vehicle);
        return slot;
    }

    @ModifyVariable(method = {
            "removeChestVehicleItem(II)Lnet/minecraft/world/item/ItemStack;",
            "removeChestVehicleItemNoUpdate(I)Lnet/minecraft/world/item/ItemStack;",
            "setChestVehicleItem(ILnet/minecraft/world/item/ItemStack;)V"},
            at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 3)
    private int fabrolia$modChangesVehicle(int slot) {
        if (ForeignMainWork.open() && this instanceof Entity vehicle) ForeignMainWork.changes(vehicle);
        return slot;
    }

    @Inject(method = "clearChestVehicleContent()V", at = @At("HEAD"))
    private void fabrolia$modClearsVehicle(CallbackInfo ci) {
        if (ForeignMainWork.open() && this instanceof Entity vehicle) ForeignMainWork.changes(vehicle);
    }
}

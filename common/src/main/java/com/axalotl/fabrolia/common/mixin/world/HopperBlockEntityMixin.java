package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(HopperBlockEntity.class)
public abstract class HopperBlockEntityMixin {

    /**
     * Serializes hopper block and hopper minecart item intake under the item's identity monitor
     * ({@link SyncItemPickup}) so intake cannot race with concurrent item movement/merging.
     */
    @WrapMethod(method = "addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/entity/item/ItemEntity;)Z")
    private static boolean fabrolia$syncItemIntake(Container container, ItemEntity item, Operation<Boolean> original) {
        if (item.level() instanceof ServerLevel serverLevel) {
            boolean[] absorbed = new boolean[1];
            SyncItemPickup.wrap(serverLevel, item,
                    () -> absorbed[0] = original.call(container, item));
            return absorbed[0];
        }
        return original.call(container, item);
    }
}

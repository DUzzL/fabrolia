package com.axalotl.fabrolia.common.mixin.server;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.inventory.AbstractMountInventoryMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The horse, donkey or nautilus whose menu it is ({@code PlayerRemoteState}). */
@Mixin(AbstractMountInventoryMenu.class)
public interface MountMenuAccessor {
    @Accessor("mount")
    LivingEntity fabrolia$mount();
}

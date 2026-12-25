package com.axalotl.fabrolia.common.mixin.server;

import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.trading.Merchant;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The villager or trader whose menu it is ({@code PlayerRemoteState}). */
@Mixin(MerchantMenu.class)
public interface MerchantMenuTraderAccessor {
    @Accessor("trader")
    Merchant fabrolia$trader();
}

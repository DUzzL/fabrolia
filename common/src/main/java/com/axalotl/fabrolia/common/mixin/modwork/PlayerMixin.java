package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Code of other mods on Main works on a player's items and experience, see {@link ForeignMainWork}. */
@Mixin(Player.class)
public abstract class PlayerMixin {

    @ModifyReturnValue(method = "getInventory()Lnet/minecraft/world/entity/player/Inventory;", at = @At("RETURN"))
    private Inventory fabrolia$modOpensInventory(Inventory inventory) {
        if (ForeignMainWork.open()) ForeignMainWork.readsItems((Player) (Object) this);
        return inventory;
    }

    @ModifyVariable(method = {"giveExperiencePoints(I)V", "giveExperienceLevels(I)V"},
            at = @At("HEAD"), argsOnly = true, require = 2)
    private int fabrolia$modGivesExperience(int amount) {
        if (ForeignMainWork.open()) ForeignMainWork.changes((Player) (Object) this);
        return amount;
    }
}

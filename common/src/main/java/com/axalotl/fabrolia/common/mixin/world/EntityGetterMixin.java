package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.api.utils.SnapshotList;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.EntityGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

@Mixin(EntityGetter.class)
public interface EntityGetterMixin {
    /** The loop asks for the list at every step, and a player can leave the level from another island meanwhile. */
    @ModifyExpressionValue(method = "getPlayerByUUID", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/EntityGetter;players()Ljava/util/List;"))
    private List<? extends Player> fabrolia$searchOneList(List<? extends Player> now,
            @Share("fabrolia$players") LocalRef<List<? extends Player>> first) {
        if (first.get() == null) first.set(SnapshotList.pinned(now));
        return first.get();
    }
}

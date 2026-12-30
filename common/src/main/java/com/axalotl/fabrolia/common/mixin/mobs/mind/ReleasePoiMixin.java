package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.GoToPotentialJobSite;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(GoToPotentialJobSite.class)
abstract class ReleasePoiMixin {
    @WrapMethod(method = "lambda$stop$0")
    private static void fabrolia$release(ServerLevel level, GlobalPos site, Operation<Void> original) {
        if (MobTurn.active()) MobTurn.record(() -> original.call(level, site));
        else original.call(level, site);
    }
}

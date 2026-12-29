package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.animal.bee.Bee;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.world.entity.animal.bee.Bee$BeeEnterHiveGoal")
abstract class HiveEntryMixin {
    @Shadow @Final private Bee this$0;

    @WrapMethod(method = "start")
    private void fabrolia$enterHive(Operation<Void> original) {
        if (MobTurn.active()) {
            MobTurn.record(() -> {
                if (this$0.isAlive() && ((Goal) (Object) this).canUse()) original.call();
            });
        } else original.call();
    }
}

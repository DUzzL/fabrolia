package com.axalotl.fabrolia.modcheck.mixin;

import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.modcheck.ModCheck;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A successful serial fallback is not evidence that the helper path ran. */
@Mixin(Mob.class)
abstract class VillagerAiProbeMixin {
    @Inject(method = "serverAiStep", at = @At("RETURN"), require = 1)
    private void modcheck$finishedAi(CallbackInfo ci) {
        if (ModCheck.observedHelperAi && ModCheck.observedAnimalAi) return;
        Mob mob = (Mob) (Object) this;
        if (CrowdPhase.isTicking(mob) && Thread.currentThread() != RegionWorkerThread.currentPrincipal()
                && mob.entityTags().contains("fabrolia_modcheck")) {
            if (mob instanceof Villager) ModCheck.observedHelperAi = true;
            if (mob instanceof Animal) ModCheck.observedAnimalAi = true;
        }
    }
}

package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.behavior.PoiCompetitorScan;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PoiCompetitorScan.class)
abstract class JobRivalMixin {
    @Shadow private static boolean competesForSameJobsite(GlobalPos site, Holder<PoiType> type, Villager rival) {
        throw new AssertionError();
    }

    // The reduction uses its winner for the next comparison. Only an actual conflict needs a live view.
    @Inject(method = "competesForSameJobsite", at = @At("RETURN"), cancellable = true)
    private static void fabrolia$liveRival(GlobalPos site, Holder<PoiType> type, Villager rival,
            CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && MobTurn.gate("job rivals")) {
            cir.setReturnValue(rival.isAlive() && competesForSameJobsite(site, type, rival));
        }
    }

    @Inject(method = "selectWinner", at = @At("HEAD"), cancellable = true)
    private static void fabrolia$stillCompeting(Villager incumbent, Villager rival, CallbackInfoReturnable<Villager> cir) {
        var site = rival.getBrain().getMemory(MemoryModuleType.JOB_SITE);
        if (site.isEmpty()) cir.setReturnValue(incumbent);
        else if (!incumbent.getBrain().isMemoryValue(MemoryModuleType.JOB_SITE, site.get())) cir.setReturnValue(rival);
    }
}

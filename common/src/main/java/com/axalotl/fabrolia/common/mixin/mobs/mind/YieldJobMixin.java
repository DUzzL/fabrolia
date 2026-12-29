package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobMemories;
import com.axalotl.fabrolia.common.regions.MobTurn;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.YieldJobSite;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(YieldJobSite.class)
abstract class YieldJobMixin {
    @Shadow private static boolean nearbyWantsJobsite(Holder<PoiType> type, Villager candidate, BlockPos pos) {
        throw new AssertionError();
    }

    // Matching professions usually already have different jobs. Only a search using the candidate's
    // navigator or a match on this exact workstation needs live access.
    @Inject(method = "nearbyWantsJobsite", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/behavior/YieldJobSite;canReachPos(Lnet/minecraft/world/entity/PathfinderMob;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/ai/village/poi/PoiType;)Z"),
            cancellable = true)
    private static void fabrolia$borrowNavigator(Holder<PoiType> type, Villager candidate, BlockPos pos,
            CallbackInfoReturnable<Boolean> cir) {
        if (MobTurn.gate("yield path")) {
            cir.setReturnValue(candidate.isAlive() && nearbyWantsJobsite(type, candidate, pos));
        }
    }

    @Inject(method = "nearbyWantsJobsite", at = @At("RETURN"), cancellable = true)
    private static void fabrolia$canTakeJob(Holder<PoiType> type, Villager candidate, BlockPos pos,
            CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && MobTurn.gate("yield job")) {
            cir.setReturnValue(candidate.isAlive() && nearbyWantsJobsite(type, candidate, pos));
        }
    }

    @Inject(method = "lambda$create$6", at = @At("HEAD"), cancellable = true)
    private static void fabrolia$stillHeld(MemoryAccessor<?, ?> walk, MemoryAccessor<?, ?> look,
            MemoryAccessor<?, ?> potential, BlockPos pos, float speed, ServerLevel level, Villager other, CallbackInfo ci) {
        var owner = ((MemoryAccess) (Object) potential).fabrolia$brain();
        // Death releases the ticket without immediately clearing the old brain.
        if (!((MobMemories) owner).fabrolia$hasLiveOwner()
                || !owner.isMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE, GlobalPos.of(level.dimension(), pos))) ci.cancel();
    }
}

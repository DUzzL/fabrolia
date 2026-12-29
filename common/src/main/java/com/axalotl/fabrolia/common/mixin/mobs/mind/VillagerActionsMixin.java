package com.axalotl.fabrolia.common.mixin.mobs.mind;

import com.axalotl.fabrolia.common.regions.MobMemories;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.gossip.GossipContainer;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.ReputationEventType;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Villager.class)
abstract class VillagerActionsMixin {
    @Inject(method = "refreshBrain", at = @At("HEAD"))
    private void fabrolia$beforeReplacement(CallbackInfo ci) {
        MobTurn.gate("refresh brain");
    }

    @Inject(method = "refreshBrain", at = @At("RETURN"))
    private void fabrolia$bindReplacement(CallbackInfo ci) {
        Villager self = (Villager) (Object) this;
        ((MobMemories) self.getBrain()).fabrolia$bindMind(self);
    }

    @WrapMethod(method = "lambda$releasePoi$0")
    private void fabrolia$release(MinecraftServer server, MemoryModuleType<?> memory, GlobalPos site,
            Operation<Void> original) {
        if (MobTurn.active()) MobTurn.record(() -> original.call(server, memory, site));
        else original.call(server, memory, site);
    }

    // Most conversations are on cooldown. Only record one that got to the actual exchange;
    // replay the whole method so both cooldowns, the golem quorum and prices are live.
    @Inject(method = "gossip", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/gossip/GossipContainer;transferFrom(Lnet/minecraft/world/entity/ai/gossip/GossipContainer;Lnet/minecraft/util/RandomSource;I)I"), cancellable = true)
    private void fabrolia$gossip(ServerLevel level, Villager partner, long time, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        Villager self = (Villager) (Object) this;
        MobTurn.record(() -> {
            if (self.isAlive() && partner.isAlive()) self.gossip(level, partner, time);
        });
        ci.cancel();
    }

    @WrapOperation(method = "maybeDecayGossip", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/gossip/GossipContainer;decay()V"))
    private void fabrolia$decay(GossipContainer gossips, Operation<Void> original) {
        if (MobTurn.active()) MobTurn.record(() -> original.call(gossips));
        else original.call(gossips);
    }

    @Inject(method = "onReputationEventFrom", at = @At("HEAD"), cancellable = true)
    private void fabrolia$reputation(ReputationEventType event, Entity source, CallbackInfo ci) {
        if (!MobTurn.active()) return;
        Villager self = (Villager) (Object) this;
        MobTurn.record(() -> self.onReputationEventFrom(event, source));
        ci.cancel();
    }
}

package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.MainTrackerSkip;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
abstract class EntityMainTrackerSkipMixin implements MainTrackerSkip.Access {
    @Unique private volatile MainTrackerSkip.Proof fabrolia$mainTrackerProof;

    @Override
    public MainTrackerSkip.Proof fabrolia$mainTrackerProof() { return this.fabrolia$mainTrackerProof; }

    @Override
    public void fabrolia$mainTrackerProof(MainTrackerSkip.Proof proof) { this.fabrolia$mainTrackerProof = proof; }

    @WrapOperation(method = "setPosRaw", at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
            target = "Lnet/minecraft/world/entity/Entity;chunkPosition:Lnet/minecraft/world/level/ChunkPos;"), require = 1)
    private void fabrolia$beforeTrackerChunkChange(Entity entity, ChunkPos chunk, Operation<Void> original) {
        MainTrackerSkip.invalidate(this.fabrolia$mainTrackerProof);
        original.call(entity, chunk);
    }

    @Inject(method = "startRiding(Lnet/minecraft/world/entity/Entity;ZZ)Z", at = @At("HEAD"))
    private void fabrolia$beforeTrackerRide(Entity host, boolean force, boolean emitEvent,
                                             CallbackInfoReturnable<Boolean> cir) {
        MainTrackerSkip.invalidate(this.fabrolia$mainTrackerProof);
        MainTrackerSkip.invalidate(host);
    }

    @Inject(method = {"addPassenger", "removePassenger"}, at = @At("HEAD"), require = 2)
    private void fabrolia$beforeTrackerPassenger(Entity passenger, CallbackInfo ci) {
        MainTrackerSkip.invalidate(this.fabrolia$mainTrackerProof);
        MainTrackerSkip.invalidate(passenger);
    }

    @Inject(method = "setLevel", at = @At("HEAD"))
    private void fabrolia$beforeTrackerLevelChange(Level level, CallbackInfo ci) {
        MainTrackerSkip.invalidate(this.fabrolia$mainTrackerProof);
    }

    @Inject(method = "setRemoved", at = @At("HEAD"))
    private void fabrolia$beforeTrackerRemoval(Entity.RemovalReason reason, CallbackInfo ci) {
        MainTrackerSkip.invalidate(this.fabrolia$mainTrackerProof);
    }
}

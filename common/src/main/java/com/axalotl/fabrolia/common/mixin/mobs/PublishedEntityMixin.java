package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
abstract class PublishedEntityMixin implements MobTurn.Participant {
    @Unique private MobTurn.State fabrolia$mobState;

    @Override public MobTurn.State fabrolia$mobState() { return fabrolia$mobState; }
    @Override public void fabrolia$mobState(MobTurn.State state) { fabrolia$mobState = state; }

    @WrapOperation(method = {"position", "getX", "getY", "getZ", "getEyeY"}, at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;position:Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 fabrolia$position(Entity actor, Operation<Vec3> original) {
        var state = MobTurn.published(actor);
        return state == null ? original.call(actor) : state.position();
    }

    @WrapOperation(method = {"blockPosition", "getBlockX", "getBlockY", "getBlockZ"}, at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;blockPosition:Lnet/minecraft/core/BlockPos;"))
    private BlockPos fabrolia$block(Entity actor, Operation<BlockPos> original) {
        var state = MobTurn.published(actor);
        return state == null ? original.call(actor) : state.block();
    }

    @WrapOperation(method = "chunkPosition", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;chunkPosition:Lnet/minecraft/world/level/ChunkPos;"))
    private ChunkPos fabrolia$chunk(Entity actor, Operation<ChunkPos> original) {
        var state = MobTurn.published(actor);
        return state == null ? original.call(actor) : state.chunk();
    }

    @WrapOperation(method = "getBoundingBox", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;bb:Lnet/minecraft/world/phys/AABB;"))
    private AABB fabrolia$box(Entity actor, Operation<AABB> original) {
        var state = MobTurn.published(actor);
        return state == null ? original.call(actor) : state.box();
    }

    @WrapOperation(method = "getDeltaMovement", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;deltaMovement:Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 fabrolia$velocity(Entity actor, Operation<Vec3> original) {
        var state = MobTurn.published(actor);
        return state == null ? original.call(actor) : state.velocity();
    }

    @WrapOperation(method = {"getEyeY", "getEyeHeight()F"}, at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;eyeHeight:F"))
    private float fabrolia$eye(Entity actor, Operation<Float> original) {
        var state = MobTurn.published(actor);
        return state == null ? original.call(actor) : state.eyeHeight();
    }

    @Inject(method = "getBbHeight", at = @At("HEAD"), cancellable = true)
    private void fabrolia$height(CallbackInfoReturnable<Float> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.height());
    }

    @Inject(method = "getBbWidth", at = @At("HEAD"), cancellable = true)
    private void fabrolia$width(CallbackInfoReturnable<Float> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.width());
    }

    @Inject(method = "getYRot()F", at = @At("HEAD"), cancellable = true)
    private void fabrolia$yaw(CallbackInfoReturnable<Float> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.yaw());
    }

    @Inject(method = "getXRot()F", at = @At("HEAD"), cancellable = true)
    private void fabrolia$pitch(CallbackInfoReturnable<Float> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.pitch());
    }

    @Inject(method = "onGround", at = @At("HEAD"), cancellable = true)
    private void fabrolia$ground(CallbackInfoReturnable<Boolean> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.onGround());
    }

    @Inject(method = "isInWater", at = @At("HEAD"), cancellable = true)
    private void fabrolia$water(CallbackInfoReturnable<Boolean> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.inWater());
    }

    @Inject(method = "isInLava", at = @At("HEAD"), cancellable = true)
    private void fabrolia$lava(CallbackInfoReturnable<Boolean> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.inLava());
    }

    @Inject(method = "isOnFire", at = @At("HEAD"), cancellable = true)
    private void fabrolia$fire(CallbackInfoReturnable<Boolean> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.onFire());
    }

    @WrapOperation(method = "push(Lnet/minecraft/world/entity/Entity;)V", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;noPhysics:Z"))
    private boolean fabrolia$physics(Entity actor, Operation<Boolean> original) {
        var state = MobTurn.published(actor);
        return state == null ? original.call(actor) : state.noPhysics();
    }

    @WrapWithCondition(method = "setPosRaw", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/EntityInLevelCallback;onMove()V"))
    private boolean fabrolia$sectionMove(EntityInLevelCallback callback) {
        return !MobTurn.active() || !MobTurn.record(callback::onMove);
    }

    @WrapWithCondition(method = "push(Lnet/minecraft/world/entity/Entity;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;push(DDD)V"), require = 2)
    private boolean fabrolia$mutualPush(Entity target, double x, double y, double z) {
        return !MobTurn.active() || !MobTurn.record(() -> target.push(x, y, z));
    }

    @Inject(method = "push(DDD)V", at = @At("HEAD"), cancellable = true)
    private void fabrolia$numericImpulse(double x, double y, double z, CallbackInfo ci) {
        Entity actor = (Entity) (Object) this;
        if (MobTurn.active() && !MobTurn.owns(actor) && MobTurn.record(() -> actor.push(x, y, z))) ci.cancel();
    }
}

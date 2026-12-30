package com.axalotl.fabrolia.common.mixin.mobs;

import com.axalotl.fabrolia.common.regions.MobTurn;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.syncher.SyncedDataHolder;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.fox.Fox;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Optional;

@Mixin(SynchedEntityData.class)
abstract class PublishedDataMixin implements MobTurn.Synced {
    @Shadow @Final private SyncedDataHolder entity;
    @Shadow @Final private SynchedEntityData.DataItem<?>[] itemsById;
    @Unique private boolean fabrolia$valuesChanged;

    @Inject(method = "set(Lnet/minecraft/network/syncher/EntityDataAccessor;Ljava/lang/Object;Z)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/syncher/SynchedEntityData$DataItem;setValue(Ljava/lang/Object;)V"))
    private void fabrolia$invalidateValue(CallbackInfo ci) { fabrolia$valuesChanged = true; }

    @Inject(method = "assignValues", at = @At("HEAD"))
    private void fabrolia$invalidateValues(CallbackInfo ci) { fabrolia$valuesChanged = true; }

    @Override public Object[] fabrolia$publishValues(Object[] reuse) {
        if (reuse == null) reuse = new Object[itemsById.length];
        else if (!fabrolia$valuesChanged) return reuse;
        for (int i = 0; i < itemsById.length; i++) reuse[i] = itemsById[i].getValue();
        fabrolia$valuesChanged = false;
        return reuse;
    }

    @WrapOperation(method = "get", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/syncher/SynchedEntityData$DataItem;getValue()Ljava/lang/Object;"))
    private Object fabrolia$read(SynchedEntityData.DataItem<?> item, Operation<Object> original) {
        var state = entity instanceof Entity actor ? MobTurn.published(actor) : null;
        return state == null ? original.call(item) : state.value(item.getAccessor().id());
    }
}

@Mixin(LivingEntity.class)
abstract class PublishedLivingMixin implements MobTurn.LivingView {
    @Shadow private Optional<BlockPos> lastClimbablePos;
    @Shadow @Final protected EntityEquipment equipment;

    @Override public void fabrolia$readEquipment(ItemStack[] items) {
        // This is an owner snapshot, not a mod's access to a foreign inventory.
        for (EquipmentSlot slot : EquipmentSlot.VALUES) items[slot.ordinal()] = equipment.get(slot).copy();
    }

    @Override public boolean fabrolia$readPushable() {
        // Vanilla's ladder predicate remembers a successful climb. Publication is not a climb.
        var previous = lastClimbablePos;
        try { return ((LivingEntity) (Object) this).isPushable(); }
        finally { lastClimbablePos = previous; }
    }

    @Inject(method = "isPushable", at = @At("HEAD"), cancellable = true)
    private void fabrolia$pushable(CallbackInfoReturnable<Boolean> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.pushable());
    }

    @Inject(method = "getEffect", at = @At("HEAD"), cancellable = true)
    private void fabrolia$effect(Holder<MobEffect> type, CallbackInfoReturnable<MobEffectInstance> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.effect(type));
    }

    @Inject(method = "getYHeadRot", at = @At("HEAD"), cancellable = true)
    private void fabrolia$head(CallbackInfoReturnable<Float> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.head());
    }

    @Inject(method = "getItemBySlot", at = @At("HEAD"), cancellable = true)
    private void fabrolia$equipment(EquipmentSlot slot, CallbackInfoReturnable<ItemStack> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.equipment(slot));
    }

    @Inject(method = "getLastHurtByMob", at = @At("HEAD"), cancellable = true)
    private void fabrolia$hurtBy(CallbackInfoReturnable<LivingEntity> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.hurtBy());
    }

    @Inject(method = "getLastHurtByPlayer", at = @At("HEAD"), cancellable = true)
    private void fabrolia$player(CallbackInfoReturnable<Player> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.player());
    }

    @Inject(method = "getLastHurtMob", at = @At("HEAD"), cancellable = true)
    private void fabrolia$attacked(CallbackInfoReturnable<LivingEntity> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.attacked());
    }

    @Inject(method = "getLastHurtByMobTimestamp", at = @At("HEAD"), cancellable = true)
    private void fabrolia$hurtAt(CallbackInfoReturnable<Integer> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.hurtAt());
    }

    @Inject(method = "getLastHurtMobTimestamp", at = @At("HEAD"), cancellable = true)
    private void fabrolia$attackedAt(CallbackInfoReturnable<Integer> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.attackedAt());
    }

    @Inject(method = "setLastHurtByMob", at = @At("HEAD"), cancellable = true)
    private void fabrolia$rememberHurt(LivingEntity source, CallbackInfo ci) {
        LivingEntity actor = (LivingEntity) (Object) this;
        if (MobTurn.active() && !MobTurn.owns(actor) && MobTurn.record(() -> actor.setLastHurtByMob(source))) ci.cancel();
    }

    @Inject(method = "setLastHurtMob", at = @At("HEAD"), cancellable = true)
    private void fabrolia$rememberAttack(Entity target, CallbackInfo ci) {
        LivingEntity actor = (LivingEntity) (Object) this;
        if (MobTurn.active() && !MobTurn.owns(actor) && MobTurn.record(() -> actor.setLastHurtMob(target))) ci.cancel();
    }
}

@Mixin(Mob.class)
abstract class PublishedMobMixin {
    @Inject(method = "getTarget", at = @At("HEAD"), cancellable = true)
    private void fabrolia$target(CallbackInfoReturnable<LivingEntity> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.target());
    }

    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getEntitiesOfClass(Ljava/lang/Class;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;"))
    private List<ItemEntity> fabrolia$pickUp(Level level, Class<ItemEntity> type, AABB reach, Operation<List<ItemEntity>> original) {
        // An item before this mob in the list still has to move.
        if (MobTurn.active() && !original.call(level, type, reach.inflate(2)).isEmpty()) MobTurn.gate("pickup");
        return original.call(level, type, reach);
    }
}

// Zombified piglins draw reaction delays before calling super; endermen change attributes.
@Mixin({Mob.class, Fox.class, Creeper.class, Enderman.class, ZombifiedPiglin.class})
abstract class MobTargetMixin {
    @Inject(method = "setTarget", at = @At("HEAD"), cancellable = true)
    private void fabrolia$setTarget(LivingEntity target, CallbackInfo ci) {
        Mob actor = (Mob) (Object) this;
        if (MobTurn.active() && !MobTurn.owns(actor) && MobTurn.record(() -> actor.setTarget(target))) ci.cancel();
    }
}

@Mixin(PathfinderMob.class)
abstract class PublishedPanicMixin {
    @Inject(method = "isPanicking", at = @At("HEAD"), cancellable = true)
    private void fabrolia$panic(CallbackInfoReturnable<Boolean> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.panicking());
    }
}

@Mixin(AgeableMob.class)
abstract class PublishedAgeMixin {
    @WrapOperation(method = "getAge", at = @At(value = "FIELD", target = "Lnet/minecraft/world/entity/AgeableMob;age:I"))
    private int fabrolia$age(AgeableMob actor, Operation<Integer> original) {
        var state = MobTurn.published(actor);
        return state == null ? original.call(actor) : state.age();
    }

    @Inject(method = "aiStep", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/AgeableMob;getAge()I"))
    private void fabrolia$lastLoveStep(CallbackInfo ci) {
        // An earlier mate can still spend the final tick before this animal expires its love.
        if ((Object) this instanceof Animal animal && animal.getInLoveTime() == 1) MobTurn.gate("love expiry");
    }
}

@Mixin(Animal.class)
abstract class PublishedLoveMixin {
    @Inject(method = "isInLove", at = @At("HEAD"), cancellable = true)
    private void fabrolia$love(CallbackInfoReturnable<Boolean> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.inLove());
    }

    @Inject(method = "getInLoveTime", at = @At("HEAD"), cancellable = true)
    private void fabrolia$loveTime(CallbackInfoReturnable<Integer> cir) {
        var state = MobTurn.published((Entity) (Object) this);
        if (state != null) cir.setReturnValue(state.loveTicks());
    }
}

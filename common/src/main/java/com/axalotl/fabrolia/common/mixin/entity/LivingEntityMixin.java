package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.regions.DistantItems;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.CrowdRandom;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.RaidOwnership;
import com.axalotl.fabrolia.common.utils.EffectMap;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.Holder;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.*;

@Mixin(value = LivingEntity.class)
public abstract class LivingEntityMixin extends Entity {

    // Keeps vanilla HashMap fail-fast iteration during tickEffects (Bad Omen survives its Raid Omen conversion)
    // while allowing nonblocking remote reads when another region holds the mutation monitor.
    @Shadow
    final private Map<Holder<MobEffect>, MobEffectInstance> activeEffects = new EffectMap<>();

    // Share the map mutex so raw Map.remove/clear cannot bypass an entered tick.
    @Unique
    private final Object fabrolia$lock = this.activeEffects;

    /** Cached {@code getHealth() > 0} for hot {@code isAlive()}; updated via {@code onSyncedDataUpdated}. */
    @Unique
    private volatile boolean fabrolia$healthPositive = true;

    @Shadow
    @Final
    private static EntityDataAccessor<Float> DATA_HEALTH_ID;

    @Shadow
    public abstract float getHealth();

    @Inject(method = "onSyncedDataUpdated", at = @At("HEAD"))
    private void fabrolia$trackHealthSign(EntityDataAccessor<?> accessor, CallbackInfo ci) {
        if (DATA_HEALTH_ID.equals(accessor)) {
            fabrolia$healthPositive = this.getHealth() > 0.0F;
        }
    }

    @WrapMethod(method = "isAlive")
    private boolean fabrolia$isAliveCached(Operation<Boolean> original) {
        var published = CrowdRandom.ENABLED ? MobTurn.published(this) : null;
        return published != null ? published.alive() : !this.isRemoved() && fabrolia$healthPositive;
    }

    public LivingEntityMixin(EntityType<?> type, Level world) {
        super(type, world);
    }

    /** Damage, a snapped leash or deep water frees a pet only after its island let the tick begin. */
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;aiStep()V"))
    private void fabrolia$freedPetMayLandElsewhere(LivingEntity self, Operation<Void> original) {
        if (self instanceof TamableAnimal pet && IslandMainCall.petLeavesIsland(pet)) {
            if (CrowdRandom.ENABLED) MobTurn.gate("teleport");
            if (IslandMainCall.runHere("a pet's teleport", () -> original.call(self))) return;
        }
        original.call(self);
    }

    /** Damage that the tick of another island deals, such as a mod that links the health of two mobs. */
    @WrapMethod(method = "hurtServer")
    private boolean fabrolia$damageFromAnotherIsland(ServerLevel level, DamageSource source, float damage,
                                                    Operation<Boolean> original) {
        ForeignMainWork.changes(this);
        if (ForeignEntityEffects.isForeign(this)) {
            return IslandMainCall.call("damage to another island's entity",
                    () -> original.call(level, source, damage), () -> false);
        }
        return original.call(level, source, damage);
    }

    /** A mod equips a player or mob of another island, see {@link InventoryMixin}. */
    @WrapMethod(method = "setItemSlot")
    private void fabrolia$equipFromAnotherIsland(EquipmentSlot slot, ItemStack stack, Operation<Void> original) {
        if (CrowdRandom.ENABLED && MobTurn.active() && !MobTurn.owns(this)) MobTurn.gate("equip");
        if (!ForeignEntityEffects.isForeign(this)) {
            original.call(slot, stack);
        } else if ((Object) this instanceof Player player) {
            DistantItems.changeSlot(player, () -> original.call(slot, stack));
        } else {
            IslandMainCall.runNow("the equipment of another island's entity", () -> original.call(slot, stack));
        }
    }

    @WrapMethod(method = "die")
    private void die(DamageSource source, Operation<Void> original) {
        if (CrowdRandom.ENABLED) MobTurn.gate("death");
        synchronized (FabroliaLocks.entityLock(this)) {
            original.call(source);
        }
    }

    @WrapMethod(method = "dropFromLootTable(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/damagesource/DamageSource;Z)V")
    private void dropFromLootTable(ServerLevel level, DamageSource source, boolean playerKilled, Operation<Void> original) {
        if (CrowdRandom.ENABLED) MobTurn.gate("loot");
        synchronized (FabroliaLocks.entityLock(this)) {
            original.call(level, source, playerKilled);
        }
    }

    @WrapMethod(method = "knockback(DDDLnet/minecraft/world/damagesource/DamageSource;FZ)V")
    private void knockback(double power, double xd, double zd, DamageSource source, float verticalLimit, boolean strong, Operation<Void> original) {
        if (CrowdRandom.ENABLED && MobTurn.active() && !MobTurn.owns(this)) MobTurn.gate("knockback");
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            original.call(power, xd, zd, source, verticalLimit, strong);
        }
    }

    @WrapMethod(method = "tickEffects")
    private void tickStatusEffects(Operation<Void> original) {
        // Keep status effects intact for the portal copy instead of ticking them on the unhurtable source.
        if ((Object) this instanceof SyncItemPickup.PortalReservation mob && mob.fabrolia$isPortalPending()
                && !(mob instanceof ServerPlayer)) return;
        // Acquire both player and village authority before an effect callback owns the map mutex.
        if ((Object) this instanceof ServerPlayer player && RaidOwnership.expiresThisTurn(player)) {
            RaidOwnership.runFenced(player.level(), "raid omen effect tick", () -> fabrolia$tickEffectsLocked(original));
        } else {
            fabrolia$tickEffectsLocked(original);
        }
    }

    @Unique
    private void fabrolia$tickEffectsLocked(Operation<Void> original) {
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            original.call();
        }
    }

    @WrapMethod(method = "addEffect(Lnet/minecraft/world/effect/MobEffectInstance;Lnet/minecraft/world/entity/Entity;)Z")
    private boolean addEffect(MobEffectInstance newEffect, Entity source, Operation<Boolean> original) {
        if (CrowdRandom.ENABLED && MobTurn.active() && !MobTurn.owns(this)) MobTurn.gate("add-effect");
        ForeignMainWork.changes(this);
        if (ForeignEntityEffects.isForeign(this)) {
            return IslandMainCall.call("an effect on another island's entity",
                    () -> newEffect != null && original.call(newEffect, source), () -> false);
        }
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            return newEffect != null ? original.call(newEffect, source) : false;
        }
    }

    @WrapMethod(method = "removeEffect")
    private boolean removeEffect(Holder<MobEffect> effect, Operation<Boolean> original) {
        if (CrowdRandom.ENABLED && MobTurn.active() && !MobTurn.owns(this)) MobTurn.gate("remove-effect");
        ForeignMainWork.changes(this);
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            return effect != null ? original.call(effect) : false;
        }
    }

    @WrapMethod(method = "hasEffect")
    public boolean hasEffect(Holder<MobEffect> effect, Operation<Boolean> original) {
        var state = CrowdRandom.ENABLED ? MobTurn.published(this) : null;
        return effect != null && (state == null ? original.call(effect) : state.effect(effect) != null);
    }

    @WrapMethod(method = "removeAllEffects")
    private boolean removeAllEffects(Operation<Boolean> original) {
        if (CrowdRandom.ENABLED && MobTurn.active() && !MobTurn.owns(this)) MobTurn.gate("remove-effects");
        ForeignMainWork.changes(this);
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            return original.call();
        }
    }

    @Redirect(method = "refreshDirtyAttributes", at = @At(value = "INVOKE", target = "Ljava/util/Set;iterator()Ljava/util/Iterator;"))
    private Iterator<AttributeInstance> snapshotIterator(Set<AttributeInstance> set) {
        Set<AttributeInstance> snapshot;
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            snapshot = new HashSet<>(set);
            set.clear();
        }
        return snapshot.iterator();
    }
}

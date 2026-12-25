package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.utils.EffectMap;
import com.axalotl.fabrolia.common.regions.DistantItems;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.RaidOwnership;
import net.minecraft.server.level.ServerPlayer;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.*;

@Mixin(value = LivingEntity.class)
public abstract class LivingEntityMixin extends Entity {

    // Owned iteration keeps vanilla's HashMap contract: when an effect's tick
    // adds or removes another effect, remove()/next() throw, tickEffects' catch
    // ends the turn and the current effect stays (Bad Omen survives its Raid
    // Omen conversion; raid farms rely on it).
    // Keep remote reads nonblocking: a callback can query an entity whose own
    // tick holds its mutation monitor on another region worker.
    @Shadow
    final private Map<Holder<MobEffect>, MobEffectInstance> activeEffects =
            new EffectMap<>();

    // Share the map mutex so raw Map.remove/clear cannot bypass an entered tick.
    @Unique
    private final Object fabrolia$lock = this.activeEffects;

    /** isAlive() = !removed && getHealth()>0, and getHealth() is a SynchedEntityData
     *  map/array read — 5.2 core-ms/tick on the 2026-07-11 worker profiles, mostly
     *  from pushability checks (isPushable -> isAlive per neighbor pair). Health
     *  writes all funnel through SynchedEntityData.set -> onSyncedDataUpdated, so a
     *  plain cached sign bit maintained there is observably identical at every read
     *  point. Volatile: read from region workers, written wherever health changes. */
    @Unique
    private volatile boolean fabrolia$healthPositive = true;

    @Shadow
    @org.spongepowered.asm.mixin.Final
    private static net.minecraft.network.syncher.EntityDataAccessor<Float> DATA_HEALTH_ID;

    @Shadow
    public abstract float getHealth();

    @Inject(method = "onSyncedDataUpdated", at = @At("HEAD"))
    private void fabrolia$trackHealthSign(net.minecraft.network.syncher.EntityDataAccessor<?> accessor,
                                          org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (DATA_HEALTH_ID.equals(accessor)) {
            fabrolia$healthPositive = this.getHealth() > 0.0F;
        }
    }

    @WrapMethod(method = "isAlive")
    private boolean fabrolia$isAliveCached(Operation<Boolean> original) {
        return !this.isRemoved() && fabrolia$healthPositive;
    }


    public LivingEntityMixin(EntityType<?> type, Level world) {
        super(type, world);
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
        synchronized (FabroliaLocks.entityLock(this)) {
            original.call(source);
        }
    }

    @WrapMethod(method = "dropFromLootTable(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/damagesource/DamageSource;Z)V")
    private void dropFromLootTable(ServerLevel level, DamageSource source, boolean playerKilled, Operation<Void> original) {
        synchronized (FabroliaLocks.entityLock(this)) {
            original.call(level, source, playerKilled);
        }
    }

    @WrapMethod(method = "knockback(DDDLnet/minecraft/world/damagesource/DamageSource;FZ)V")
    private void knockback(double power, double xd, double zd, DamageSource source, float verticalLimit, boolean strong, Operation<Void> original) {
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            original.call(power, xd, zd, source, verticalLimit, strong);
        }
    }

    @WrapMethod(method = "tickEffects")
    private void tickStatusEffects(Operation<Void> original) {
        // A mob that has just entered a Nether portal takes its effects along as they are, as in vanilla. It can no
        // longer be hurt here, so a hit of poison that is due in this tick would be lost.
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
        ForeignMainWork.changes(this);
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            return newEffect != null ? original.call(newEffect, source) : false;
        }
    }

    @WrapMethod(method = "removeEffect")
    private boolean removeEffect(Holder<MobEffect> effect, Operation<Boolean> original) {
        ForeignMainWork.changes(this);
        synchronized (FabroliaLocks.entityLock(this.fabrolia$lock)) {
            return effect != null ? original.call(effect) : false;
        }
    }

    @WrapMethod(method = "hasEffect")
    public boolean hasEffect(Holder<MobEffect> effect, Operation<Boolean> original) {
        return effect != null ? original.call(effect) : false;
    }

    @WrapMethod(method = "removeAllEffects")
    private boolean removeAllEffects(Operation<Boolean> original) {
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

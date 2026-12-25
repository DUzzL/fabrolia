package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.utils.EffectMap;
import com.axalotl.fabrolia.common.regions.RaidOwnership;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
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
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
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

    // A redirect, not a method wrapper: this runs per entity per selector and per push pair, and a
    // wrapper allocates its Operation on every call.
    @Redirect(method = "isAlive", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;getHealth()F"))
    private float fabrolia$cachedHealthSign(LivingEntity self) {
        return fabrolia$healthPositive ? 1.0F : 0.0F;
    }


    public LivingEntityMixin(EntityType<?> type, Level world) {
        super(type, world);
    }

    @WrapMethod(method = "die")
    private void die(DamageSource source, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> fabrolia$dieLocked(source, original));
        } else {
            fabrolia$dieLocked(source, original);
        }
    }

    @Unique
    private synchronized void fabrolia$dieLocked(DamageSource source, Operation<Void> original) {
        original.call(source);
    }

    @WrapMethod(method = "dropFromLootTable(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/damagesource/DamageSource;Z)V")
    private synchronized void dropFromLootTable(ServerLevel level, DamageSource source, boolean playerKilled, Operation<Void> original) {
        original.call(level, source, playerKilled);
    }

    @WrapMethod(method = "knockback(DDDLnet/minecraft/world/damagesource/DamageSource;FZ)V")
    private void knockback(double power, double xd, double zd, DamageSource source, float verticalLimit, boolean strong, Operation<Void> original) {
        synchronized (this.fabrolia$lock) {
            original.call(power, xd, zd, source, verticalLimit, strong);
        }
    }

    @WrapMethod(method = "tickEffects")
    private void tickStatusEffects(Operation<Void> original) {
        // Acquire both player and village authority before an effect callback owns the map mutex.
        if ((Object) this instanceof ServerPlayer player && RaidOwnership.expiresThisTurn(player)) {
            RaidOwnership.runFenced(player.level(), "raid omen effect tick", () -> fabrolia$tickEffectsLocked(original));
        } else if (CrowdPhase.active() && !CrowdPhase.inExclusive() && !this.activeEffects.isEmpty()) {
            // Poison/wither and effect expiry can invoke damage, removal and listeners.
            CrowdPhase.runOnCoordinator(() -> fabrolia$tickEffectsLocked(original));
        } else {
            fabrolia$tickEffectsLocked(original);
        }
    }

    @Unique
    private void fabrolia$tickEffectsLocked(Operation<Void> original) {
        synchronized (this.fabrolia$lock) {
            original.call();
        }
    }


    @WrapMethod(method = "addEffect(Lnet/minecraft/world/effect/MobEffectInstance;Lnet/minecraft/world/entity/Entity;)Z")
    private boolean addEffect(MobEffectInstance newEffect, Entity source, Operation<Boolean> original) {
        if (newEffect == null) return false;
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> fabrolia$addEffectLocked(newEffect, source, original))
                : fabrolia$addEffectLocked(newEffect, source, original);
    }

    @Unique
    private boolean fabrolia$addEffectLocked(MobEffectInstance newEffect, Entity source, Operation<Boolean> original) {
        synchronized (this.fabrolia$lock) {
            return original.call(newEffect, source);
        }
    }

    @WrapMethod(method = "removeEffect")
    private boolean removeEffect(Holder<MobEffect> effect, Operation<Boolean> original) {
        if (effect == null) return false;
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> fabrolia$removeEffectLocked(effect, original))
                : fabrolia$removeEffectLocked(effect, original);
    }

    @Unique
    private boolean fabrolia$removeEffectLocked(Holder<MobEffect> effect, Operation<Boolean> original) {
        synchronized (this.fabrolia$lock) {
            return original.call(effect);
        }
    }

    @WrapMethod(method = "hasEffect")
    public boolean hasEffect(Holder<MobEffect> effect, Operation<Boolean> original) {
        return effect != null ? original.call(effect) : false;
    }

    @WrapMethod(method = "removeAllEffects")
    private boolean removeAllEffects(Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> fabrolia$removeAllEffectsLocked(original))
                : fabrolia$removeAllEffectsLocked(original);
    }

    @Unique
    private boolean fabrolia$removeAllEffectsLocked(Operation<Boolean> original) {
        synchronized (this.fabrolia$lock) {
            return original.call();
        }
    }

    @Redirect(method = "refreshDirtyAttributes", at = @At(value = "INVOKE", target = "Ljava/util/Set;iterator()Ljava/util/Iterator;"))
    private Iterator<AttributeInstance> snapshotIterator(Set<AttributeInstance> set) {
        Set<AttributeInstance> snapshot;
        synchronized (this.fabrolia$lock) {
            snapshot = new HashSet<>(set);
            set.clear();
        }
        return snapshot.iterator();
    }
}

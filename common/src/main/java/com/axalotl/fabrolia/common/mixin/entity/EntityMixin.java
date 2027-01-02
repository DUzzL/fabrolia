package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaTrackingDirtyFlag;
import com.axalotl.fabrolia.common.parallelised.utils.SpawnCensus;
import com.axalotl.fabrolia.common.regions.EntityTickLease;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.MainTrackerSkip;
import com.axalotl.fabrolia.common.regions.CrowdRandom;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.RegionKeyed;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2.LifecycleLeaseScope;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2.LifecycleMutationKind;
import com.axalotl.fabrolia.common.regions.TickListMember;
import com.axalotl.fabrolia.common.regions.VanillaOutcome;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.portal.TeleportTransition;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Mixin(Entity.class)
public abstract class EntityMixin implements ParallelProcessor.TickGuard, RegionKeyed,
        TickListMember, SpawnCensus.Ledger {

    private final Object fabrolia$censusLock = new Object();
    private ServerLevel fabrolia$censusLevel;
    private long fabrolia$censusChunk;
    private int fabrolia$censusState;

    @Override
    public Object fabrolia$censusLock() {
        return fabrolia$censusLock;
    }

    @Override
    public ServerLevel fabrolia$censusLevel() {
        return fabrolia$censusLevel;
    }

    @Override
    public void fabrolia$setCensusLevel(ServerLevel level) {
        fabrolia$censusLevel = level;
    }

    @Override
    public long fabrolia$censusChunk() {
        return fabrolia$censusChunk;
    }

    @Override
    public void fabrolia$setCensusChunk(long chunkKey) {
        fabrolia$censusChunk = chunkKey;
    }

    @Override
    public int fabrolia$censusState() {
        return fabrolia$censusState;
    }

    @Override
    public void fabrolia$setCensusState(int state) {
        fabrolia$censusState = state;
    }

    @Unique
    private volatile boolean fabrolia$portalPending;

    @Override
    public boolean fabrolia$isPortalPending() {
        return fabrolia$portalPending;
    }

    @Override
    public void fabrolia$setPortalPending(boolean pending) {
        // Visibility marker only; main's teleport resolver owns the actual lifecycle mutation.
        if (pending) MainTrackerSkip.invalidate((Entity) (Object) this);
        fabrolia$portalPending = pending;
    }

    /**
     * Set before CAPTURED.put and cleared after CAPTURED.remove under CAMERAS in NetherPortalPlayerAccess;
     * the volatile read orders a false result after the remove.
     */
    @Unique
    private volatile boolean fabrolia$portalCaptured;

    @Override
    public boolean fabrolia$mayBePortalCaptured() {
        return fabrolia$portalCaptured;
    }

    @Override
    public void fabrolia$setPortalCaptured(boolean captured) {
        fabrolia$portalCaptured = captured;
    }

    @Override
    public boolean fabrolia$isPortalResolutionOwner() {
        return NetherPortalTransfers.isResolvingSource(this);
    }

    @Unique
    private final AtomicReference<TickListMember.Place> fabrolia$tickListPlace = new AtomicReference<>();

    @Override
    public AtomicReference<TickListMember.Place> fabrolia$tickListPlace() {
        return fabrolia$tickListPlace;
    }

    @Unique
    private volatile long fabrolia$regionKey = RegionKeyed.NO_REGION;

    @Override
    public long fabrolia$getRegionKey() { return fabrolia$regionKey; }

    @Override
    public void fabrolia$setRegionKey(long key) {
        fabrolia$regionKey = key;
    }

    @Unique
    private final AtomicLong fabrolia$lastRegionTickToken = new AtomicLong(Long.MIN_VALUE);

    @Override
    public boolean fabrolia$carryRegionTickMark(long expectedFrom, long newToken) {
        // CAS only from expectedFrom so an entity that never ticked under that predecessor stays eligible.
        return expectedFrom != newToken && fabrolia$lastRegionTickToken.get() == expectedFrom
                && fabrolia$lastRegionTickToken.compareAndSet(expectedFrom, newToken);
    }

    @Override
    public boolean fabrolia$tryMarkRegionTick(long token) {
        long observed;
        do {
            observed = fabrolia$lastRegionTickToken.get();
            if (RegionKeyed.hasHadTick(observed, token)) {
                return false;
            }
        } while (!fabrolia$lastRegionTickToken.compareAndSet(observed, token));
        return true;
    }

    @Shadow public abstract Level level();
    @Shadow public abstract double getX();
    @Shadow public abstract double getY();
    @Shadow public abstract double getZ();

    /** Marks tracking dirty on position change so VMP's {@code tick0} idle skip still observes in-section moves. */
    @Inject(method = "setPos(DDD)V", at = @At("HEAD"))
    private void fabrolia$markMovedIfChanged(double x, double y, double z, CallbackInfo ci) {
        if (this.getX() != x || this.getY() != y || this.getZ() != z) {
            FabroliaTrackingDirtyFlag.markDirty();
        }
    }

    @Unique
    private final Object fabrolia$lock = new Object();

    @Unique
    private final EntityTickLease fabrolia$tickGuard = new EntityTickLease();

    @Override
    public EntityTickLease fabrolia$tickLease() {
        return fabrolia$tickGuard;
    }

    @Unique
    private <T> T fabrolia$withPlayerLifecycleLease(
            LifecycleMutationKind kind, Entity[] participants, Supplier<T> body) {
        if (fabrolia$isUnpublishedRide(participants)) return body.get();
        LifecycleLeaseScope scope = RegionalPlayerEntityTicksV2.beginLifecycleMutation(kind, participants);
        if (scope.belongsToMain()) {
            return IslandMainCall.call("a change of a player",
                    () -> fabrolia$withPlayerLifecycleLease(kind, participants, body), () -> null);
        }
        // Vanilla's callers (packets, commands) outlive another mod's exception.
        var outcome = new VanillaOutcome<T>();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(
                    () -> NetherPortalPlayerAccess.withRidePublication(participants, body)));
        } catch (Throwable thrown) {
            // Close the shared start gate before releasing any participant lease.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        try {
            failure = scope.finish(failure);
        } catch (Throwable cleanup) {
            failure = fabrolia$mergeLifecycleFailure(failure, cleanup);
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            // Re-select the generation winner in case finish() surfaced a cleanup-only failure.
            failure = RegionScheduler.publishFatalAndSelectWinner(failure);
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return outcome.get();
    }

    /**
     * Worldgen and deserialization (e.g. C2ME workers) can mount unpublished entities with no PESM callback
     * or region key; bypass the lifecycle fence unless any participant in the ride tree is published or a player.
     */
    @Unique
    private static boolean fabrolia$isUnpublishedRide(Entity[] participants) {
        for (Entity root : participants) {
            if (root != null && !fabrolia$isUnpublishedRideTree(root.getRootVehicle())) return false;
        }
        return true;
    }

    @Unique
    private static boolean fabrolia$isUnpublishedRideTree(Entity entity) {
        // The client's entities belong to no island, also while the server of the same game stops.
        if (entity.level() != null && !(entity.level() instanceof ServerLevel)) return true;
        if (entity instanceof ServerPlayer
                || !(entity instanceof EntityLevelCallbackAccessor callback)
                || callback.fabrolia$getLevelCallback() != EntityInLevelCallback.NULL
                || !(entity instanceof RegionKeyed keyed)
                || keyed.fabrolia$getRegionKey() != RegionKeyed.NO_REGION) {
            return false;
        }
        for (Entity passenger : entity.getPassengers()) {
            if (!fabrolia$isUnpublishedRideTree(passenger)) return false;
        }
        return true;
    }

    @Unique
    private static Throwable fabrolia$mergeLifecycleFailure(Throwable primary, Throwable cleanup) {
        if (primary == null) return cleanup;
        if (cleanup != null && cleanup != primary) primary.addSuppressed(cleanup);
        return primary;
    }

    @Unique
    private byte fabrolia$syncCache = -1;

    @Override
    public byte fabrolia$getSyncCache() { return fabrolia$syncCache; }

    @Override
    public void fabrolia$setSyncCache(byte v) { fabrolia$syncCache = v; }

    /**
     * Spoof {@code isRemoved()} only for the submitting claim; keeping it globally false avoids
     * save/index/pearl registries destructively culling a portal-pending source before main resolves it.
     */
    @WrapMethod(method = "isRemoved")
    private boolean fabrolia$removedWhileDeparted(Operation<Boolean> original) {
        if (original.call()) return true;
        return fabrolia$portalPending && NetherPortalTransfers.hasDepartedThisTick(this);
    }

    @WrapMethod(method = "setRemoved(Lnet/minecraft/world/entity/Entity$RemovalReason;)V")
    private void setRemoved(Entity.RemovalReason reason, Operation<Void> original) {
        if (CrowdRandom.ENABLED) MobTurn.gate("remove");
        Entity self = (Entity) (Object) this;
        ForeignMainWork.changes(self);
        if (fabrolia$portalPending && !(self instanceof ServerPlayer)
                && !NetherPortalTransfers.isResolvingSource(self) && !NetherPortalTransfers.isCancelled(self)) {
            // Portal transfer won serial order; block direct kill/discard calls on the old source.
            if (reason == Entity.RemovalReason.KILLED || reason == Entity.RemovalReason.DISCARDED) {
                return;
            }
            // Only unload/dimension-change removals may cancel a pending transfer and proceed.
            boolean leaving = reason == Entity.RemovalReason.UNLOADED_WITH_PLAYER
                    || reason == Entity.RemovalReason.UNLOADED_TO_CHUNK
                    || reason == Entity.RemovalReason.CHANGED_DIMENSION;
            boolean cancelled = leaving && NetherPortalTransfers.cancelForUnload(self);
            if (!cancelled && fabrolia$portalPending) {
                throw new IllegalStateException(
                        "portal-pending source received non-resolver removal: entity="
                                + self + " reason=" + reason);
            }
        }
        if ((reason == Entity.RemovalReason.KILLED || reason == Entity.RemovalReason.DISCARDED)
                && !(self instanceof ServerPlayer) && ForeignEntityEffects.isForeign(self)) {
            IslandMainCall.runNow("the removal of another island's entity",
                    () -> fabrolia$removeUnderLease(self, reason, original));
            return;
        }
        fabrolia$removeUnderLease(self, reason, original);
    }

    @Unique
    private void fabrolia$removeUnderLease(Entity self, Entity.RemovalReason reason, Operation<Void> original) {
        fabrolia$withPlayerLifecycleLease(LifecycleMutationKind.HARD_EXIT, new Entity[]{self}, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call(reason);
            }
            return null;
        });
    }

    /** Exclude pending portal sources and their independently indexed passengers from entity pushing. */
    @WrapMethod(method = "push(Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$skipPortalReservedPush(Entity other, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        if (NetherPortalTransfers.isSourceMutationBlocked(self)
                || NetherPortalTransfers.isSourceMutationBlocked(other)
                || NetherPortalTransfers.isSourceMutationBlocked(self.getRootVehicle())
                || NetherPortalTransfers.isSourceMutationBlocked(other.getRootVehicle())) {
            return;
        }
        original.call(other);
    }

    @WrapMethod(method = "addPassenger(Lnet/minecraft/world/entity/Entity;)V")
    private void addPassenger(Entity passenger, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        Entity[] participants = new Entity[]{self, passenger};
        fabrolia$withPlayerLifecycleLease(LifecycleMutationKind.SOFT_HANDOFF, participants, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call(passenger);
            }
            return null;
        });
    }

    @WrapMethod(method = "removePassenger(Lnet/minecraft/world/entity/Entity;)V")
    private void removePassenger(Entity passenger, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        Entity[] participants = new Entity[]{self, passenger};
        fabrolia$withPlayerLifecycleLease(LifecycleMutationKind.SOFT_HANDOFF, participants, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call(passenger);
            }
            return null;
        });
    }

    @WrapMethod(method = "ejectPassengers()V")
    private void ejectPassengers(Operation<Void> original) {
        if (CrowdRandom.ENABLED && !((Entity) (Object) this).getPassengers().isEmpty()) MobTurn.gate("mount");
        Entity self = (Entity) (Object) this;
        fabrolia$withPlayerLifecycleLease(LifecycleMutationKind.SOFT_HANDOFF, new Entity[]{self}, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call();
            }
            return null;
        });
    }

    @WrapMethod(method = "startRiding(Lnet/minecraft/world/entity/Entity;ZZ)Z")
    private boolean startRiding(Entity entityToRide, boolean force, boolean sendEventAndTriggers, Operation<Boolean> original) {
        if (CrowdRandom.ENABLED) MobTurn.gate("mount");
        if (ForeignEntityEffects.eitherForeign((Entity) (Object) this, entityToRide)) {
            return IslandMainCall.call("a ride",
                    () -> fabrolia$rideUnderLease(entityToRide, force, sendEventAndTriggers, original), () -> false);
        }
        return fabrolia$rideUnderLease(entityToRide, force, sendEventAndTriggers, original);
    }

    @Unique
    private boolean fabrolia$rideUnderLease(Entity entityToRide, boolean force, boolean sendEventAndTriggers,
                                            Operation<Boolean> original) {
        Entity self = (Entity) (Object) this;
        Entity[] participants = new Entity[]{self, entityToRide};
        // No answer yet when Main makes the change after this island's tick.
        return Boolean.TRUE.equals(fabrolia$withPlayerLifecycleLease(
                LifecycleMutationKind.SOFT_HANDOFF, participants, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                return original.call(entityToRide, force, sendEventAndTriggers);
            }
        }));
    }

    /**
     * Foreign entities and cross-dimension vehicles carrying a player teleport on main so
     * passengers teleport individually and remount the copy there.
     */
    @WrapMethod(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)"
            + "Lnet/minecraft/world/entity/Entity;")
    private Entity fabrolia$teleportOnMain(TeleportTransition transition, Operation<Entity> original) {
        if (CrowdRandom.ENABLED) MobTurn.gate("teleport");
        Entity self = (Entity) (Object) this;
        if (IslandMainCall.inIslandTick() && (ForeignEntityEffects.isForeign(self)
                || transition.newLevel() != self.level() && ForeignEntityEffects.carriesPlayer(self))) {
            return IslandMainCall.call("an entity's teleport", () -> fabrolia$teleport(transition, original), () -> null);
        }
        return fabrolia$teleport(transition, original);
    }

    /** A command or mod teleport cancels a pending portal crossing (the crossing's own teleport is exempt). */
    @Unique
    private Entity fabrolia$teleport(TeleportTransition transition, Operation<Entity> original) {
        if (fabrolia$portalPending) {
            NetherPortalTransfers.cancelForTeleport((Entity) (Object) this);
        }
        return original.call(transition);
    }

    /** Saved before it has crossed: after a restart it has to be able to. */
    @ModifyExpressionValue(method = "saveWithoutId", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;portalCooldown:I", opcode = Opcodes.GETFIELD))
    private int fabrolia$saveCooldownOfWaitingEntity(int cooldown) {
        return fabrolia$portalPending
                ? NetherPortalTransfers.cooldownBeforeCrossing((Entity) (Object) this, cooldown) : cooldown;
    }

    @WrapMethod(method = "teleportTo(DDD)V")
    private void fabrolia$moveOnMain(double x, double y, double z, Operation<Void> original) {
        if (CrowdRandom.ENABLED) MobTurn.gate("teleport");
        if (ForeignEntityEffects.isForeign((Entity) (Object) this)) {
            IslandMainCall.run("an entity's teleport", () -> original.call(x, y, z));
            return;
        }
        original.call(x, y, z);
    }

    /**
     * {@code baseTick} dismounts passengers when their vehicle is removed; ignore the
     * {@link #fabrolia$removedWhileDeparted} spoof (no {@code RemovalReason}) so riders stay mounted
     * until main completes the portal handoff.
     */
    @WrapOperation(method = "baseTick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isRemoved()Z"))
    private boolean fabrolia$baseTickVehicleRealRemoval(Entity vehicle, Operation<Boolean> original) {
        boolean removed = original.call(vehicle);
        if (removed && vehicle.getRemovalReason() == null
                && vehicle instanceof ParallelProcessor.TickGuard tg
                && tg.fabrolia$isPortalPending()) {
            return false;
        }
        return removed;
    }

    /** Do not tick/break leashes on a portal-pending mob before main moves it across dimensions. */
    @WrapWithCondition(method = "baseTick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Leashable;tickLeash("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;)V"))
    private boolean fabrolia$departedMobTakesItsLeashAlong(ServerLevel level, Entity mob) {
        return !fabrolia$portalPending;
    }

    /** Keep remaining fire ticks for the portal copy instead of ticking them down on the unhurtable source. */
    @WrapWithCondition(method = "baseTick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;setRemainingFireTicks(I)V"))
    private boolean fabrolia$departedEntityTakesItsFireAlong(Entity self, int ticks) {
        return !fabrolia$portalPending || self instanceof ServerPlayer;
    }

    /** Prevent aquatic mobs from refilling air while spoofed as removed after submitting a portal transfer. */
    @WrapMethod(method = "setAirSupply")
    private void fabrolia$departedEntityTakesItsAirAlong(int supply, Operation<Void> original) {
        if (fabrolia$portalPending && !((Object) this instanceof ServerPlayer)
                && NetherPortalTransfers.hasDepartedThisTick(this)) return;
        original.call(supply);
    }

    @WrapMethod(method = "removeVehicle()V")
    private void removeVehicle(Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        if (CrowdRandom.ENABLED && self.isPassenger()) MobTurn.gate("mount");
        Entity[] participants = new Entity[]{self};
        fabrolia$withPlayerLifecycleLease(LifecycleMutationKind.SOFT_HANDOFF, participants, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call();
            }
            return null;
        });
    }

    /** Same-level teleport under all island claims: re-key the region index immediately. */
    @Inject(method = "teleportSetPosition(Lnet/minecraft/world/entity/PositionMoveRotation;"
            + "Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V",
            at = @At("TAIL"), require = 1)
    private void fabrolia$reindexTeleported(PositionMoveRotation from, PositionMoveRotation to,
                                            Set<Relative> relatives, CallbackInfo ci) {
        RegionScheduler.reindexTeleportedTree((Entity) (Object) this);
    }
}

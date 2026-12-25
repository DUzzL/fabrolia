package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaTrackingDirtyFlag;
import com.axalotl.fabrolia.common.regions.EntityTickLease;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.Entity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.atomic.AtomicLong;
import com.axalotl.fabrolia.common.regions.RegionKeyed;
import com.axalotl.fabrolia.common.regions.FailStops;

@Mixin(Entity.class)
public abstract class EntityMixin implements ParallelProcessor.TickGuard, RegionKeyed,
        com.axalotl.fabrolia.common.regions.TickListMember,
        com.axalotl.fabrolia.common.parallelised.utils.SpawnCensus.Ledger {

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


    @org.spongepowered.asm.mixin.Unique
    private volatile boolean fabrolia$portalPending;

    @Override
    public boolean fabrolia$isPortalPending() {
        return fabrolia$portalPending;
    }

    @Override
    public void fabrolia$setPortalPending(boolean pending) {
        // Transaction visibility only. The eventual ServerPlayer.teleport wrapper
        // owns the real lifecycle mutation after the source island claim retires.
        fabrolia$portalPending = pending;
    }

    /**
     * True from before CAPTURED.put until after CAPTURED.remove, both written
     * under CAMERAS by NetherPortalPlayerAccess; the volatile read orders a
     * false answer after the remove that made it false.
     */
    @org.spongepowered.asm.mixin.Unique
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
        return com.axalotl.fabrolia.common.regions.NetherPortalTransfers.isResolvingSource(this);
    }

    @Unique
    private final java.util.concurrent.atomic.AtomicReference<com.axalotl.fabrolia.common.regions.TickListMember.Place>
            fabrolia$tickListPlace = new java.util.concurrent.atomic.AtomicReference<>();

    @Override
    public java.util.concurrent.atomic.AtomicReference<com.axalotl.fabrolia.common.regions.TickListMember.Place>
            fabrolia$tickListPlace() {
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
        // Pure CAS: succeeds only when the mark is EXACTLY the predecessor's current
        // token, so an entity that never ticked under `expectedFrom` (any other
        // value, including the initial one) is left untouched and stays eligible.
        if (expectedFrom == newToken) return false;
        return fabrolia$lastRegionTickToken.compareAndSet(expectedFrom, newToken);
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


    @Shadow
    public abstract Level level();

    @Shadow public abstract double getX();
    @Shadow public abstract double getY();
    @Shadow public abstract double getZ();


    /**
     * Bumps the tracking dirty flag whenever this entity's position actually changes.
     * Used by {@code NearbyEntityTrackingMixin.fabrolia$idle} to decide whether VMP's
     * {@code tick0} can be skipped: if no entity moved (and no player moved sub-section) since
     * the last tick0, all of VMP's tracking iteration is unnecessary.
     *
     * <p>Cost: ~3 double compares + one atomic increment when the entity actually moved.
     * For 1000 moving entities ≈ 20k atomic ops/sec (negligible). For stationary bots →
     * setPos called with current coords (or not at all) → flag never bumps → tick0 skips.
     *
     * <p>Without this hook we'd miss in-section entity moves (mobs roaming within a chunk,
     * items spinning) and the skip would be observably non-vanilla — nearby players would see
     * those entities freeze until something else bumped the flag.
     */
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
            com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2.LifecycleMutationKind
                    kind,
            Entity[] participants, java.util.function.Supplier<T> body) {
        if (fabrolia$isUnpublishedRide(participants)) return body.get();
        com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2.LifecycleLeaseScope scope =
                com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                        .beginLifecycleMutation(kind, participants);
        if (scope.belongsToMain()) {
            return IslandMainCall.call("a change of a player",
                    () -> fabrolia$withPlayerLifecycleLease(kind, participants, body), () -> null);
        }
        // Vanilla's callers (packets, commands) outlive another mod's exception.
        var outcome = new com.axalotl.fabrolia.common.regions.VanillaOutcome<T>();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(
                    () -> com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess
                            .withRidePublication(participants, body)));
        } catch (Throwable thrown) {
            // A vanilla/Fabric lifecycle mutation has entered. Close the
            // shared start gate before releasing any participant lease.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        try {
            failure = scope.finish(failure);
        } catch (Throwable cleanup) {
            // LifecycleLeaseScope normally exhausts its own release ledger;
            // this is only its terminal cleanup escape backstop.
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
            // finish() can also discover a cleanup-only failure. Re-select the
            // generation winner so this wrapper never re-prefers a later one.
            failure = RegionScheduler.publishFatalAndSelectWinner(failure);
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return outcome.get();
    }

    /**
     * Worldgen-private ride assembly: structure pieces, spawn finalizers and
     * entity deserialization mount entities no level has published yet (no
     * PESM callback, no region index, no lease, no tracker) from threads the
     * pool never admits, e.g. C2ME's worldgen workers. Such a component has
     * nothing for the lifecycle fence to protect, so the body runs directly.
     * One published participant or a ServerPlayer anywhere in the ride
     * component restores the fenced path.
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
    private static Throwable fabrolia$mergeLifecycleFailure(
            Throwable primary, Throwable cleanup) {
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
     * Preserve vanilla departure visibility through the submitting claim.
     * Players end this view with their own tick before late/listener work.
     *
     * <p>The shared {@code portalPending} reservation deliberately does not
     * make {@code isRemoved()} globally true: save/index/pearl registries use
     * that predicate to destructively cull entities. External mutation paths
     * instead reject a pending source explicitly, while the exact Main resolver
     * is authenticated by identity and thread.
     */
    @WrapMethod(method = "isRemoved")
    private boolean fabrolia$removedWhileDeparted(Operation<Boolean> original) {
        if (original.call()) return true;
        return fabrolia$portalPending
                && com.axalotl.fabrolia.common.regions.NetherPortalTransfers.hasDepartedThisTick(this);
    }

    @WrapMethod(method = "setRemoved(Lnet/minecraft/world/entity/Entity$RemovalReason;)V")
    private void setRemoved(Entity.RemovalReason reason, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        ForeignMainWork.changes(self);
        if (fabrolia$portalPending && !(self instanceof ServerPlayer)
                && !com.axalotl.fabrolia.common.regions.NetherPortalTransfers.isResolvingSource(self)) {
            // Once vanilla's portal transfer wins the serial order, later
            // gameplay kill/discard attempts cannot consume the old source.
            // Destructive gameplay entry points must reject the reservation
            // before damage, inventory and drop effects. This final removal gate
            // also protects direct kill/discard calls.
            if (reason == Entity.RemovalReason.KILLED
                    || reason == Entity.RemovalReason.DISCARDED) {
                return;
            }
            // Logout saves the pearl before removing it; a teleport by somebody else has copied
            // the entity. A cancelled attempt can still pin the source while its worker unwinds;
            // only these removals may proceed.
            boolean leaving = reason == Entity.RemovalReason.UNLOADED_WITH_PLAYER
                    || reason == Entity.RemovalReason.UNLOADED_TO_CHUNK
                    || reason == Entity.RemovalReason.CHANGED_DIMENSION;
            boolean cancelled = leaving
                    && com.axalotl.fabrolia.common.regions.NetherPortalTransfers.cancelForUnload(self);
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
        fabrolia$withPlayerLifecycleLease(
                com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                        .LifecycleMutationKind.HARD_EXIT,
                new Entity[]{self}, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call(reason);
            }
            return null;
        });
    }

    /**
     * A queued portal source is no longer a collision participant in vanilla.
     * Its independently indexed passengers also reach this generic push path.
     * Exclude both endpoints' reserved roots without reserving the passengers
     * themselves; the exact resolver remains permitted to complete the transfer.
     */
    @WrapMethod(method = "push(Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$skipPortalReservedPush(
            Entity other, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        if (com.axalotl.fabrolia.common.regions.NetherPortalTransfers.isSourceMutationBlocked(self)
                || com.axalotl.fabrolia.common.regions.NetherPortalTransfers.isSourceMutationBlocked(other)
                || com.axalotl.fabrolia.common.regions.NetherPortalTransfers.isSourceMutationBlocked(self.getRootVehicle())
                || com.axalotl.fabrolia.common.regions.NetherPortalTransfers.isSourceMutationBlocked(other.getRootVehicle())) {
            return;
        }
        original.call(other);
    }

    @WrapMethod(method = "addPassenger(Lnet/minecraft/world/entity/Entity;)V")
    private void addPassenger(Entity passenger, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        Entity[] participants = new Entity[]{self, passenger};
        fabrolia$withPlayerLifecycleLease(
                com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                        .LifecycleMutationKind.SOFT_HANDOFF,
                participants, () -> {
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
        fabrolia$withPlayerLifecycleLease(
                com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                        .LifecycleMutationKind.SOFT_HANDOFF,
                participants, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call(passenger);
            }
            return null;
        });
    }

    @WrapMethod(method = "ejectPassengers()V")
    private void ejectPassengers(Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        fabrolia$withPlayerLifecycleLease(
                com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                        .LifecycleMutationKind.SOFT_HANDOFF,
                new Entity[]{self}, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call();
            }
            return null;
        });
    }

    @WrapMethod(method = "startRiding(Lnet/minecraft/world/entity/Entity;ZZ)Z")
    private boolean startRiding(Entity entityToRide, boolean force, boolean sendEventAndTriggers, Operation<Boolean> original) {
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
                com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                        .LifecycleMutationKind.SOFT_HANDOFF,
                participants, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                return original.call(entityToRide, force, sendEventAndTriggers);
            }
        }));
    }

    /**
     * An entity of another island is moved by Main. So is a vehicle that leaves the dimension with a
     * player aboard: its passengers go first, each in a teleport of its own, and mount the copy there.
     */
    @WrapMethod(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)"
            + "Lnet/minecraft/world/entity/Entity;")
    private Entity fabrolia$teleportOnMain(net.minecraft.world.level.portal.TeleportTransition transition,
                                           Operation<Entity> original) {
        Entity self = (Entity) (Object) this;
        if (IslandMainCall.inIslandTick() && (ForeignEntityEffects.isForeign(self)
                || transition.newLevel() != self.level() && ForeignEntityEffects.carriesPlayer(self))) {
            return IslandMainCall.call("an entity's teleport", () -> fabrolia$teleport(transition, original), () -> null);
        }
        return fabrolia$teleport(transition, original);
    }

    /**
     * A crossing that still waits for its Nether side gives way to a teleport by a command or a mod: in vanilla the
     * entity has crossed within its tick, and the later teleport decides where it is. The crossing's own is exempt.
     */
    @Unique
    private Entity fabrolia$teleport(net.minecraft.world.level.portal.TeleportTransition transition,
                                     Operation<Entity> original) {
        if (fabrolia$portalPending) {
            com.axalotl.fabrolia.common.regions.NetherPortalTransfers.cancelForTeleport((Entity) (Object) this);
        }
        return original.call(transition);
    }

    /** Saved before it has crossed: after a restart it has to be able to. */
    @ModifyExpressionValue(method = "saveWithoutId", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/entity/Entity;portalCooldown:I", opcode = Opcodes.GETFIELD))
    private int fabrolia$saveCooldownOfWaitingEntity(int cooldown) {
        return fabrolia$portalPending ? com.axalotl.fabrolia.common.regions.NetherPortalTransfers
                .cooldownBeforeCrossing((Entity) (Object) this, cooldown) : cooldown;
    }

    @WrapMethod(method = "teleportTo(DDD)V")
    private void fabrolia$moveOnMain(double x, double y, double z, Operation<Void> original) {
        if (ForeignEntityEffects.isForeign((Entity) (Object) this)) {
            IslandMainCall.run("an entity's teleport", () -> original.call(x, y, z));
            return;
        }
        original.call(x, y, z);
    }

    /**
     * VEHICLE-SPOOF GUARD (2026-08-06 minecart-passenger separation fix):
     * vanilla {@code Entity.baseTick} dismounts a passenger whose vehicle
     * {@code isRemoved()}. Under the deferred portal transfer the source
     * vehicle only LOOKS removed on the submitting worker (the
     * {@link #fabrolia$removedWhileDeparted} spoof) while main is still
     * carrying its riders through the teleport — and vanilla itself removes
     * the source vehicle only AFTER the passenger recursion. Reading the
     * spoof as real removal dismounted the passenger mid-handoff: the cart
     * arrived alone, the mob stayed behind (or followed on its own slow
     * portal timer), and it lost {@code requiresCustomPersistence}'s
     * isPassenger protection on arrival. Report the real removal state for
     * this check: a spoofed reading has no {@code RemovalReason}; a genuine
     * removal always carries one.
     */
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "baseTick",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;isRemoved()Z"))
    private boolean fabrolia$baseTickVehicleRealRemoval(Entity vehicle, Operation<Boolean> original) {
        boolean removed = original.call(vehicle);
        if (removed && vehicle.getRemovalReason() == null
                && vehicle instanceof ParallelProcessor.TickGuard tg
                && tg.fabrolia$isPortalPending()) {
            return false;
        }
        return removed;
    }

    /**
     * The end of the tick in which a leashed mob enters a Nether portal. In vanilla the mob has left with its leash by
     * then, and the leash holds again if the player follows within five seconds. Here it still has it while its
     * transfer waits, and it counts as removed: the leash broke, and the lead fell into the portal.
     */
    @com.llamalad7.mixinextras.injector.v2.WrapWithCondition(method = "baseTick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Leashable;tickLeash("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;)V"))
    private boolean fabrolia$departedMobTakesItsLeashAlong(ServerLevel level, Entity mob) {
        return !fabrolia$portalPending;
    }

    /**
     * The fire of an entity that has just entered a Nether portal goes on at its copy, with the ticks it had at the
     * portal as in vanilla. The entity itself can no longer be hurt, so a hit due in this tick would be lost.
     */
    @com.llamalad7.mixinextras.injector.v2.WrapWithCondition(method = "baseTick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;setRemainingFireTicks(I)V"))
    private boolean fabrolia$departedEntityTakesItsFireAlong(Entity self, int ticks) {
        return !fabrolia$portalPending || self instanceof ServerPlayer;
    }

    /**
     * The air of an entity that has just entered a Nether portal goes on at its copy, too. A fish, squid, axolotl or
     * nautilus gets its full air back in every tick in which it does not count as alive, and this one counts as
     * removed. It could live on land for ever by going through a portal now and then.
     */
    @WrapMethod(method = "setAirSupply")
    private void fabrolia$departedEntityTakesItsAirAlong(int supply, Operation<Void> original) {
        if (fabrolia$portalPending && !((Object) this instanceof ServerPlayer)
                && com.axalotl.fabrolia.common.regions.NetherPortalTransfers.hasDepartedThisTick(this)) return;
        original.call(supply);
    }

    @WrapMethod(method = "removeVehicle()V")
    private void removeVehicle(Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        Entity[] participants = new Entity[]{self};
        fabrolia$withPlayerLifecycleLease(
                com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                        .LifecycleMutationKind.SOFT_HANDOFF,
                participants, () -> {
            synchronized (FabroliaLocks.entityLock(fabrolia$lock)) {
                original.call();
            }
            return null;
        });
    }

    /** Same-level teleport under all island claims: re-key the region index at
     *  once (RegionScheduler.reindexTeleportedTree). */
    @Inject(method = "teleportSetPosition(Lnet/minecraft/world/entity/PositionMoveRotation;"
            + "Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V",
            at = @At("TAIL"), require = 1)
    private void fabrolia$reindexTeleported(net.minecraft.world.entity.PositionMoveRotation from,
                                            net.minecraft.world.entity.PositionMoveRotation to,
                                            java.util.Set<net.minecraft.world.entity.Relative> relatives,
                                            CallbackInfo ci) {
        RegionScheduler.reindexTeleportedTree((Entity) (Object) this);
    }
}

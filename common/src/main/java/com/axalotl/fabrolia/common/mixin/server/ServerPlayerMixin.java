package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementCacheContext;
import com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet;
import com.axalotl.fabrolia.common.parallelised.utils.PearlLoadRecovery;
import com.axalotl.fabrolia.common.parallelised.utils.PearlLogoutSaveCapture;
import com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess;
import com.axalotl.fabrolia.common.parallelised.utils.PearlRegistration;
import com.axalotl.fabrolia.common.parallelised.utils.PlayerDimensionTransition;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerAccess;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.ClockTrace;
import com.axalotl.fabrolia.common.regions.FabroliaLocks;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.IslandPendingPairing;
import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.PearlLandings;
import com.axalotl.fabrolia.common.regions.PlayerRemoteState;
import com.axalotl.fabrolia.common.regions.PlayerTickPhaseStamp;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.VanillaOutcome;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.authlib.GameProfile;
import java.util.Collection;
import java.util.EnumMap;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityProcessor;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.nautilus.AbstractNautilus;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin extends Player implements
        com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess,
        PlayerTickPhaseStamp,
        AsyncIslandPlayerAccess,
        IslandPendingPairing.Source,
        ConcurrentIdentitySet.Keyed,
        com.axalotl.fabrolia.common.regions.PlayerRemoteState.Access {
    public ServerPlayerMixin(Level level, GameProfile gameProfile) {
        super(level, gameProfile);
    }

    @Unique
    private volatile ConcurrentIdentitySet.IdentityKey<?> fabrolia$trackingKey;

    @Override
    public ConcurrentIdentitySet.IdentityKey<?> fabrolia$identityKey() {
        // Racing first lookups construct equivalent immutable keys.
        var key = fabrolia$trackingKey;
        if (key == null) fabrolia$trackingKey = key = new ConcurrentIdentitySet.IdentityKey<>(this);
        return key;
    }

    @Unique
    private volatile IslandPendingPairing fabrolia$present;

    @Override
    public IslandPendingPairing fabrolia$presentPairing() {
        var player = (ServerPlayer) (Object) this;
        var listener = player.connection;
        var intent = this.fabrolia$present;
        if (intent == null || intent.listener() != listener) {
            this.fabrolia$present = intent = new IslandPendingPairing(
                    player, listener, IslandPendingPairing.Intent.PRESENT);
        }
        return intent;
    }

    @Shadow
    @Final
    @Mutable
    private Set<ThrownEnderpearl> enderPearls;

    /** Published when PlayerList replaces this lifecycle object; volatile for foreign pearl workers, which may still
     *  hold the old object. */
    @Unique
    private volatile ServerPlayer fabrolia$pearlSessionSuccessor;

    /** Written before successor publication so pearl workers see the old live/dead state without a racy read. */
    @Unique
    private volatile boolean fabrolia$pearlSessionReplacementWasLive;

    /** Written only while the shared entity lifecycle lease is held. */
    @Unique
    private volatile long fabrolia$playerLifecycleEpoch;

    @Unique
    private final AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState =
            new AsyncIslandPlayerTicks.PlayerState();

    @Override
    public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() {
        return fabrolia$asyncIslandPlayerState;
    }

    @Override
    public long fabrolia$playerLifecycleEpoch() {
        return fabrolia$playerLifecycleEpoch;
    }

    @Override
    public void fabrolia$bumpPlayerLifecycleEpoch() {
        fabrolia$playerLifecycleEpoch++;
    }

    /** Last valid menu anchor (PlayerRemoteState); volatile because island admission reads it before the turn. */
    @Unique
    private volatile PlayerRemoteState.MenuAnchor fabrolia$menuAnchor;

    @Override
    public PlayerRemoteState.MenuAnchor fabrolia$menuAnchor() {
        return fabrolia$menuAnchor;
    }

    /** What the running openMenu call was given. */
    @Unique
    private MenuProvider fabrolia$menuProvider;

    /** A mod can open the menu of a block in another island (PlayerRemoteState, remote menus). */
    @WrapMethod(method = "openMenu(Lnet/minecraft/world/MenuProvider;)Ljava/util/OptionalInt;")
    private OptionalInt fabrolia$openMenuWhereItsBlockIsHeld(
            MenuProvider provider, Operation<OptionalInt> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        ForeignMainWork.changes(self);
        if (ForeignEntityEffects.isForeign(self)) {
            return IslandMainCall.call("a menu of a distant player", () -> self.openMenu(provider),
                    OptionalInt::empty);
        }
        if (PlayerRemoteState.opensLater(self, provider)) {
            return OptionalInt.empty();
        }
        var outer = fabrolia$menuProvider;
        fabrolia$menuProvider = provider;
        try {
            return original.call(provider);
        } finally {
            fabrolia$menuProvider = outer;
        }
    }

    /** A mount menu first closes the open one, which may belong to another island. */
    @WrapMethod(method = "openHorseInventory")
    private void fabrolia$openHorseMenuWhereTheOpenOneIsHeld(AbstractHorse horse, Container container,
                                                             Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (!PlayerRemoteState.opensLater(self, horse, () -> self.openHorseInventory(horse, container))) {
            original.call(horse, container);
        }
    }

    @WrapMethod(method = "openNautilusInventory")
    private void fabrolia$openNautilusMenuWhereTheOpenOneIsHeld(AbstractNautilus nautilus, Container container,
                                                                Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (!PlayerRemoteState.opensLater(self, nautilus, () -> self.openNautilusInventory(nautilus, container))) {
            original.call(nautilus, container);
        }
    }

    @Inject(method = "initMenu(Lnet/minecraft/world/inventory/AbstractContainerMenu;)V", at = @At("HEAD"))
    private void fabrolia$anchorOpenedMenu(AbstractContainerMenu menu, CallbackInfo ci) {
        fabrolia$menuAnchor = com.axalotl.fabrolia.common.regions.PlayerRemoteState.opened(
                (ServerPlayer) (Object) this, fabrolia$menuProvider, menu);
    }

    /** A passing stillValid re-anchors the menu at the validated position. */
    @WrapOperation(
            method = {"tick()V", "doTick()V"},
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/inventory/AbstractContainerMenu;"
                            + "stillValid(Lnet/minecraft/world/entity/player/Player;)Z"))
    private boolean fabrolia$anchorValidatedMenu(
            AbstractContainerMenu menu, Player player, Operation<Boolean> original) {
        boolean valid = original.call(menu, player);
        if (menu == this.inventoryMenu) return valid;
        if (valid) {
            fabrolia$menuAnchor = PlayerRemoteState.validated(
                    (ServerPlayer) (Object) this, fabrolia$menuAnchor, menu);
            return true;
        }
        var closing = PlayerRemoteState.closesOnMain(
                (ServerPlayer) (Object) this, fabrolia$menuAnchor, menu);
        if (closing == null) return false;
        fabrolia$menuAnchor = closing;
        return true;
    }

    @WrapMethod(method = "setCamera(Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$publishNetherCameraLink(Entity camera, Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (ForeignEntityEffects.isOutOfReach(self)) {
            IslandMainCall.run("a camera change", () -> NetherPortalPlayerAccess
                    .changeCamera(self, camera, () -> original.call(camera)));
            return;
        }
        NetherPortalPlayerAccess.changeCamera(self, camera, () -> original.call(camera));
    }

    /** The client must know the entity before the camera packet; vanilla's move just before has paired it. */
    @Inject(method = "setCamera(Lnet/minecraft/world/entity/Entity;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;"
                            + "send(Lnet/minecraft/network/protocol/Packet;)V"))
    private void fabrolia$pairCameraBeforeItsPacket(Entity camera, CallbackInfo ci) {
        IslandEntityTracking.pairAtOnce(((ServerPlayer) (Object) this).getCamera());
    }

    @Inject(method = "setServerLevel", at = @At("RETURN"))
    private void fabrolia$publishCameraLevel(ServerLevel level, CallbackInfo ci) {
        NetherPortalPlayerAccess.publishCamera((ServerPlayer) (Object) this);
    }

    /** 0=fresh, 1=inside PlayerList.remove, 2=completed. Guarded by entityLock(this). */
    @Unique
    private int fabrolia$playerListRemovalState;

    /** Guarded by entityLock(this); only Carpet's direct predecessor may consume it. */
    @Unique
    private boolean fabrolia$pearlHandoffSaveConsumed;

    /** Exact identities serialized by the current PlayerList.remove save; null until written. */
    @Unique
    private volatile Set<ThrownEnderpearl> fabrolia$pearlLogoutSnapshot;

    @Unique
    private final PearlLandings fabrolia$pearlLandings = new PearlLandings();

    @Override
    public PearlLandings fabrolia$pearlLandings() {
        return this.fabrolia$pearlLandings;
    }

    @Override
    public ServerPlayer fabrolia$pearlSessionSuccessor() {
        return this.fabrolia$pearlSessionSuccessor;
    }

    @Override
    public void fabrolia$publishPearlSessionSuccessor(ServerPlayer successor, boolean liveHandoff) {
        synchronized (FabroliaLocks.entityLock(this)) {
            // Preserve a live flag captured before ServerLevel force-removes the old player.
            this.fabrolia$pearlSessionReplacementWasLive = liveHandoff
                    || (this.fabrolia$pearlSessionSuccessor == successor
                        && this.fabrolia$pearlSessionReplacementWasLive);
            this.fabrolia$pearlSessionSuccessor = successor;
        }
    }

    @Override
    public boolean fabrolia$pearlSessionReplacementWasLive() {
        return this.fabrolia$pearlSessionReplacementWasLive;
    }

    @Override
    public boolean fabrolia$beginPlayerListRemoval() {
        synchronized (FabroliaLocks.entityLock(this)) {
            if (this.fabrolia$playerListRemovalState != 0) {
                return false;
            }
            this.fabrolia$playerListRemovalState = 1;
            return true;
        }
    }

    @Override
    public void fabrolia$finishPlayerListRemoval(boolean completed) {
        synchronized (FabroliaLocks.entityLock(this)) {
            this.fabrolia$playerListRemovalState = completed ? 2 : 0;
        }
    }

    @Override
    public boolean fabrolia$pearlHandoffSaveConsumed() {
        synchronized (FabroliaLocks.entityLock(this)) {
            return this.fabrolia$pearlHandoffSaveConsumed;
        }
    }

    @Override
    public boolean fabrolia$tryConsumePearlHandoffSave() {
        synchronized (FabroliaLocks.entityLock(this)) {
            if (this.fabrolia$pearlHandoffSaveConsumed) {
                return false;
            }
            this.fabrolia$pearlHandoffSaveConsumed = true;
            return true;
        }
    }

    @Override
    public void fabrolia$publishPearlLogoutSnapshot(Set<ThrownEnderpearl> savedPearls) {
        this.fabrolia$pearlLogoutSnapshot = savedPearls;
    }

    @Override
    public Set<ThrownEnderpearl> fabrolia$pearlLogoutSnapshot() {
        return this.fabrolia$pearlLogoutSnapshot;
    }

    /**
     * Foreign pearl workers mutate enderPearls concurrently with player saves, and staged
     * cross-dimension publication changes Entity.hashCode; identity hashing keeps keys stable.
     */
    @Inject(method = "<init>", at = @At("TAIL"))
    private void fabrolia$concurrentEnderPearlSet(CallbackInfo ci) {
        this.enderPearls =
                new com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet<>();
    }

    /**
     * Skip deserializing a playerdata pearl whose UUID is already live so it does not register
     * as an owner ghost before addWithUUID rejects it. The processor wrapper below catches
     * collisions visible only at addWithUUID (e.g. C2ME HIDDEN entities).
     */
    @Inject(method = "loadAndSpawnEnderPearl", at = @At("HEAD"), cancellable = true)
    private void fabrolia$reuseLoadedPearlByUuid(ValueInput input, CallbackInfo ci) {
        var dimension = input.read("ender_pearl_dimension", Level.RESOURCE_KEY_CODEC);
        var uuid = input.read("UUID", UUIDUtil.CODEC);
        EntityReference<Entity> ownerRef = EntityReference.read(input, "Owner");
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (dimension.isEmpty() || uuid.isEmpty() || ownerRef == null
                || !ownerRef.getUUID().equals(self.getUUID())) {
            return; // preserve vanilla's malformed-entry handling
        }
        ServerLevel savedLevel = self.level().getServer().getLevel(dimension.get());
        if (savedLevel == null) {
            return; // preserve vanilla's missing-level warning
        }
        Entity existing = PearlLoadRecovery
                        .loadedEntity(savedLevel, uuid.get());
        if (existing != null) {
            PearlLoadRecovery.preexisting(self, existing);
            ci.cancel();
            return;
        }
        // Adopt a pearl that already crossed a portal only when type and owner match.
        for (ServerLevel candidateLevel : self.level().getServer().getAllLevels()) {
            if (candidateLevel == savedLevel) continue;
            Entity candidate = PearlLoadRecovery.loadedEntity(candidateLevel, uuid.get());
            if (candidate != null && PearlLoadRecovery.migratedPreexisting(self, candidate)) {
                ci.cancel();
                return;
            }
        }
    }

    /** Detach a freshly deserialized pearl immediately if addWithUUID rejects it. */
    @WrapOperation(
            method = "loadAndSpawnEnderPearl",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/EntityType;loadEntityRecursive("
                            + "Lnet/minecraft/world/level/storage/ValueInput;"
                            + "Lnet/minecraft/world/level/Level;"
                            + "Lnet/minecraft/world/entity/EntitySpawnReason;"
                            + "Lnet/minecraft/world/entity/EntityProcessor;)"
                            + "Lnet/minecraft/world/entity/Entity;"))
    private net.minecraft.world.entity.Entity fabrolia$cleanRejectedPearlLoad(
            ValueInput input, Level level, EntitySpawnReason reason,
            EntityProcessor processor, Operation<Entity> original) {
        EntityProcessor guarded = candidate -> {
            NetherPortalTransfers.restorePearlDeparture(candidate, input);
            Entity accepted = processor.process(candidate);
            if (accepted == null && level instanceof ServerLevel serverLevel) {
                PearlLoadRecovery.rejected(serverLevel, candidate);
            }
            return accepted;
        };
        return original.call(input, level, reason, guarded);
    }

    @Unique
    private static final AtomicLong fabrolia$pearlHealLogNanos = new AtomicLong();

    @Unique
    private static final LongAdder fabrolia$pearlsHealed = new LongAdder();

    /** True iff vanilla's {@code ThrownEnderpearl.onRemoval} would have deregistered this pearl. Not for
     *  UNLOADED_WITH_PLAYER: those stay registered for the player's save. */
    @Unique
    private static boolean fabrolia$pearlNoLongerBelongs(ThrownEnderpearl pearl) {
        return PearlRegistration.noLongerBelongsToOwner(pearl.getRemovalReason());
    }

    /** Follows the volatile replacement chain without touching PlayerList's plain HashMap; bounded against cycles. */
    @Unique
    private static ServerPlayer fabrolia$latestPearlSession(ServerPlayer player) {
        ServerPlayer cursor = player;
        ServerPlayer slow = player;
        ServerPlayer fast = player;
        for (int hop = 0; hop < 8; hop++) {
            ServerPlayer next = ((PearlOwnerSessionAccess) cursor).fabrolia$pearlSessionSuccessor();
            if (next == null) {
                return cursor;
            }
            if (next == cursor) {
                return null;
            }
            cursor = next;

            slow = ((PearlOwnerSessionAccess) slow).fabrolia$pearlSessionSuccessor();
            fast = ((PearlOwnerSessionAccess) fast).fabrolia$pearlSessionSuccessor();
            if (fast != null) {
                fast = ((PearlOwnerSessionAccess) fast).fabrolia$pearlSessionSuccessor();
            }
            if (slow != null && fast != null && slow == fast) {
                return null;
            }
        }
        return null;
    }

    /**
     * Prevents a pearl tick from re-adding a pearl that concurrent removal already deregistered
     * (re-checks after insertion since setRemoved publishes the reason before onRemoval).
     */
    @WrapMethod(method = "registerEnderPearl")
    private void fabrolia$dontResurrectRemovedPearl(
            ThrownEnderpearl pearl, Operation<Void> original) {
        if (fabrolia$pearlNoLongerBelongs(pearl)) return;
        ServerPlayer self = (ServerPlayer) (Object) this;
        ServerPlayer published = fabrolia$latestPearlSession(self);
        if (published != null && published != self) {
            published.registerEnderPearl(pearl);
            return;
        }
        original.call(pearl);
        if (fabrolia$pearlNoLongerBelongs(pearl)) {
            this.enderPearls.remove(pearl);
            return;
        }
        ServerPlayer publishedAfter = fabrolia$latestPearlSession(self);
        if (publishedAfter != null && publishedAfter != self) {
            this.enderPearls.remove(pearl);
            publishedAfter.registerEnderPearl(pearl);
            return;
        }
    }

    /**
     * Replaces vanilla's {@code saveEnderPearls} loop so the liveness check stays adjacent to
     * {@code save}: vanilla's loop reads isRemoved() itself, and an island may remove a pearl after any
     * prune before it. Prunes stale entries while keeping {@code UNLOADED_WITH_PLAYER} untouched.
     */
    @WrapMethod(method = "saveEnderPearls")
    private void fabrolia$saveEnderPearlsAtomically(ValueOutput output, Operation<Void> original) {
        if (this.enderPearls.isEmpty()) return;
        // Fire-time advancement compares that exclude pearls skip cross-island serialization.
        if (AdvancementCacheContext.excludesEnderPearls()) return;

        int healed = 0;
        EnumMap<Entity.RemovalReason, Integer> byReason = null;
        ValueOutput.ValueOutputList list = null;

        var it = this.enderPearls.iterator();
        while (it.hasNext()) {
            var pearl = it.next();
            var reason = pearl.getRemovalReason();

            if (PearlRegistration.noLongerBelongsToOwner(reason)) {
                if (byReason == null) {
                    byReason = new EnumMap<>(Entity.RemovalReason.class);
                }
                byReason.merge(reason, 1, Integer::sum);
                it.remove();
                healed++;
                continue;
            }
            if (!PearlRegistration.serializable(reason)) {
                continue; // registered but not written (UNLOADED_WITH_PLAYER) — vanilla
            }
            // Read again right before the write: the pearl's island may have removed it.
            if (pearl.isRemoved()) continue;

            if (list == null) list = output.childrenList("ender_pearls");
            ValueOutput child = list.addChild();
            ResourceKey<Level> savedDimension = pearl.level().dimension();
            if (!pearl.save(child) || pearl.isRemoved()) {
                // Drop malformed or concurrently removed cross-dimension sources before recording.
                list.discardLast();
                continue;
            }
            child.store("ender_pearl_dimension", Level.RESOURCE_KEY_CODEC, savedDimension);
            PearlLogoutSaveCapture.record((ServerPlayer) (Object) this, pearl, child);
        }

        if (healed == 0) return;
        fabrolia$pearlsHealed.add(healed);
        long now = System.nanoTime();
        long last = fabrolia$pearlHealLogNanos.get();
        if (now - last > 300_000_000_000L && fabrolia$pearlHealLogNanos.compareAndSet(last, now)) {
            LoggerFactory.getLogger("Fabrolia-Pearl").warn(
                    "Dropped {} stale ender pearl registration(s) {} from {} that a concurrent "
                            + "removal failed to deregister ({} total this session). RUNTIME race "
                            + "(task #28), unrelated to the vanilla duplicate-UUID pearl behaviour "
                            + "seen at world/player LOAD. The saved pearl list is unaffected: "
                            + "vanilla never writes a removed pearl either.",
                    healed, byReason, this.getName().getString(), fabrolia$pearlsHealed.sum());
        }
    }

    @WrapMethod(method = "die(Lnet/minecraft/world/damagesource/DamageSource;)V")
    private void die(DamageSource source, Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        fabrolia$withPlayerLifecycleLease(
                RegionalPlayerEntityTicksV2.LifecycleMutationKind.DEATH,
                new Entity[]{self}, () -> {
            // Acquire the entity lease before the player monitor to prevent worker/main ABBA.
            synchronized (FabroliaLocks.entityLock(self)) {
                original.call(source);
            }
            return null;
        });
    }

    /** Turn accounting around ServerPlayer.tick; failures stay with vanilla's guardEntityTick. */
    @WrapMethod(method = "tick()V")
    private void fabrolia$accountPlayerTick(Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (ClockTrace.ENABLED) {
            ClockTrace.playerBody('E', self);
        }
        AsyncIslandPlayerTicks.markServerPlayerTickEntered(self);
        original.call();
    }

    /** Diagnostic only ({@code -Dfabrolia.debug.clockTrace}): where and when a player's doTick runs. */
    @Inject(method = "doTick()V", at = @At("HEAD"))
    private void fabrolia$traceDoTick(CallbackInfo ci) {
        if (ClockTrace.ENABLED) {
            ClockTrace.playerBody('D', (ServerPlayer) (Object) this);
        }
    }

    /** Damage dealt to this player by another island's tick. */
    @WrapMethod(method = "hurtServer")
    private boolean fabrolia$damageFromAnotherIsland(ServerLevel level, DamageSource source, float damage,
                                                    Operation<Boolean> original) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
            return original.call(level, source, damage);
        }
        return ForeignEntityEffects.apply((ServerPlayer) (Object) this, "damage to a distant player",
                () -> original.call(level, source, damage));
    }

    /** Game mode change from another island or mod thread. */
    @WrapMethod(method = "setGameMode")
    private boolean fabrolia$gameModeFromAnotherIsland(GameType mode, Operation<Boolean> original) {
        if (ForeignEntityEffects.isOutOfReach((ServerPlayer) (Object) this)) {
            return IslandMainCall.call("a game mode change", () -> original.call(mode), () -> false);
        }
        return original.call(mode);
    }

    /** Closing a menu returns items inside it. */
    @WrapMethod(method = {"closeContainer()V", "doCloseContainer()V"}, require = 2)
    private void fabrolia$closeMenuFromAnotherIsland(Operation<Void> original) {
        if (ForeignEntityEffects.isForeign((ServerPlayer) (Object) this)) {
            IslandMainCall.run("a menu of a distant player", () -> original.call());
            return;
        }
        original.call();
    }

    /** Routes positive experience grants from another island to Main (negative/set already read player fields). */
    @WrapMethod(method = {"giveExperiencePoints(I)V", "giveExperienceLevels(I)V"}, require = 2)
    private void fabrolia$experienceFromAnotherIsland(int amount, Operation<Void> original) {
        if (amount > 0 && ForeignEntityEffects.isForeign((ServerPlayer) (Object) this)) {
            IslandMainCall.run("a distant player's experience", () -> original.call(amount));
            return;
        }
        original.call(amount);
    }

    /** One call for all recipes since each queries the player's advancements. */
    @WrapMethod(method = {"awardRecipes(Ljava/util/Collection;)I", "resetRecipes(Ljava/util/Collection;)I"}, require = 2)
    private int fabrolia$recipesFromAnotherIsland(
            Collection<RecipeHolder<?>> recipes, Operation<Integer> original) {
        if (ForeignEntityEffects.isForeign((ServerPlayer) (Object) this)) {
            return IslandMainCall.call("a distant player's recipes", () -> original.call(recipes), () -> 0);
        }
        return original.call(recipes);
    }

    @WrapMethod(method = "startRiding(Lnet/minecraft/world/entity/Entity;ZZ)Z")
    private boolean fabrolia$publishMountedCamera(Entity vehicle, boolean force,
                                                 boolean sendEventAndTriggers, Operation<Boolean> original) {
        if (ForeignEntityEffects.eitherForeign((ServerPlayer) (Object) this, vehicle)) {
            return IslandMainCall.call("a ride",
                    () -> fabrolia$rideUnderLease(vehicle, force, sendEventAndTriggers, original), () -> false);
        }
        return fabrolia$rideUnderLease(vehicle, force, sendEventAndTriggers, original);
    }

    @Unique
    private boolean fabrolia$rideUnderLease(Entity vehicle, boolean force,
                                            boolean sendEventAndTriggers, Operation<Boolean> original) {
        return Boolean.TRUE.equals(fabrolia$withPlayerLifecycleLease(
                RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF,
                new Entity[]{(Entity) (Object) this, vehicle},
                () -> original.call(vehicle, force, sendEventAndTriggers)));
    }

    @WrapMethod(method = "removeVehicle()V")
    private void fabrolia$publishDismountedCamera(Operation<Void> original) {
        fabrolia$withPlayerLifecycleLease(
                RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF,
                new Entity[]{(Entity) (Object) this}, () -> {
                    original.call();
                    return null;
                });
    }

    @Unique
    private <T> T fabrolia$withPlayerLifecycleLease(
            RegionalPlayerEntityTicksV2.LifecycleMutationKind kind,
            Entity[] participants, Supplier<T> body) {
        RegionalPlayerEntityTicksV2.LifecycleLeaseScope scope =
                RegionalPlayerEntityTicksV2.beginLifecycleMutation(kind, participants);
        if (scope.belongsToMain()) {
            return IslandMainCall.call("a change of a player",
                    () -> fabrolia$withPlayerLifecycleLease(kind, participants, body), () -> null);
        }
        // Vanilla's callers (packets, commands, the player's tick) outlive a mod's exception.
        var outcome = new VanillaOutcome<T>();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(
                    () -> outcome.run(() -> NetherPortalPlayerAccess.withRidePublication(participants, body)));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        } finally {
            Throwable primary = failure;
            try {
                failure = scope.finish(primary);
            } catch (Throwable cleanup) {
                Throwable candidate = FailStops.mergeFailureCapped(primary, cleanup);
                failure = RegionScheduler.publishFatalAndSelectWinner(candidate);
            }
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
        return outcome.get();
    }

    /** Routes cross-dimension and out-of-reach player teleports to Main, which owns both levels' player lists. */
    @WrapMethod(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)"
            + "Lnet/minecraft/server/level/ServerPlayer;")
    private ServerPlayer fabrolia$teleportPlayer(
            TeleportTransition transition, Operation<ServerPlayer> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (IslandMainCall.inIslandTick() && transition.newLevel() != self.level()
                || ForeignEntityEffects.isOutOfReach(self)) {
            return IslandMainCall.call("a player's teleport",
                    () -> fabrolia$markPlayerDimensionTransition(transition, original), () -> self);
        }
        return fabrolia$markPlayerDimensionTransition(transition, original);
    }

    /** Publishes the cross-dimension lifecycle window to region entities; its synchronized set gives the
     *  happens-before edge that the player's plain removal fields lack. */
    @Unique
    private ServerPlayer fabrolia$markPlayerDimensionTransition(
            TeleportTransition transition, Operation<ServerPlayer> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        var mutationKind = transition.newLevel() == self.level()
                ? RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF
                : RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT;
        return fabrolia$withPlayerLifecycleLease(mutationKind, new Entity[]{self}, () -> {
            if (transition.newLevel() == self.level()) {
                return original.call(transition);
            }
            PlayerDimensionTransition.enter(self);
            var outcome = new VanillaOutcome<ServerPlayer>();
            Throwable failure = null;
            try {
                outcome.run(() -> original.call(transition));
            } catch (Throwable thrown) {
                // Select exact W while the marker and lifecycle lease still exclude successor ownership.
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            } finally {
                try {
                    PlayerDimensionTransition.exit(self);
                } catch (Throwable cleanup) {
                    Throwable candidate = FailStops.mergeFailureCapped(failure, cleanup);
                    failure = RegionScheduler.publishFatalAndSelectWinner(candidate);
                }
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
            return outcome.get();
        });
    }

    /** Respawn/shadow copy mutates both exact session objects from its first bytecode. */
    @WrapMethod(method = "restoreFrom(Lnet/minecraft/server/level/ServerPlayer;Z)V")
    private void fabrolia$leaseRestoreFrom(ServerPlayer oldPlayer, boolean alive,
                                           Operation<Void> original) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        fabrolia$withPlayerLifecycleLease(
                RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT,
                new Entity[]{self, oldPlayer}, () -> {
            original.call(oldPlayer, alive);
            return null;
        });
    }
}

package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet;
import com.axalotl.fabrolia.common.parallelised.utils.PearlLoadRecovery;
import com.axalotl.fabrolia.common.parallelised.utils.PearlLogoutSaveCapture;
import com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.CrossDimArrivals;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.IslandSaveGroup;
import com.axalotl.fabrolia.common.regions.ReconfigurationDeparture;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.VanillaOutcome;
import com.axalotl.fabrolia.common.save.SaveDurability;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Owner-safe player lifecycle and player-data saves: claims the player's island (or global fence
 * for join/remove/respawn) so NBT serialization and pearl handoff cannot race island ticks.
 */
@Mixin(PlayerList.class)
public abstract class PlayerListMixin {

    @Mutable @Shadow @Final private Map<UUID, ServerPlayer> playersByUUID;
    @Shadow @Final private MinecraftServer server;
    @Shadow @Final private List<ServerPlayer> players;
    @Mutable @Shadow @Final private Map<UUID, ServerStatsCounter> stats;
    @Mutable @Shadow @Final private Map<UUID, PlayerAdvancements> advancements;

    /** Make stats/advancements/UUID maps safe for concurrent island reads and fake-player construction. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$letIslandsLookUpPlayers(CallbackInfo ci) {
        this.stats = new ConcurrentHashMap<>(this.stats);
        this.advancements = new ConcurrentHashMap<>(this.advancements);
        // Vanilla allows null keys in lookup.
        this.playersByUUID = Collections.synchronizedMap(this.playersByUUID);
    }

    /** Avoid double-reading and saving two advancement files for a player and their first fake player. */
    @WrapMethod(method = "getPlayerAdvancements")
    private PlayerAdvancements fabrolia$readAdvancementsOnce(ServerPlayer player, Operation<PlayerAdvancements> original) {
        synchronized (this.advancements) {
            return original.call(player);
        }
    }

    @Unique private static final ConcurrentIdentitySet<ServerPlayer> fabrolia$activeRemovals =
            new ConcurrentIdentitySet<>();

    @Unique
    private static final class FabroliaRemovalContext {
        private static final ThreadLocal<ServerPlayer> CURRENT = new ThreadLocal<>();
    }

    @Unique
    private <T> T fabrolia$withPlayerLifecycleLease(Entity[] participants, Supplier<T> body) {
        var scope = RegionalPlayerEntityTicksV2.beginLifecycleMutation(
                RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT, participants);
        if (scope.belongsToMain()) {
            return IslandMainCall.call("a change of a player",
                    () -> fabrolia$withPlayerLifecycleLease(participants, body), () -> null);
        }
        // Vanilla's callers disconnect one player for a mod's exception.
        var outcome = new VanillaOutcome<T>();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(body));
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        try {
            failure = scope.finish(failure);
        } catch (Throwable cleanup) {
            failure = FailStops.publishMergedFailure(failure, cleanup);
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) IslandCommands.publishAndPropagate(failure);
        return outcome.get();
    }

    @WrapMethod(method = "placeNewPlayer(Lnet/minecraft/network/Connection;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/server/network/CommonListenerCookie;)V")
    private void fabrolia$leasePlayerSessionPublication(
            Connection connection, ServerPlayer player, CommonListenerCookie cookie, Operation<Void> original) {
        if (IslandMainCall.besideMain()) {
            IslandMainCall.run("a player's join", () -> fabrolia$placeUnderLease(connection, player, cookie, original));
            return;
        }
        fabrolia$placeUnderLease(connection, player, cookie, original);
    }

    @Unique
    private void fabrolia$placeUnderLease(
            Connection connection, ServerPlayer player, CommonListenerCookie cookie, Operation<Void> original) {
        ServerPlayer displaced = this.playersByUUID.get(player.getUUID());
        fabrolia$betweenIslandTicks("a player's login", () -> fabrolia$withPlayerLifecycleLease(
                new Entity[]{player, displaced}, () -> {
                    original.call(connection, player, cookie);
                    return null;
                }));
    }

    /** Fence join/respawn between island ticks even when the player has no active island lease: the world entered has
     *  running islands, and a respawn takes a charge from its anchor. */
    @Unique
    private <T> T fabrolia$betweenIslandTicks(String operation, Supplier<T> body) {
        if (!this.server.isSameThread() || !IslandCommands.requiresMainFence()) return body.get();
        AtomicReference<T> result = new AtomicReference<>();
        AsyncIslandPlayerTicks.runFencedMainMutation(operation, () -> result.set(body.get()));
        return result.get();
    }

    /** Publish replacement session and transfer live pearls at the playersByUUID linearization point. */
    @WrapOperation(method = "placeNewPlayer(Lnet/minecraft/network/Connection;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/server/network/CommonListenerCookie;)V",
            at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object fabrolia$publishPlayerSessionSuccessor(
            Map<?, ?> sessions, Object key, Object value, Operation<Object> original) {
        Object previous = original.call(sessions, key, value);
        if (previous instanceof ServerPlayer displaced
                && value instanceof ServerPlayer successor
                && displaced != successor) {
            boolean liveHandoff = displaced.isAlive() && !displaced.isDeadOrDying();
            ((PearlOwnerSessionAccess) displaced).fabrolia$publishPearlSessionSuccessor(successor, liveHandoff);
            // Now, not at the late remove: the successor could log out first and save an empty set.
            if (liveHandoff) {
                for (ThrownEnderpearl pearl : displaced.getEnderPearls()) {
                    if (!pearl.isRemoved()) successor.registerEnderPearl(pearl);
                }
            }
        }
        return previous;
    }

    @Unique
    private boolean fabrolia$isCurrentPlayerSession(ServerPlayer player, boolean consumeShadowSave) {
        ServerPlayer current = this.playersByUUID.get(player.getUUID());
        if (current == player) return true;
        var access = (PearlOwnerSessionAccess) player;
        if (fabrolia$activeRemovals.contains(player)
                && fabrolia$isDirectCarpetHandoff(player, current)
                && (consumeShadowSave
                    ? access.fabrolia$tryConsumePearlHandoffSave()
                    : !access.fabrolia$pearlHandoffSaveConsumed())) {
            return true;
        }
        PearlLoadRecovery.stalePlayerSave(player, current);
        return false;
    }

    /** Permit Carpet's /player shadow handoff where the fake replacement publishes before old remove(). */
    @Unique
    private static boolean fabrolia$isCarpetShadowSuccessor(ServerPlayer candidate) {
        if (candidate == null || !"carpet.patches.EntityPlayerMPFake".equals(candidate.getClass().getName())) {
            return false;
        }
        try {
            return candidate.getClass().getField("isAShadow").getBoolean(candidate);
        } catch (ReflectiveOperationException | SecurityException | LinkageError failure) {
            IslandCommands.publishAndPropagate(failure);
            return false;
        }
    }

    @Unique
    private static boolean fabrolia$isDirectCarpetHandoff(ServerPlayer predecessor, ServerPlayer successor) {
        if (!fabrolia$isCarpetShadowSuccessor(successor) || predecessor.isDeadOrDying()) return false;
        Entity.RemovalReason reason = predecessor.getRemovalReason();
        return (reason == null || reason == Entity.RemovalReason.DISCARDED)
                && ((PearlOwnerSessionAccess) predecessor).fabrolia$pearlSessionSuccessor() == successor;
    }

    /** Run each player object's removal at most once: a second save, its pearls cleared, would wipe the file. */
    @WrapMethod(method = "remove(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void fabrolia$onePlayerRemoval(ServerPlayer player, Operation<Void> original) {
        if (IslandMainCall.besideMain()) {
            IslandMainCall.run("a player's removal", () -> fabrolia$removeOnMain(player, original));
            return;
        }
        fabrolia$removeOnMain(player, original);
    }

    @Unique
    private void fabrolia$removeOnMain(ServerPlayer player, Operation<Void> original) {
        if (!this.server.isSameThread()) {
            if (!(Thread.currentThread() instanceof RegionWorkerThread)) {
                original.call(player);
                return;
            }
            IslandCommands.publishAndPropagate(
                    new IllegalStateException("PlayerList.remove entered outside physical Main"));
            return;
        }
        // Global fence makes saveEnderPearls -> UWP-removal atomic across all levels/islands.
        boolean tookFence = false;
        Throwable failure = null;
        try {
            tookFence = !IslandCommands.fenceWindowHeld()
                    && RegionScheduler.isActive()
                    && IslandCommands.quiesceAllExcept(null);
            // A logout has settled already; a mod's removal has not.
            ((PearlOwnerSessionAccess) player).fabrolia$pearlLandings().settle();
            fabrolia$removeSettled(player, original);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (tookFence) failure = IslandCommands.releaseAllExcept(failure);
        if (failure != null) IslandCommands.publishAndPropagate(failure);
    }

    @Unique
    private void fabrolia$removeSettled(ServerPlayer player, Operation<Void> original) {
        var lifecycle = RegionalPlayerEntityTicksV2.beginLifecycleMutation(
                RegionalPlayerEntityTicksV2.LifecycleMutationKind.HARD_EXIT, player);
        var access = (PearlOwnerSessionAccess) player;
        Throwable lifecycleFailure = null;
        boolean removalBegan = false;
        boolean activePublished = false;
        boolean contextPublished = false;
        ServerPlayer previousRemoval = null;
        boolean[] completed = new boolean[1];
        try {
            if (!access.fabrolia$beginPlayerListRemoval()) {
                PearlLoadRecovery.duplicatePlayerRemoval(player, this.playersByUUID.get(player.getUUID()));
            } else {
                removalBegan = true;
                fabrolia$activeRemovals.add(player);
                activePublished = true;
                previousRemoval = FabroliaRemovalContext.CURRENT.get();
                FabroliaRemovalContext.CURRENT.set(player);
                contextPublished = true;
                if (IslandCommands.fenceWindowHeld()) CrossDimArrivals.registerPendingPearls(player);
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    original.call(player);
                    completed[0] = true;
                });
            }
        } catch (Throwable thrown) {
            lifecycleFailure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (contextPublished) {
            try {
                if (previousRemoval == null) FabroliaRemovalContext.CURRENT.remove();
                else FabroliaRemovalContext.CURRENT.set(previousRemoval);
            } catch (Throwable cleanup) {
                lifecycleFailure = FailStops.publishMergedFailure(lifecycleFailure, cleanup);
            }
        }
        if (activePublished) {
            try {
                fabrolia$activeRemovals.remove(player);
            } catch (Throwable cleanup) {
                lifecycleFailure = FailStops.publishMergedFailure(lifecycleFailure, cleanup);
            }
        }
        if (removalBegan) {
            try {
                if (completed[0]) {
                    RegionScheduler.runSuccessBodyIfHealthy(() -> access.fabrolia$finishPlayerListRemoval(true));
                } else {
                    access.fabrolia$finishPlayerListRemoval(false);
                }
            } catch (Throwable cleanup) {
                lifecycleFailure = FailStops.publishMergedFailure(lifecycleFailure, cleanup);
            }
        }
        try {
            lifecycleFailure = lifecycle.finish(lifecycleFailure);
        } catch (Throwable cleanup) {
            lifecycleFailure = FailStops.publishMergedFailure(lifecycleFailure, cleanup);
        }
        if (lifecycleFailure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                lifecycleFailure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (lifecycleFailure != null) IslandCommands.publishAndPropagate(lifecycleFailure);
    }

    @WrapMethod(method = "respawn(Lnet/minecraft/server/level/ServerPlayer;ZLnet/minecraft/world/entity/Entity$RemovalReason;)Lnet/minecraft/server/level/ServerPlayer;")
    private ServerPlayer fabrolia$leasePlayerRespawn(
            ServerPlayer oldPlayer, boolean keepEverything, Entity.RemovalReason reason, Operation<ServerPlayer> original) {
        if (IslandMainCall.besideMain()) {
            return IslandMainCall.call("a player's respawn", () -> {
                ServerPlayer fresh = fabrolia$respawnUnderLease(oldPlayer, keepEverything, reason, original);
                // Vanilla leaves this to the caller, who gets to it only after Main has gone on.
                if (fresh.connection != null && fresh.connection.player == oldPlayer) fresh.connection.player = fresh;
                return fresh;
            }, () -> oldPlayer);
        }
        return fabrolia$respawnUnderLease(oldPlayer, keepEverything, reason, original);
    }

    @Unique
    private ServerPlayer fabrolia$respawnUnderLease(
            ServerPlayer oldPlayer, boolean keepEverything, Entity.RemovalReason reason, Operation<ServerPlayer> original) {
        return fabrolia$betweenIslandTicks("a player's respawn", () -> fabrolia$withPlayerLifecycleLease(
                new Entity[]{oldPlayer},
                () -> {
                    ServerPlayer fresh = original.call(oldPlayer, keepEverything, reason);
                    AsyncIslandPlayerTicks.noteRespawn(oldPlayer);
                    return fresh;
                }));
    }

    /**
     * Prevent stale/old-session removals from UWP-unloading canonical pearls already adopted by a
     * replacement session; normal logout unloads only the exact pearl set serialized into playerdata.
     */
    @WrapOperation(method = "remove(Lnet/minecraft/server/level/ServerPlayer;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;getEnderPearls()Ljava/util/Set;"))
    private Set<ThrownEnderpearl> fabrolia$staleSessionCannotUnloadCanonicalPearls(
            ServerPlayer removing, Operation<Set<ThrownEnderpearl>> original) {
        Set<ThrownEnderpearl> pearls = original.call(removing);
        ServerPlayer current = this.playersByUUID.get(removing.getUUID());
        if (current == removing) {
            Set<ThrownEnderpearl> saved = ((PearlOwnerSessionAccess) removing).fabrolia$pearlLogoutSnapshot();
            return saved == null ? Collections.emptySet() : saved;
        }
        // Vanilla unmaps the player after this loop, so null means a stale or mod removal, which may only unload
        // pearls that its own save wrote.
        if (current == null) {
            Set<ThrownEnderpearl> saved = ((PearlOwnerSessionAccess) removing).fabrolia$pearlLogoutSnapshot();
            if (saved == null) {
                PearlLoadRecovery.stalePlayerPearlRemoval(removing, null, 0);
                return Collections.emptySet();
            }
            return saved;
        }
        int handedOff = 0;
        if (current != null) {
            // Belt for mod-published replacements outside placeNewPlayer before UWP marks run.
            ((PearlOwnerSessionAccess) removing).fabrolia$publishPearlSessionSuccessor(current,
                    !removing.isDeadOrDying()
                            && (removing.getRemovalReason() == null
                                || removing.getRemovalReason() == Entity.RemovalReason.DISCARDED
                                || removing.getRemovalReason() == Entity.RemovalReason.UNLOADED_WITH_PLAYER));
            for (ThrownEnderpearl pearl : pearls) {
                if (!pearl.isRemoved()) {
                    current.registerEnderPearl(pearl);
                    handedOff++;
                }
            }
        }
        // Vanilla marks the returned set as unloaded next; the live pearls now belong to the successor.
        pearls.clear();
        PearlLoadRecovery.stalePlayerPearlRemoval(removing, current, handedOff);
        return Collections.emptySet();
    }

    /** Defer player file writes to AsyncSaveWriter and group island claim interest across the pass, so that no unit
     *  runs between two saves of one island's players. */
    @WrapMethod(method = "saveAll()V", require = 1, allow = 1)
    private void fabrolia$deferPlayerFileWrites(Operation<Void> original) {
        if (IslandMainCall.inIslandTick()) {
            IslandMainCall.run("a save", () -> fabrolia$deferPlayerFileWrites(original));
            return;
        }
        if (fabrolia$runOnMainForForeignThread("saveAll", () -> ((PlayerList) (Object) this).saveAll())) {
            return;
        }
        SaveDurability.runDeferred(() -> {
            IslandSaveGroup group = RegionalPlayerEntityTicksV2.isPhysicalServerThread(this.server)
                    ? IslandSaveGroup.open(this.players, player -> fabrolia$saveClaimOwner(player))
                    : null;
            if (group == null) {
                original.call();
                return;
            }
            Throwable failure = null;
            try {
                original.call();
            } catch (Throwable thrown) {
                failure = thrown;
            }
            failure = group.close(failure);
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        });
    }

    @Unique
    private static IslandRegistry.PIsland fabrolia$saveClaimOwner(ServerPlayer player) {
        if (!(player.level() instanceof ServerLevel sl)) return null;
        RegionizedServer rs = RegionScheduler.forLevel(sl);
        if (rs == null || !rs.asyncActive || rs.currentThreadHoldsAllClaims()) return null;
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(player.chunkPosition().pack());
        return owner == null || IslandCommands.mainHolds(owner) ? null : owner;
    }

    /** Hand non-Main, non-worker mod thread saves to the server thread (bounded wait) so claims stay on Main. */
    @Unique
    private boolean fabrolia$runOnMainForForeignThread(String what, Runnable body) {
        if (!RegionScheduler.isActive()
                || Thread.currentThread() instanceof com.axalotl.fabrolia.common.regions.RegionWorkerThread
                || RegionalPlayerEntityTicksV2.isPhysicalServerThread(this.server)
                || !this.server.isRunning()) {
            return false;
        }
        CompletableFuture<Void> done = this.server.submit(body);
        try {
            done.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            LoggerFactory.getLogger("Fabrolia-Save").warn(
                    "[save] PlayerList.{} from thread '{}' handed to the server thread did not finish within 30 s;"
                            + " it stays queued there", what, Thread.currentThread().getName());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause() != null ? failed.getCause() : failed;
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException(cause);
        }
        if (!FABROLIA$FOREIGN_SAVE_LOGGED.getAndSet(true)) {
            LoggerFactory.getLogger("Fabrolia-Save").info(
                    "[save] PlayerList.{} called from thread '{}' runs on the server thread (logged once)",
                    what, Thread.currentThread().getName());
        }
        return true;
    }

    @Unique
    private static final java.util.concurrent.atomic.AtomicBoolean FABROLIA$FOREIGN_SAVE_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    @WrapMethod(method = "save(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void fabrolia$ownerSafePlayerSave(ServerPlayer player, Operation<Void> original) {
        if (IslandMainCall.inIslandTick()) {
            IslandMainCall.run("a save", () -> fabrolia$ownerSafePlayerSave(player, original));
            return;
        }
        if (fabrolia$runOnMainForForeignThread("save", () -> fabrolia$ownerSafePlayerSave(player, original))) {
            return;
        }
        // Outside saveAll the files are on disk when save returns, as in vanilla: waited for after the claim is gone.
        SaveDurability.Batch batch = SaveDurability.openBatch(FabroliaRemovalContext.CURRENT.get() == player);
        try {
            fabrolia$ownerSafePlayerSaveBody(player, original);
        } finally {
            batch.close();
        }
        batch.awaitDurable();
    }

    @Unique
    private void fabrolia$ownerSafePlayerSaveBody(ServerPlayer player, Operation<Void> original) {
        // A stale session's save would replace the current file, saved pearls included.
        if (!fabrolia$isCurrentPlayerSession(player, false)) return;
        if (player.level() instanceof ServerLevel sl) {
            RegionizedServer rs = RegionScheduler.forLevel(sl);
            if (rs != null && rs.asyncActive && !rs.currentThreadHoldsAllClaims()) {
                IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(player.chunkPosition().pack());
                if (owner != null) {
                    boolean release = IslandCommands.mainClaimScoped(owner);
                    var outcome = new VanillaOutcome<Void>();
                    Throwable failure = null;
                    try {
                        // Revalidate session after claim wait so an old player cannot overwrite a new login.
                        RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(() -> {
                            if (fabrolia$isCurrentPlayerSession(player, true)) {
                                fabrolia$writePlayerAndCaptureLogoutPearls(player, original);
                            }
                        }));
                    } catch (Throwable thrown) {
                        failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                    }
                    if (release) {
                        try {
                            IslandCommands.mainRelease(owner);
                        } catch (Throwable cleanup) {
                            failure = FailStops.publishMergedFailure(failure, cleanup);
                        }
                    }
                    if (failure == null) {
                        try {
                            RegionScheduler.commitSuccessIfHealthy(() -> {});
                        } catch (Throwable peerFailure) {
                            failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
                        }
                    }
                    if (failure != null) IslandCommands.publishAndPropagate(failure);
                    outcome.get();
                    return;
                }
            }
        }
        if (fabrolia$isCurrentPlayerSession(player, true)) {
            VanillaOutcome.runIfHealthy(() -> fabrolia$writePlayerAndCaptureLogoutPearls(player, original));
        }
    }

    @Unique
    private static void fabrolia$writePlayerAndCaptureLogoutPearls(ServerPlayer player, Operation<Void> original) {
        if (FabroliaRemovalContext.CURRENT.get() != player) {
            VanillaOutcome.runIfHealthy(() -> original.call(player));
            return;
        }
        var frame = PearlLogoutSaveCapture.begin(player);
        boolean succeeded = false;
        var outcome = new VanillaOutcome<Void>();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(() -> original.call(player)));
            succeeded = outcome.failure() == null;
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        Set<ThrownEnderpearl> snapshot = null;
        try {
            snapshot = PearlLogoutSaveCapture.finish(frame, succeeded);
        } catch (Throwable cleanup) {
            failure = FailStops.publishMergedFailure(failure, cleanup);
        }
        if (failure == null && succeeded) {
            try {
                Set<ThrownEnderpearl> committedSnapshot = snapshot;
                RegionScheduler.commitSuccessIfHealthy(() ->
                        ((PearlOwnerSessionAccess) player).fabrolia$publishPearlLogoutSnapshot(committedSnapshot));
            } catch (Throwable publicationFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(publicationFailure);
            }
        }
        if (failure != null) IslandCommands.publishAndPropagate(failure);
        outcome.get();
    }

    /** Settle parked player reconfigurations at server stop before players are removed. */
    @Inject(method = "removeAllForShutdown", at = @At("HEAD"), require = 1, allow = 1)
    private void fabrolia$settleReconfigurationsAtStop(CallbackInfo ci) {
        try {
            ReconfigurationDeparture.settleAtServerStop(this.server);
        } catch (Throwable failure) {
            LoggerFactory.getLogger("Fabrolia-Reconfiguration")
                    .error("Settling parked player reconfigurations at server stop failed", failure);
        }
    }
}

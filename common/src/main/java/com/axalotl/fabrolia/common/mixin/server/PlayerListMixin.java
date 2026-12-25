package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.ServerStatsCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A2 deadline drive — owner-safe PLAYER DATA saves. playerdata NBT is
 * serialized from the LIVE entity (disconnect, autosave saveAll); with async
 * islands the player's island may be mid-unit — a concurrent tick while
 * saveWithoutId walks inventories/vehicles would tear the NBT. Take the owning
 * island's unit claim for the serialization (blocking: a player save MUST
 * happen; bounded by one unit ≈ tens of ms worst case, and the claim window
 * between units makes the spin rare). Inside a main quiesce window main
 * already holds every claim — proceed directly.
 */
@Mixin(PlayerList.class)
public abstract class PlayerListMixin {

    @Mutable @Shadow @Final
    private Map<UUID, ServerPlayer> playersByUUID;

    @Shadow @Final
    private net.minecraft.server.MinecraftServer server;

    @Shadow @Final
    private java.util.List<ServerPlayer> players;

    @Mutable @Shadow @Final
    private Map<UUID, ServerStatsCounter> stats;

    @Mutable @Shadow @Final
    private Map<UUID, PlayerAdvancements> advancements;

    /**
     * A mod's machine makes its fake player in an island's tick, and the constructor of a player looks up both files.
     * An island also looks for the owner of a mob or machine while Main lets somebody join.
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$letIslandsLookUpPlayers(CallbackInfo ci) {
        this.stats = new ConcurrentHashMap<>(this.stats);
        this.advancements = new ConcurrentHashMap<>(this.advancements);
        // Vanilla answers a null id.
        this.playersByUUID = java.util.Collections.synchronizedMap(this.playersByUUID);
    }

    /** Vanilla looks, reads the file and stores: a player and their first fake player would save two versions. */
    @WrapMethod(method = "getPlayerAdvancements")
    private PlayerAdvancements fabrolia$readAdvancementsOnce(ServerPlayer player, Operation<PlayerAdvancements> original) {
        synchronized (this.advancements) {
            return original.call(player);
        }
    }

    @org.spongepowered.asm.mixin.Unique
    private static final com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet<ServerPlayer>
            fabrolia$activeRemovals =
            new com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet<>();

    @org.spongepowered.asm.mixin.Unique
    private static final class FabroliaRemovalContext {
        private static final ThreadLocal<ServerPlayer> CURRENT = new ThreadLocal<>();
    }

    @org.spongepowered.asm.mixin.Unique
    private <T> T fabrolia$withPlayerLifecycleLease(
            net.minecraft.world.entity.Entity[] participants,
            java.util.function.Supplier<T> body) {
        var scope = com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                .beginLifecycleMutation(
                        com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                                .LifecycleMutationKind.HARD_EXIT,
                        participants);
        if (scope.belongsToMain()) {
            return IslandMainCall.call("a change of a player",
                    () -> fabrolia$withPlayerLifecycleLease(participants, body), () -> null);
        }
        // Vanilla's callers (login, packets) disconnect one player for another mod's exception.
        var outcome = new com.axalotl.fabrolia.common.regions.VanillaOutcome<T>();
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
                // Scope release is mandatory cleanup.  Its normal return still
                // needs a fixed success-vs-W linearization edge.
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) {
            com.axalotl.fabrolia.common.regions.IslandCommands.publishAndPropagate(failure);
        }
        return outcome.get();
    }

    @WrapMethod(method = "placeNewPlayer(Lnet/minecraft/network/Connection;"
            + "Lnet/minecraft/server/level/ServerPlayer;"
            + "Lnet/minecraft/server/network/CommonListenerCookie;)V")
    private void fabrolia$leasePlayerSessionPublication(
            net.minecraft.network.Connection connection, ServerPlayer player,
            net.minecraft.server.network.CommonListenerCookie cookie,
            Operation<Void> original) {
        if (IslandMainCall.besideMain()) {
            // A mod's fake player.
            IslandMainCall.run("a player's join", () -> fabrolia$placeUnderLease(connection, player, cookie, original));
            return;
        }
        fabrolia$placeUnderLease(connection, player, cookie, original);
    }

    @org.spongepowered.asm.mixin.Unique
    private void fabrolia$placeUnderLease(
            net.minecraft.network.Connection connection, ServerPlayer player,
            net.minecraft.server.network.CommonListenerCookie cookie,
            Operation<Void> original) {
        ServerPlayer displaced = this.playersByUUID.get(player.getUUID());
        fabrolia$betweenIslandTicks("a player's login", () -> fabrolia$withPlayerLifecycleLease(
                new net.minecraft.world.entity.Entity[]{player, displaced}, () -> {
                    original.call(connection, player, cookie);
                    return null;
                }));
    }

    /**
     * The lease below stops the islands only for a player that one of them ticks. Somebody who logs in, lies dead or
     * comes from the credits belongs to none, and yet enters a world whose islands run: a respawn also takes a charge
     * from the anchor.
     */
    @org.spongepowered.asm.mixin.Unique
    private <T> T fabrolia$betweenIslandTicks(String operation, java.util.function.Supplier<T> body) {
        if (!this.server.isSameThread()
                || !com.axalotl.fabrolia.common.regions.IslandCommands.requiresMainFence()) return body.get();
        java.util.concurrent.atomic.AtomicReference<T> result = new java.util.concurrent.atomic.AtomicReference<>();
        AsyncIslandPlayerTicks.runFencedMainMutation(operation, () -> result.set(body.get()));
        return result.get();
    }

    /**
     * Publish replacement identity at the exact playersByUUID linearization
     * point. A pearl worker may have resolved the displaced object just before
     * this put and use it only later, after PlayerList.remove marks it UWP.
     * The successor field is volatile, unlike the vanilla HashMap.
     */
    @WrapOperation(method = "placeNewPlayer(Lnet/minecraft/network/Connection;"
            + "Lnet/minecraft/server/level/ServerPlayer;"
            + "Lnet/minecraft/server/network/CommonListenerCookie;)V",
            at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
            target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object fabrolia$publishPlayerSessionSuccessor(
            Map<?, ?> sessions, Object key, Object value, Operation<Object> original) {
        Object previous = original.call(sessions, key, value);
        if (previous instanceof ServerPlayer displaced
                && value instanceof ServerPlayer successor
                && displaced != successor) {
            boolean liveHandoff = displaced.isAlive() && !displaced.isDeadOrDying();
            ((com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess) displaced)
                    .fabrolia$publishPearlSessionSuccessor(successor, liveHandoff);
            // Publish the existing live registry immediately. Waiting for the
            // displaced connection's late remove leaves an owner-wide window
            // in which the successor can log out and save an empty set.
            if (liveHandoff) {
                for (ThrownEnderpearl pearl : displaced.getEnderPearls()) {
                    if (!pearl.isRemoved()) {
                        successor.registerEnderPearl(pearl);
                    }
                }
            }
        }
        return previous;
    }

    @org.spongepowered.asm.mixin.Unique
    private boolean fabrolia$isCurrentPlayerSession(
            ServerPlayer player, boolean consumeShadowSave) {
        ServerPlayer current = this.playersByUUID.get(player.getUUID());
        if (current == player) {
            return true;
        }
        var access = (com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess) player;
        if (fabrolia$activeRemovals.contains(player)
                && fabrolia$isDirectCarpetHandoff(player, current)
                && (consumeShadowSave
                    ? access.fabrolia$tryConsumePearlHandoffSave()
                    : !access.fabrolia$pearlHandoffSaveConsumed())) {
            return true;
        }
        com.axalotl.fabrolia.common.parallelised.utils.PearlLoadRecovery
                .stalePlayerSave(player, current);
        return false;
    }

    /** Carpet's /player shadow publishes the fake replacement before the old
     * connection's normal PlayerList.remove arrives. That old save is the
     * intended handoff, not a stale-session overwrite. Keep the exception
     * exact and optional-mod-safe instead of accepting every fake/offline
     * player with the same UUID. */
    @org.spongepowered.asm.mixin.Unique
    private static boolean fabrolia$isCarpetShadowSuccessor(ServerPlayer candidate) {
        if (candidate == null
                || !"carpet.patches.EntityPlayerMPFake".equals(candidate.getClass().getName())) {
            return false;
        }
        try {
            return candidate.getClass().getField("isAShadow").getBoolean(candidate);
        } catch (ReflectiveOperationException | SecurityException | LinkageError failure) {
            com.axalotl.fabrolia.common.regions.IslandCommands
                    .publishAndPropagate(failure);
            return false;
        }
    }

    @org.spongepowered.asm.mixin.Unique
    private static boolean fabrolia$isDirectCarpetHandoff(
            ServerPlayer predecessor, ServerPlayer successor) {
        if (!fabrolia$isCarpetShadowSuccessor(successor)
                || predecessor.isDeadOrDying()) {
            return false;
        }
        net.minecraft.world.entity.Entity.RemovalReason reason = predecessor.getRemovalReason();
        return (reason == null
                || reason == net.minecraft.world.entity.Entity.RemovalReason.DISCARDED)
                && ((com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess)
                        predecessor).fabrolia$pearlSessionSuccessor() == successor;
    }

    /** PlayerList.remove has no own idempotency fence. Serialize one lifecycle
     * object's removal exactly once so two modded/direct calls cannot run two
     * saves and let the second (already-cleared) shadow frame wipe playerdata. */
    @WrapMethod(method = "remove(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void fabrolia$onePlayerRemoval(
            ServerPlayer player, Operation<Void> original) {
        if (IslandMainCall.besideMain()) {
            IslandMainCall.run("a player's removal", () -> fabrolia$removeOnMain(player, original));
            return;
        }
        fabrolia$removeOnMain(player, original);
    }

    @org.spongepowered.asm.mixin.Unique
    private void fabrolia$removeOnMain(ServerPlayer player, Operation<Void> original) {
        if (!this.server.isSameThread()) {
            if (!(Thread.currentThread() instanceof com.axalotl.fabrolia.common.regions.RegionWorkerThread)) {
                // A mod's thread while no island runs: vanilla's call.
                original.call(player);
                return;
            }
            // PlayerList.remove is a Main-only exact lifecycle body. Returning
            // now and replaying it from a later TickTask would acknowledge the
            // current caller before save/UWP teardown happened.
            com.axalotl.fabrolia.common.regions.IslandCommands.publishAndPropagate(
                    new IllegalStateException(
                            "PlayerList.remove entered outside physical Main"));
            return;
        }
        // A player owns pearls in arbitrary levels/islands. Claiming only
        // the player's current island cannot make vanilla's
        // saveEnderPearls -> UWP-removal pair atomic: a remote pearl may
        // finish a cross-dimension copy between the weak save iteration
        // and the second getEnderPearls iteration.
        boolean tookFence = false;
        Throwable failure = null;
        try {
            tookFence = !com.axalotl.fabrolia.common.regions.IslandCommands.fenceWindowHeld()
                    && RegionScheduler.isActive()
                    && com.axalotl.fabrolia.common.regions.IslandCommands.quiesceAllExcept(null);
            // A logout has done this already. A mod's removal of a player, or of one without a real connection, has not.
            ((com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess) player)
                    .fabrolia$pearlLandings().settle();
            fabrolia$removeSettled(player, original);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (tookFence) failure = com.axalotl.fabrolia.common.regions.IslandCommands.releaseAllExcept(failure);
        if (failure != null) com.axalotl.fabrolia.common.regions.IslandCommands.publishAndPropagate(failure);
    }

    @org.spongepowered.asm.mixin.Unique
    private void fabrolia$removeSettled(ServerPlayer player, Operation<Void> original) {
        var lifecycle = com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                .beginLifecycleMutation(
                        com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                                .LifecycleMutationKind.HARD_EXIT,
                        player);
        var access = (com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess) player;
        Throwable lifecycleFailure = null;
        boolean removalBegan = false;
        boolean activePublished = false;
        boolean contextPublished = false;
        ServerPlayer previousRemoval = null;
        boolean[] completed = new boolean[1];
        try {
            if (!access.fabrolia$beginPlayerListRemoval()) {
                com.axalotl.fabrolia.common.parallelised.utils.PearlLoadRecovery
                        .duplicatePlayerRemoval(player, this.playersByUUID.get(player.getUUID()));
            } else {
                removalBegan = true;
                fabrolia$activeRemovals.add(player);
                activePublished = true;
                previousRemoval = FabroliaRemovalContext.CURRENT.get();
                FabroliaRemovalContext.CURRENT.set(player);
                contextPublished = true;
                if (com.axalotl.fabrolia.common.regions.IslandCommands.fenceWindowHeld()) {
                    com.axalotl.fabrolia.common.regions.CrossDimArrivals
                            .registerPendingPearls(player);
                }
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
                if (previousRemoval == null) {
                    FabroliaRemovalContext.CURRENT.remove();
                } else {
                    FabroliaRemovalContext.CURRENT.set(previousRemoval);
                }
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
                    RegionScheduler.runSuccessBodyIfHealthy(
                            () -> access.fabrolia$finishPlayerListRemoval(true));
                } else {
                    // Failed-body terminal cleanup is mandatory and is not a
                    // normal lifecycle-success publication.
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
        if (lifecycleFailure != null) {
            com.axalotl.fabrolia.common.regions.IslandCommands
                    .publishAndPropagate(lifecycleFailure);
        }
    }

    @WrapMethod(method = "respawn(Lnet/minecraft/server/level/ServerPlayer;Z"
            + "Lnet/minecraft/world/entity/Entity$RemovalReason;)"
            + "Lnet/minecraft/server/level/ServerPlayer;")
    private ServerPlayer fabrolia$leasePlayerRespawn(
            ServerPlayer oldPlayer, boolean keepEverything,
            net.minecraft.world.entity.Entity.RemovalReason reason,
            Operation<ServerPlayer> original) {
        if (IslandMainCall.besideMain()) {
            // A mod's answer to a death. The respawn changes the player lists and chunk views of Main.
            return IslandMainCall.call("a player's respawn", () -> {
                ServerPlayer fresh = fabrolia$respawnUnderLease(oldPlayer, keepEverything, reason, original);
                // Vanilla leaves this to the caller, who does it only after Main has gone on.
                if (fresh.connection != null && fresh.connection.player == oldPlayer) fresh.connection.player = fresh;
                return fresh;
            }, () -> oldPlayer);
        }
        return fabrolia$respawnUnderLease(oldPlayer, keepEverything, reason, original);
    }

    @org.spongepowered.asm.mixin.Unique
    private ServerPlayer fabrolia$respawnUnderLease(
            ServerPlayer oldPlayer, boolean keepEverything,
            net.minecraft.world.entity.Entity.RemovalReason reason,
            Operation<ServerPlayer> original) {
        return fabrolia$betweenIslandTicks("a player's respawn", () -> fabrolia$withPlayerLifecycleLease(
                new net.minecraft.world.entity.Entity[]{oldPlayer},
                () -> {
                    ServerPlayer fresh = original.call(oldPlayer, keepEverything, reason);
                    AsyncIslandPlayerTicks.noteRespawn(oldPlayer);
                    return fresh;
                }));
    }

    /**
     * A late old-session remove must not remove the live world's canonical
     * pearls after the replacement session has already adopted them. Vanilla
     * obtains this set after save and marks every member
     * UNLOADED_WITH_PLAYER; returning the old set here would make all pearls
     * disappear even though the stale disk write was blocked. Normal logout
     * still sees the exact player in playersByUUID and stays bit-for-bit
     * vanilla. Carpet shadow is deliberately protected by the same rule.
     */
    @WrapOperation(method = "remove(Lnet/minecraft/server/level/ServerPlayer;)V",
            at = @org.spongepowered.asm.mixin.injection.At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerPlayer;getEnderPearls()Ljava/util/Set;"))
    private java.util.Set<ThrownEnderpearl> fabrolia$staleSessionCannotUnloadCanonicalPearls(
            ServerPlayer removing, Operation<java.util.Set<ThrownEnderpearl>> original) {
        java.util.Set<ThrownEnderpearl> pearls = original.call(removing);
        ServerPlayer current = this.playersByUUID.get(removing.getUUID());
        if (current == removing) {
            // Couple UWP removal to the exact identities that the immediately
            // preceding playerdata write serialized. Any pearl registered or
            // cross-dimension-copied after that snapshot remains a normal
            // world-persistable entity instead of being removed unsaved.
            java.util.Set<ThrownEnderpearl> saved =
                    ((com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess)
                            removing).fabrolia$pearlLogoutSnapshot();
            return saved == null ? java.util.Collections.emptySet() : saved;
        }
        if (current == null) {
            // Map removal occurs AFTER this vanilla loop, so null can never be
            // the first, current session's normal logout. It is a stale/modded
            // removal and has no authority to delete identities which were not
            // proven durable by this exact removal's save. In particular, a
            // worker paused in registerEnderPearl used to be caught here and
            // UWP-removed without ever entering playerdata.
            java.util.Set<ThrownEnderpearl> saved =
                    ((com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess)
                            removing).fabrolia$pearlLogoutSnapshot();
            if (saved == null) {
                com.axalotl.fabrolia.common.parallelised.utils.PearlLoadRecovery
                        .stalePlayerPearlRemoval(removing, null, 0);
                return java.util.Collections.emptySet();
            }
            return saved;
        }
        int handedOff = 0;
        if (current != null) {
            // Belt for replacements published by a mod through a path other
            // than vanilla placeNewPlayer. Publish before old is marked UWP so
            // a pearl tick already holding `removing` cannot call that unload
            // a death after this method returns.
            ((com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess) removing)
                    .fabrolia$publishPearlSessionSuccessor(current,
                            !removing.isDeadOrDying()
                                    && (removing.getRemovalReason() == null
                                        || removing.getRemovalReason()
                                            == net.minecraft.world.entity.Entity.RemovalReason.DISCARDED
                                        || removing.getRemovalReason()
                                            == net.minecraft.world.entity.Entity.RemovalReason.UNLOADED_WITH_PLAYER));
            for (ThrownEnderpearl pearl : pearls) {
                if (!pearl.isRemoved()) {
                    current.registerEnderPearl(pearl);
                    handedOff++;
                }
            }
        }
        // PlayerList.remove is about to iterate the returned set and mark each
        // member UWP. Detach the stale registry after publishing every live
        // canonical into the replacement so that loop cannot erase them.
        pearls.clear();
        com.axalotl.fabrolia.common.parallelised.utils.PearlLoadRecovery
                .stalePlayerPearlRemoval(removing, current, handedOff);
        return java.util.Collections.emptySet();
    }

    /**
     * Autosave, plain save-all and reload: the snapshots are taken here and the
     * files are written by {@link com.axalotl.fabrolia.common.save.AsyncSaveWriter};
     * {@code save-all flush} and shutdown wait for them in saveAllChunks.
     * Every island the pass claims keeps Main's claim interest for the whole
     * pass ({@link com.axalotl.fabrolia.common.regions.IslandSaveGroup}), so no
     * unit runs between two saves of one island's players.
     */
    @WrapMethod(method = "saveAll()V", require = 1, allow = 1)
    private void fabrolia$deferPlayerFileWrites(Operation<Void> original) {
        if (IslandMainCall.inIslandTick()) {
            IslandMainCall.run("a save", () -> fabrolia$deferPlayerFileWrites(original));
            return;
        }
        if (fabrolia$runOnMainForForeignThread("saveAll",
                () -> ((PlayerList) (Object) this).saveAll())) {
            return;
        }
        com.axalotl.fabrolia.common.save.SaveDurability.runDeferred(() -> {
            com.axalotl.fabrolia.common.regions.IslandSaveGroup group =
                    com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                                    .isPhysicalServerThread(this.server)
                            ? com.axalotl.fabrolia.common.regions.IslandSaveGroup.open(
                                    this.players, player -> fabrolia$saveClaimOwner(player))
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
            // Mandatory withdrawal, then the body's own failure raw (a failed
            // withdrawal arrives published).
            failure = group.close(failure);
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
        });
    }

    /** The island whose claim {@code save(player)} takes, or null if it takes none. */
    @org.spongepowered.asm.mixin.Unique
    private static IslandRegistry.PIsland fabrolia$saveClaimOwner(ServerPlayer player) {
        if (!(player.level() instanceof ServerLevel sl)) return null;
        RegionizedServer rs = RegionScheduler.forLevel(sl);
        if (rs == null || !rs.asyncActive || rs.currentThreadHoldsAllClaims()) return null;
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(player.chunkPosition().pack());
        return owner == null
                || com.axalotl.fabrolia.common.regions.IslandCommands.mainHolds(owner)
                ? null : owner;
    }

    /**
     * A mod thread that is neither the server thread nor a region worker (a chat bridge's
     * {@code java.util.Timer} calling {@code saveAll} every few minutes, 2026-12-12) must not take
     * island claims: the claim machinery and the routed batch it pumps are the server thread's, and
     * a routed body (a ridden vehicle's tick) entered from that thread stops the server ("MAIN_SYNC
     * entity claim entered off physical Main"). The save runs on the server thread instead, as one
     * of its tasks, and the caller waits for it (bounded), so the files are written when it returns,
     * as in vanilla. Returns false when the caller runs the body itself.
     */
    @org.spongepowered.asm.mixin.Unique
    private boolean fabrolia$runOnMainForForeignThread(String what, Runnable body) {
        if (!RegionScheduler.isActive()
                || Thread.currentThread() instanceof com.axalotl.fabrolia.common.regions.RegionWorkerThread
                || com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2
                        .isPhysicalServerThread(this.server)
                || !this.server.isRunning()) {
            return false;
        }
        java.util.concurrent.CompletableFuture<Void> done = this.server.submit(body);
        try {
            done.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            // Still queued on the server thread; it runs there later. Do not run it here.
            org.slf4j.LoggerFactory.getLogger("Fabrolia-Save").warn(
                    "[save] PlayerList.{} from thread '{}' handed to the server thread did not finish within 30 s;"
                            + " it stays queued there", what, Thread.currentThread().getName());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException failed) {
            Throwable cause = failed.getCause() != null ? failed.getCause() : failed;
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException(cause);
        }
        if (!FABROLIA$FOREIGN_SAVE_LOGGED.getAndSet(true)) {
            org.slf4j.LoggerFactory.getLogger("Fabrolia-Save").info(
                    "[save] PlayerList.{} called from thread '{}' runs on the server thread (logged once)",
                    what, Thread.currentThread().getName());
        }
        return true;
    }

    @org.spongepowered.asm.mixin.Unique
    private static final java.util.concurrent.atomic.AtomicBoolean FABROLIA$FOREIGN_SAVE_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    @WrapMethod(method = "save(Lnet/minecraft/server/level/ServerPlayer;)V")
    private void fabrolia$ownerSafePlayerSave(ServerPlayer player, Operation<Void> original) {
        if (IslandMainCall.inIslandTick()) {
            IslandMainCall.run("a save", () -> fabrolia$ownerSafePlayerSave(player, original));
            return;
        }
        if (fabrolia$runOnMainForForeignThread("save",
                () -> fabrolia$ownerSafePlayerSave(player, original))) {
            return;
        }
        // Outside saveAll (logout, mods) the files must be on disk when save
        // returns, as in vanilla; wait for them after the owner claim is gone.
        com.axalotl.fabrolia.common.save.SaveDurability.Batch batch =
                com.axalotl.fabrolia.common.save.SaveDurability.openBatch(
                        FabroliaRemovalContext.CURRENT.get() == player);
        try {
            fabrolia$ownerSafePlayerSaveBody(player, original);
        } finally {
            batch.close();
        }
        batch.awaitDurable();
    }

    @org.spongepowered.asm.mixin.Unique
    private void fabrolia$ownerSafePlayerSaveBody(ServerPlayer player, Operation<Void> original) {
        // PlayerList.remove saves before removing the current map entry.  A
        // second remove sees null; a late old-session remove sees the new
        // ServerPlayer.  In both cases writing the stale object's now-empty
        // enderPearls list would atomically replace the current .dat and wipe
        // every saved pearl (as well as risking stale inventory/position data).
        if (!fabrolia$isCurrentPlayerSession(player, false)) {
            return;
        }
        if (player.level() instanceof ServerLevel sl) {
            RegionizedServer rs = RegionScheduler.forLevel(sl);
            if (rs != null && rs.asyncActive
                    && !rs.currentThreadHoldsAllClaims()) {
                IslandRegistry.PIsland owner =
                        rs.islandOwnerOfChunk(player.chunkPosition().pack());
                if (owner != null) {
                    boolean release =
                            com.axalotl.fabrolia.common.regions.IslandCommands.mainClaimScoped(owner);
                    // /save-all reports a failed save as a failed command.
                    var outcome = new com.axalotl.fabrolia.common.regions.VanillaOutcome<Void>();
                    Throwable failure = null;
                    try {
                        // The claim wait can outlive this session.  Revalidate at
                        // the actual disk-write linearization point so an old
                        // player cannot overwrite a newly logged-in instance.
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
                            com.axalotl.fabrolia.common.regions.IslandCommands.mainRelease(owner);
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
                    if (failure != null) {
                        com.axalotl.fabrolia.common.regions.IslandCommands
                                .publishAndPropagate(failure);
                    }
                    outcome.get();
                    return;
                }
            }
        }
        if (fabrolia$isCurrentPlayerSession(player, true)) {
            com.axalotl.fabrolia.common.regions.VanillaOutcome.runIfHealthy(
                    () -> fabrolia$writePlayerAndCaptureLogoutPearls(player, original));
        }
    }

    @org.spongepowered.asm.mixin.Unique
    private static void fabrolia$writePlayerAndCaptureLogoutPearls(
            ServerPlayer player, Operation<Void> original) {
        if (FabroliaRemovalContext.CURRENT.get() != player) {
            com.axalotl.fabrolia.common.regions.VanillaOutcome.runIfHealthy(() -> original.call(player));
            return;
        }
        var frame = com.axalotl.fabrolia.common.parallelised.utils.PearlLogoutSaveCapture
                .begin(player);
        boolean succeeded = false;
        var outcome = new com.axalotl.fabrolia.common.regions.VanillaOutcome<Void>();
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(() -> original.call(player)));
            succeeded = outcome.failure() == null;
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        java.util.Set<ThrownEnderpearl> snapshot = null;
        try {
            snapshot =
                    com.axalotl.fabrolia.common.parallelised.utils.PearlLogoutSaveCapture
                            .finish(frame, succeeded);
        } catch (Throwable cleanup) {
            failure = FailStops.publishMergedFailure(failure, cleanup);
        }
        if (failure == null && succeeded) {
            try {
                java.util.Set<ThrownEnderpearl> committedSnapshot = snapshot;
                RegionScheduler.commitSuccessIfHealthy(() ->
                        ((com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess) player)
                                .fabrolia$publishPearlLogoutSnapshot(committedSnapshot));
            } catch (Throwable publicationFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(publicationFailure);
            }
        }
        if (failure != null) {
            com.axalotl.fabrolia.common.regions.IslandCommands
                    .publishAndPropagate(failure);
        }
        outcome.get();
    }

    /**
     * Server stop, after the region runtime stopped and before the players are removed: no
     * post-tick boundary comes any more, so every parked player reconfiguration chain runs or is
     * resolved here (ReconfigurationDeparture.settleAtServerStop). A failure is logged and the stop
     * goes on: the players must still be removed.
     */
    @org.spongepowered.asm.mixin.injection.Inject(method = "removeAllForShutdown",
            at = @org.spongepowered.asm.mixin.injection.At("HEAD"), require = 1, allow = 1)
    private void fabrolia$settleReconfigurationsAtStop(
            org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        try {
            com.axalotl.fabrolia.common.regions.ReconfigurationDeparture.settleAtServerStop(this.server);
        } catch (Throwable failure) {
            org.slf4j.LoggerFactory.getLogger("Fabrolia-Reconfiguration")
                    .error("Settling parked player reconfigurations at server stop failed", failure);
        }
    }
}

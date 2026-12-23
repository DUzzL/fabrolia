package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.AsyncIslandListenerAccess;
import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.ReconfigurationDeparture;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Set;

/**
 * Publishes the exact per-listener A5 session binding and owns physical disconnect
 * before vanilla mutates the listener's player.
 *
 * <p>The actual tick-ownership seam is in {@code Connection.tick}: physical Main
 * keeps flush/disconnect/statistics but skips the complete play-listener tick while
 * the exact session is island-owned. The island late slot invokes that complete
 * listener state machine once, retaining tickPlayer's early return and serializing
 * its throttlers.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerIslandMixin implements AsyncIslandListenerAccess,
        ReconfigurationDeparture.ListenerTicks {

    @org.spongepowered.asm.mixin.Shadow
    private int tickCount;

    @org.spongepowered.asm.mixin.Shadow
    public ServerPlayer player;

    @org.spongepowered.asm.mixin.Shadow
    private net.minecraft.world.phys.Vec3 awaitingPositionFromClient;

    @org.spongepowered.asm.mixin.Shadow
    public abstract void resetPosition();

    @org.spongepowered.asm.mixin.Unique
    private final java.util.concurrent.atomic.AtomicReference<AsyncIslandPlayerTicks.PlayerState>
            fabrolia$asyncIslandPlayerState = new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * {@code onDisconnect} calls {@code ServerPlayer.disconnect()} before
     * {@code PlayerList.remove}; that first call publishes {@code hasDisconnected}
     * before the later generic lifecycle fence. Own the complete method so the
     * existing A5 fence drains an owed late listener before either vanilla write.
     */
    @WrapMethod(
            method = "onDisconnect(Lnet/minecraft/network/DisconnectionDetails;)V",
            require = 1,
            allow = 1)
    private void fabrolia$scopePhysicalMainDisconnect(
            DisconnectionDetails details, Operation<Void> original) {
        ServerGamePacketListenerImpl listener =
                (ServerGamePacketListenerImpl) (Object) this;
        net.minecraft.server.MinecraftServer server =
                ((com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor) this)
                        .fabrolia$getServer();
        // A reconfiguration accepted before this disconnect and still parked runs first; a later
        // reconfiguration request of this listener is dropped (vanilla's player is gone).
        ReconfigurationDeparture.disconnect(listener,
                () -> AsyncIslandPlayerTicks.runPhysicalMainDisconnect(
                        listener, server, () -> original.call(details)));
    }

    /**
     * Reconfiguration leaves the world without {@code onDisconnect}. Run the complete vanilla
     * body ({@code removePlayerFromWorld}, {@code StartConfiguration}, the outbound protocol
     * switch) as one step under the all-island fence, with the leaving viewer's tracker
     * removals committed in it, and deferred like a disconnect while the player is in an
     * entered Nether transfer: see {@link ReconfigurationDeparture}.
     */
    @WrapMethod(method = "switchToConfig()V", require = 1, allow = 1)
    private void fabrolia$scopeReconfiguration(Operation<Void> original) {
        ServerGamePacketListenerImpl listener =
                (ServerGamePacketListenerImpl) (Object) this;
        ReconfigurationDeparture.run(
                ((com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor) this)
                        .fabrolia$getServer(),
                listener,
                () -> original.call());
    }

    /**
     * A mod's teleport from the tick of another island or from a thread of its own: it moves the player and
     * this listener's anchor.
     */
    @WrapMethod(method = "teleport(Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V")
    private void fabrolia$teleportFromAnotherIsland(
            PositionMoveRotation destination, Set<Relative> relatives, Operation<Void> original) {
        if (ForeignEntityEffects.isOutOfReach(this.player)) {
            IslandMainCall.run("a player's teleport", () -> original.call(destination, relatives));
            return;
        }
        original.call(destination, relatives);
    }

    /**
     * Vanilla handles packets between ticks only, so the client's answer to the join teleport nearly always
     * finds a listener that has ticked once. Main may take it before that tick here. The movement check would
     * then measure from the world's origin, log "moved too quickly!" and teleport the player once more.
     * {@code handleMovePlayer} has this guard in vanilla.
     */
    @org.spongepowered.asm.mixin.injection.Inject(
            method = "handleAcceptTeleportPacket(Lnet/minecraft/network/protocol/game/ServerboundAcceptTeleportationPacket;)V",
            at = @org.spongepowered.asm.mixin.injection.At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;handlePlayerPositionChange(DDDFFZZ)V"),
            require = 1,
            allow = 1)
    private void fabrolia$measureFirstMoveFromThePlayer(
            net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket packet,
            org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (this.tickCount == 0) this.resetPosition();
    }

    /** {@link #tickCount} after each completed {@code tickPlayer}, readable from any thread. */
    @org.spongepowered.asm.mixin.Unique
    private volatile int fabrolia$publishedTickCount;

    /** Vanilla advances its plain counter in {@code tickPlayer}, which may run on an island. */
    @org.spongepowered.asm.mixin.injection.Inject(
            method = "tickPlayer()Z",
            at = @org.spongepowered.asm.mixin.injection.At(
                    value = "FIELD",
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;tickCount:I",
                    opcode = org.objectweb.asm.Opcodes.PUTFIELD,
                    shift = org.spongepowered.asm.mixin.injection.At.Shift.AFTER),
            require = 1,
            allow = 1)
    private void fabrolia$publishTickCount(
            org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> ci) {
        this.fabrolia$publishedTickCount = this.tickCount;
    }

    @Override
    public int fabrolia$listenerTickCount() {
        return this.fabrolia$publishedTickCount;
    }

    @Override
    public boolean fabrolia$listenerConnected() {
        return ((com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor) this)
                .fabrolia$getConnection().isConnected();
    }

    @Override
    public boolean fabrolia$awaitsTeleport() {
        return this.awaitingPositionFromClient != null;
    }

    @Override
    public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() {
        return fabrolia$asyncIslandPlayerState.get();
    }

    @Override
    public boolean fabrolia$bindAsyncIslandPlayerState(
            AsyncIslandPlayerTicks.PlayerState state) {
        AsyncIslandPlayerTicks.PlayerState current = fabrolia$asyncIslandPlayerState.get();
        return current == state
                || current == null && fabrolia$asyncIslandPlayerState.compareAndSet(null, state);
    }

    @Override
    public boolean fabrolia$unbindAsyncIslandPlayerState(
            AsyncIslandPlayerTicks.PlayerState state) {
        return fabrolia$asyncIslandPlayerState.compareAndSet(state, null);
    }

}

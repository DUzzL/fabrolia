package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import com.axalotl.fabrolia.common.regions.AsyncIslandListenerAccess;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.ReconfigurationDeparture;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Publishes per-listener A5 session binding and scopes disconnect/reconfiguration before vanilla
 * mutates the listener's player. Tick-ownership gating itself lives in {@code Connection.tick}.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerIslandMixin implements AsyncIslandListenerAccess,
        ReconfigurationDeparture.ListenerTicks {

    @Shadow private int tickCount;
    @Shadow public ServerPlayer player;
    @Shadow private Vec3 awaitingPositionFromClient;
    @Shadow public abstract void resetPosition();

    @Unique
    private final AtomicReference<AsyncIslandPlayerTicks.PlayerState> fabrolia$asyncIslandPlayerState =
            new AtomicReference<>();

    /** Own {@code onDisconnect} so the A5 fence drains owed late work before {@code ServerPlayer.disconnect}. */
    @WrapMethod(
            method = "onDisconnect(Lnet/minecraft/network/DisconnectionDetails;)V",
            require = 1,
            allow = 1)
    private void fabrolia$scopePhysicalMainDisconnect(
            DisconnectionDetails details, Operation<Void> original) {
        ServerGamePacketListenerImpl listener = (ServerGamePacketListenerImpl) (Object) this;
        MinecraftServer server = ((ServerCommonPacketListenerAccessor) this).fabrolia$getServer();
        // A reconfiguration accepted earlier and still parked runs first; a later request is dropped.
        ReconfigurationDeparture.disconnect(listener,
                () -> AsyncIslandPlayerTicks.runPhysicalMainDisconnect(
                        listener, server, () -> original.call(details)));
    }

    /** Run reconfiguration under the all-island fence (or defer during Nether transfer); see
     *  {@link ReconfigurationDeparture}. */
    @WrapMethod(method = "switchToConfig()V", require = 1, allow = 1)
    private void fabrolia$scopeReconfiguration(Operation<Void> original) {
        ServerGamePacketListenerImpl listener = (ServerGamePacketListenerImpl) (Object) this;
        ReconfigurationDeparture.run(
                ((ServerCommonPacketListenerAccessor) this).fabrolia$getServer(),
                listener,
                () -> original.call());
    }

    /** A mod's teleport from another island or foreign thread moves both player and listener anchor. */
    @WrapMethod(method = "teleport(Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V")
    private void fabrolia$teleportFromAnotherIsland(
            PositionMoveRotation destination, Set<Relative> relatives, Operation<Void> original) {
        if (ForeignEntityEffects.isOutOfReach(this.player)) {
            IslandMainCall.run("a player's teleport", () -> original.call(destination, relatives));
            return;
        }
        original.call(destination, relatives);
    }

    /** Anchor join-teleport replies arriving before the first listener tick (mirrors {@code handleMovePlayer}); else
     *  the movement check measures from the world origin and teleports the player again. */
    @Inject(
            method = "handleAcceptTeleportPacket(Lnet/minecraft/network/protocol/game/ServerboundAcceptTeleportationPacket;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;handlePlayerPositionChange(DDDFFZZ)V"),
            require = 1,
            allow = 1)
    private void fabrolia$measureFirstMoveFromThePlayer(
            ServerboundAcceptTeleportationPacket packet, CallbackInfo ci) {
        if (this.tickCount == 0) this.resetPosition();
    }

    /** {@link #tickCount} after each completed {@code tickPlayer}, readable from any thread. */
    @Unique
    private volatile int fabrolia$publishedTickCount;

    /** Vanilla advances its plain counter in {@code tickPlayer}, which may run on an island. */
    @Inject(
            method = "tickPlayer()Z",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;tickCount:I",
                    opcode = org.objectweb.asm.Opcodes.PUTFIELD,
                    shift = At.Shift.AFTER),
            require = 1,
            allow = 1)
    private void fabrolia$publishTickCount(CallbackInfoReturnable<Boolean> ci) {
        this.fabrolia$publishedTickCount = this.tickCount;
    }

    @Override
    public int fabrolia$listenerTickCount() {
        return this.fabrolia$publishedTickCount;
    }

    @Override
    public boolean fabrolia$listenerConnected() {
        return ((ServerCommonPacketListenerAccessor) this).fabrolia$getConnection().isConnected();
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
    public boolean fabrolia$bindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState state) {
        AsyncIslandPlayerTicks.PlayerState current = fabrolia$asyncIslandPlayerState.get();
        return current == state
                || current == null && fabrolia$asyncIslandPlayerState.compareAndSet(null, state);
    }

    @Override
    public boolean fabrolia$unbindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState state) {
        return fabrolia$asyncIslandPlayerState.compareAndSet(state, null);
    }
}

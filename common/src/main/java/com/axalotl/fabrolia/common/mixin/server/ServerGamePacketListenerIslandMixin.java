package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.AsyncIslandListenerAccess;
import com.axalotl.fabrolia.common.regions.ReconfigurationDeparture;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;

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
        // A reconfiguration delivered before this disconnect and still waiting for a listener
        // tick was accepted first: it runs first.
        ReconfigurationDeparture.runParkedBeforeDisconnect(listener);
        AsyncIslandPlayerTicks.runPhysicalMainDisconnect(
                listener,
                ((com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor) this)
                        .fabrolia$getServer(),
                () -> original.call(details));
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
     * A departure parked behind this listener's next completed tick may run now. Every exit of
     * {@code tick()} (26.4 compiles two returns), so no completed tick is missed.
     */
    @org.spongepowered.asm.mixin.injection.Inject(method = "tick()V",
            at = @org.spongepowered.asm.mixin.injection.At("RETURN"), require = 1)
    private void fabrolia$releaseParkedReconfiguration(
            org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        ReconfigurationDeparture.afterListenerTick((ServerGamePacketListenerImpl) (Object) this);
    }

    @Override
    public int fabrolia$listenerTickCount() {
        return this.tickCount;
    }

    @Override
    public boolean fabrolia$listenerConnected() {
        return ((com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor) this)
                .fabrolia$getConnection().isConnected();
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

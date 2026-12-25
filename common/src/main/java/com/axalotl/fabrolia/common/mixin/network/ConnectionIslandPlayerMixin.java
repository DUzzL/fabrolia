package com.axalotl.fabrolia.common.mixin.network;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks;
import com.axalotl.fabrolia.common.regions.ConnectionOutbox;
import com.axalotl.fabrolia.common.regions.FabroliaConnectionEventLoop;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.axalotl.fabrolia.common.regions.PassiveConnectionLoops;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoop;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.TickablePacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Routes decoded island-player packets into the player's FIFO while leaving Connection in
 * charge of decode, disconnect, and counters. All off-loop sends, flushes, and ordered
 * transport tasks go through {@link ConnectionOutbox} so a worker step wakes the event loop
 * once per connection rather than once per packet.
 */
@Mixin(Connection.class)
public abstract class ConnectionIslandPlayerMixin implements FabroliaConnectionEventLoop {

    @Shadow private Channel channel;

    @Shadow
    private void doSendPacket(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
        throw new AssertionError();
    }

    @Unique private final ConnectionOutbox fabrolia$outbox = new ConnectionOutbox(this::doSendPacket);

    /**
     * Enqueues a full-chunk fence task behind all prior outbox operations and wakes the loop
     * without waiting on writability. Reserves the current pool generation before publishing: the
     * task may run after a stop or inside an exclusive cut, where a fresh permit would be refused.
     * Records passive loops (e.g. EmbeddedChannel) so pool fixed points drain them.
     */
    @Override
    public void fabrolia$enqueueEventLoopTask(Runnable task) {
        Channel current = channel;
        if (current == null) {
            throw new IllegalStateException(
                    "full-chunk publication attempted before channel activation");
        }
        EventLoop loop = current.eventLoop();
        ConnectionOutbox outbox = fabrolia$outbox;
        try {
            RegionScheduler.executeTrackedExternal(queued -> outbox.execute(loop, queued), () -> {
                try {
                    // ExternalTask installs the retained generation's causal token for nested cuts.
                    task.run();
                } catch (Throwable failure) {
                    // Netty may log and keep draining; arm Main first and rethrow the winner.
                    IslandCommands.publishAndPropagate(failure);
                }
            });
        } finally {
            PassiveConnectionLoops.noteQueued(current);
        }
    }

    /** Off-loop sendPacket branch: goes through the outbox (listener-free worker sends may be held until step end). */
    @Inject(method = "sendPacket",
            at = @At(value = "INVOKE",
                    target = "Lio/netty/channel/Channel;eventLoop()Lio/netty/channel/EventLoop;",
                    ordinal = 1),
            cancellable = true,
            require = 1,
            allow = 1)
    private void fabrolia$orderedOffLoopSend(Packet<?> packet, ChannelFutureListener listener,
                                             boolean flush, CallbackInfo ci) {
        fabrolia$outbox.offerSend(channel.eventLoop(), packet, listener, flush);
        ci.cancel();
    }

    /** Off-loop flush() branch: runs through the outbox behind prior operations. */
    @Inject(method = "flush()V",
            at = @At(value = "INVOKE",
                    target = "Lio/netty/channel/Channel;eventLoop()Lio/netty/channel/EventLoop;",
                    ordinal = 1),
            cancellable = true,
            require = 1,
            allow = 1)
    private void fabrolia$orderedOffLoopFlush(CallbackInfo ci) {
        Channel current = channel;
        fabrolia$outbox.offer(current.eventLoop(), current::flush, true, true);
        ci.cancel();
    }

    /** Publish prior outbox operations ahead of direct tick flushes and blocking closes. */
    @Inject(method = "tick()V",
            at = @At(value = "INVOKE",
                    target = "Lio/netty/channel/Channel;flush()Lio/netty/channel/Channel;"),
            require = 1,
            allow = 1)
    private void fabrolia$publishBeforeTickFlush(CallbackInfo ci) {
        fabrolia$publishBeforeDirect();
    }

    @Inject(method = {"disconnect(Lnet/minecraft/network/DisconnectionDetails;)V"},
            at = @At(value = "INVOKE",
                    target = "Lio/netty/channel/Channel;close()Lio/netty/channel/ChannelFuture;"),
            require = 1,
            allow = 1)
    private void fabrolia$publishBeforeClose(CallbackInfo ci) {
        fabrolia$publishBeforeDirect();
    }

    /**
     * Off-loop non-blocking close enters the outbox FIFO so a prior drain cannot carry later
     * sends (e.g. from onDisconnect) past it; on-loop runs inline as in vanilla.
     */
    @WrapOperation(method = "disconnectNonBlocking(Lnet/minecraft/network/DisconnectionDetails;)V",
            at = @At(value = "INVOKE",
                    target = "Lio/netty/channel/Channel;close()Lio/netty/channel/ChannelFuture;"),
            require = 1,
            allow = 1)
    private ChannelFuture fabrolia$orderedNonBlockingClose(Channel current, Operation<ChannelFuture> original) {
        EventLoop loop = current.eventLoop();
        if (loop.inEventLoop()) return original.call(current);
        ChannelPromise promise = current.newPromise();
        fabrolia$outbox.offerChannelOperation(loop, () -> original.call(current), promise);
        return promise;
    }

    /**
     * Off-loop protocol switch enters the outbox FIFO so game packets before it use the game
     * encoder and packets after it meet the new encoder; on-loop runs inline as in vanilla.
     */
    @WrapOperation(method = {"setupInboundProtocol", "setupOutboundProtocol"},
            at = @At(value = "INVOKE",
                    target = "Lio/netty/channel/Channel;writeAndFlush(Ljava/lang/Object;)"
                            + "Lio/netty/channel/ChannelFuture;"),
            require = 2,
            allow = 2)
    private ChannelFuture fabrolia$orderedProtocolSwitch(Channel current, Object task,
                                                        Operation<ChannelFuture> original) {
        EventLoop loop = current.eventLoop();
        if (loop.inEventLoop()) return original.call(current, task);
        ChannelPromise promise = current.newPromise();
        fabrolia$outbox.offerChannelOperation(loop, () -> original.call(current, task), promise);
        return promise;
    }

    @Unique
    private void fabrolia$publishBeforeDirect() {
        Channel current = channel;
        if (current != null) fabrolia$outbox.publishBeforeDirect(current.eventLoop());
    }

    @WrapOperation(
            method = "tick()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/network/TickablePacketListener;tick()V",
                    ordinal = 0),
            require = 1,
            allow = 1)
    private void fabrolia$islandOwnPlayListenerTick(TickablePacketListener listener,
                                                    Operation<Void> original) {
        if (listener instanceof ServerGamePacketListenerImpl game) {
            AsyncIslandPlayerTicks.runMainListenerTick(game, () -> original.call(listener));
        } else {
            original.call(listener);
        }
    }

    /**
     * Keeps a connection open until the next tick if its listener tick already ran off-loop on
     * an open channel ({@link AsyncIslandPlayerTicks#connectedForConnectionTick}).
     */
    @WrapOperation(
            method = "tick()V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/network/Connection;isConnected()Z",
                    ordinal = 0),
            require = 1,
            allow = 1)
    private boolean fabrolia$connectedAfterListenerTick(Connection connection,
                                                       Operation<Boolean> original) {
        return AsyncIslandPlayerTicks.connectedForConnectionTick(
                connection, original.call(connection), false);
    }

    @WrapOperation(
            method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;"
                    + "Lnet/minecraft/network/protocol/Packet;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/network/Connection;genericsFtw("
                            + "Lnet/minecraft/network/protocol/Packet;"
                            + "Lnet/minecraft/network/PacketListener;)V",
                    ordinal = 0),
            require = 1,
            allow = 1)
    private void fabrolia$enqueueIslandPlayerPacket(Packet<?> packet,
                                                     PacketListener listener,
                                                     Operation<Void> original) {
        try {
            if (!AsyncIslandPlayerTicks.enqueuePacket(packet, listener)) original.call(packet, listener);
        } catch (Throwable failure) {
            // Leave the server thread's fatal failure unthrown here so the client sees "Server closed", not "Internal
            // Exception".
            if (failure != RegionScheduler.workerFailureOrNull()) throw failure;
        }
    }

    @WrapMethod(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V")
    private void fabrolia$netherOrderedSend(Packet<?> packet, ChannelFutureListener listener,
                                            boolean flush, Operation<Void> original) {
        // Only this transfer's own calls enter its FIFO; capturing by recipient would reorder source UPDATE behind
        // UNTRACK.
        if (!NetherPortalPlayerAccess.capturesMetadata()
                || !NetherPortalPlayerAccess.deferMetadata(() -> original.call(packet, listener, flush))) {
            original.call(packet, listener, flush);
        }
    }
}

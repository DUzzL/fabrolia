package com.axalotl.fabrolia.compat.client;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.EventLoop;
import io.netty.channel.local.LocalChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.handshake.ClientIntent;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

@Mixin(Connection.class)
public abstract class LocalLoginEventLoopMixin {
    @Shadow private Channel channel;
    @Unique private static final int FABROLIA_COMPAT_GATE_TIMEOUT_SECONDS = 10;
    @Unique private CountDownLatch fabroliaCompat$releaseLoginLoop;
    @Unique private Future<?> fabroliaCompat$loginGate;

    @WrapOperation(method = "initiateServerboundConnection",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/network/Connection;"
                    + "runOnceConnected(Ljava/util/function/Consumer;)V"), require = 1, allow = 1)
    private void fabroliaCompat$gateLocalLogin(Connection connection, Consumer<Connection> start,
                                               Operation<Void> original,
                                               @Local(argsOnly = true) ClientIntent intent) {
        if (!Boolean.getBoolean("fabrolia.compat.holdLoginEventLoop") || intent != ClientIntent.LOGIN) {
            original.call(connection, start);
            return;
        }
        // The connect future can complete before channelActive. Gate in vanilla's connected
        // action, not in connectToLocalServer, so channel activation never waits on our gate.
        Consumer<Connection> gated = ready -> fabroliaCompat$submitHandshake(ready, start);
        original.call(connection, gated);
    }

    @Unique
    private void fabroliaCompat$submitHandshake(Connection ready, Consumer<Connection> start) {
        if (!(channel instanceof LocalChannel local)) {
            start.accept(ready);
            return;
        }
        EventLoop loop = local.eventLoop();
        if (loop.inEventLoop()) {
            throw new IllegalStateException("Local login must submit its handshake off the event loop");
        }
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> gate = loop.submit(() -> {
            entered.countDown();
            if (!release.await(FABROLIA_COMPAT_GATE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out holding the local login event loop");
            }
            return null;
        });
        boolean submitted = false;
        try {
            if (!entered.await(FABROLIA_COMPAT_GATE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The local login event loop did not enter the gate");
            }
            fabroliaCompat$releaseLoginLoop = release;
            fabroliaCompat$loginGate = gate;
            start.accept(ready); // Submits the real terminal intent and the outbound protocol switch.
            submitted = true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while gating local login", interrupted);
        } finally {
            if (!submitted) {
                fabroliaCompat$releaseLoginLoop = null;
                fabroliaCompat$loginGate = null;
                release.countDown();
            }
        }
    }

    @WrapMethod(method = "sendPacket(Lnet/minecraft/network/protocol/Packet;"
            + "Lio/netty/channel/ChannelFutureListener;Z)V")
    private void fabroliaCompat$releaseAfterHello(Packet<?> packet, ChannelFutureListener listener,
                                                 boolean flush, Operation<Void> original) {
        CountDownLatch release = fabroliaCompat$releaseLoginLoop;
        if (release == null || !(packet instanceof ServerboundHelloPacket)) {
            original.call(packet, listener, flush);
            return;
        }
        Future<?> gate = fabroliaCompat$loginGate;
        fabroliaCompat$releaseLoginLoop = null;
        fabroliaCompat$loginGate = null;
        try {
            original.call(packet, listener, flush);
        } finally {
            release.countDown();
        }
        try {
            gate.get(FABROLIA_COMPAT_GATE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            Files.writeString(Path.of("login-gate.txt"), "Local login submitted while the event loop was held\n",
                    StandardOpenOption.CREATE_NEW);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while checking the local login gate", interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("The local login event loop was not held through Hello submission", failure);
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not record the local login gate", failure);
        }
    }
}

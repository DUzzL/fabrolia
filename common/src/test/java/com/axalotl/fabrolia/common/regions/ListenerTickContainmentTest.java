package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a listener of another mod throws in one player's tick costs that player the connection, wherever
 * the tick runs (vanilla: {@code ServerConnectionListener.tick}).
 */
class ListenerTickContainmentTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class TestConnection extends Connection {
        final List<Packet<?>> sent = new ArrayList<>();
        boolean memory;
        boolean readOnly;
        TestConnection() { super(PacketFlow.SERVERBOUND); }
        @Override public void send(Packet<?> packet, ChannelFutureListener listener) {
            assertTrue(listener != null, "the channel closes once the reason is out");
            sent.add(packet);
        }
        @Override public void setReadOnly() { readOnly = true; }
        @Override public boolean isMemoryConnection() { return memory; }
        @Override public String getLoggableAddress(boolean logIPs) { return "test address"; }
    }

    private static final class TestListener extends ServerGamePacketListenerImpl
            implements ServerCommonPacketListenerAccessor {
        MinecraftServer testServer;
        Connection testConnection;
        private TestListener() { super(null, null, null, null); }
        @Override public MinecraftServer fabrolia$getServer() { return testServer; }
        @Override public Connection fabrolia$getConnection() { return testConnection; }
    }

    private static final class QuietServer extends net.minecraft.server.dedicated.DedicatedServer {
        private QuietServer() { super(null, null, null, null, null, null, null, null, null, null); }
        @Override public boolean logIPs() { return false; }
    }

    private static TestListener listener(TestConnection connection) throws Exception {
        TestListener listener = (TestListener) TestUnsafe.unsafe().allocateInstance(TestListener.class);
        listener.testServer = (MinecraftServer) TestUnsafe.unsafe().allocateInstance(QuietServer.class);
        listener.testConnection = connection;
        return listener;
    }

    private static IllegalStateException bug(String owner) {
        IllegalStateException bug = new IllegalStateException("bug");
        bug.setStackTrace(new StackTraceElement[] {
                new StackTraceElement(owner, "onTick", owner + ".java", 1),
                new StackTraceElement("net.minecraft.server.level.ServerPlayer", "doTick", "ServerPlayer.java", 1)});
        return bug;
    }

    private static Runnable throwing(RuntimeException failure) {
        return () -> {
            throw failure;
        };
    }

    @Test
    void anotherModsExceptionDisconnectsOnlyThisPlayer() throws Exception {
        TestConnection connection = new TestConnection();
        TestListener listener = listener(connection);
        assertDoesNotThrow(() -> AsyncIslandPlayerTicks.runUnderConnectionLoop(
                listener, throwing(bug("some.mod.Listener"))));
        assertEquals(1, connection.sent.size());
        ClientboundDisconnectPacket packet = (ClientboundDisconnectPacket) connection.sent.get(0);
        assertEquals("Internal server error", packet.reason().getString());
        assertTrue(connection.readOnly, "no further packet of this client is read");
        assertNull(RegionScheduler.workerFailureOrNull(), "the server goes on");
    }

    @Test
    void aNormalTickTouchesTheConnectionNowhere() throws Exception {
        TestConnection connection = new TestConnection();
        boolean[] ran = new boolean[1];
        AsyncIslandPlayerTicks.runUnderConnectionLoop(listener(connection), () -> ran[0] = true);
        assertTrue(ran[0]);
        assertTrue(connection.sent.isEmpty());
        assertFalse(connection.readOnly);
    }

    @Test
    void theHostOfASinglePlayerWorldStillStopsTheServer() throws Exception {
        TestConnection connection = new TestConnection();
        connection.memory = true;
        IllegalStateException bug = bug("some.mod.Listener");
        ReportedException crash = assertThrows(ReportedException.class,
                () -> AsyncIslandPlayerTicks.runUnderConnectionLoop(listener(connection), throwing(bug)));
        assertSame(bug, crash.getCause());
        assertEquals("Ticking memory connection", crash.getReport().getTitle());
        assertTrue(connection.sent.isEmpty());
    }

    @Test
    void fabroliasOwnFailureIsNoReasonToDisconnectAPlayer() throws Exception {
        TestConnection connection = new TestConnection();
        IllegalStateException own = bug("com.axalotl.fabrolia.common.regions.IslandCommands");
        assertSame(own, assertThrows(IllegalStateException.class,
                () -> AsyncIslandPlayerTicks.runUnderConnectionLoop(listener(connection), throwing(own))));
        assertTrue(connection.sent.isEmpty());
    }

    /** Inside vanilla's loop the exception reaches the loop itself, which disconnects the player. */
    @Test
    void theTickOnMainHandsTheExceptionToVanillasLoop() throws Exception {
        TestConnection connection = new TestConnection();
        IllegalStateException bug = bug("some.mod.Listener");
        assertSame(bug, assertThrows(IllegalStateException.class,
                () -> AsyncIslandPlayerTicks.runMainListenerTick(listener(connection), throwing(bug))));
        assertTrue(connection.sent.isEmpty());
        assertNull(RegionScheduler.workerFailureOrNull(), "no fatal failure was selected");
    }
}

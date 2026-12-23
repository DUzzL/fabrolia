package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.server.MinecraftServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;

/**
 * 2026-10-16/17/18 production stops: after SERVER_STOPPING stopped the region pool,
 * a queued A5 Main ingress drain handled play packets that vanilla's closed
 * PacketProcessor would have dropped, then tried to publish an owed entity ordinal
 * to the stopped pool. The failure escaped stopServer before the world was saved.
 */
@Isolated
@Timeout(60)
final class A5ShutdownIngressTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        NestedMainCommandTaskTest.bootstrapMinecraft();
    }

    @Test
    void aQueuedDecodedPacketOfANonAcceptingListenerIsNotHandled() {
        AtomicInteger handled = new AtomicInteger();
        AsyncIslandPlayerTicks.handle(new DecodedPacket(handled), new Listener(false));
        assertEquals(0, handled.get(), "vanilla's ListenerAndPacket.handle skips it");
        AsyncIslandPlayerTicks.handle(new DecodedPacket(handled), new Listener(true));
        assertEquals(1, handled.get());
    }

    @Test
    void inProcessEntriesKeepTheirOwnLifetimeRules() {
        AtomicInteger handled = new AtomicInteger();
        AsyncIslandPlayerTicks.handle(new InProcessPacket(handled), new Listener(false));
        assertEquals(1, handled.get(),
                "continuations model server-executor work, which vanilla still runs");
        assertTrue(AsyncIslandPlayerTicks.vanillaHandlesQueuedPacket(
                new InProcessPacket(handled), new Listener(false)));
        assertFalse(AsyncIslandPlayerTicks.vanillaHandlesQueuedPacket(
                new DecodedPacket(handled), new Listener(false)));
    }

    @Test
    void everyListenerLaneContinuationIsAnInProcessEntry() throws Exception {
        String continuations = TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPacketContinuations.java");
        assertEquals(4, TestSources.occurrences(continuations, "implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket"));
        assertEquals(4, TestSources.occurrences(continuations, "implements Packet<ServerGamePacketListenerImpl>"));
        String ticks = TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPlayerTicks.java");
        assertEquals(1, TestSources.occurrences(ticks, "implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket"));
        assertEquals(1, TestSources.occurrences(ticks, "implements Packet<ServerGamePacketListenerImpl>"));
    }

    @Test
    void packetGatesPrecedeEveryHandledBody() throws Exception {
        String ticks = TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPlayerTicks.java");
        String handle = section(ticks, "static void handle(Packet packet, PacketListener listener) {",
                "public static boolean vanillaContainsPacketFailure");
        int gate = handle.indexOf("if (!vanillaHandlesQueuedPacket(packet, listener)) {");
        int body = handle.indexOf("packet.handle(listener);");
        assertTrue(gate >= 0 && body > gate);
        String gates = section(ticks, "static boolean vanillaHandlesQueuedPacket(",
                "static boolean vanillaPacketIngressClosed(");
        assertTrue(gates.contains("packet instanceof InProcessListenerPacket"));
        assertTrue(gates.contains("!vanillaPacketIngressClosed(listener) && listener.shouldHandleMessage(packet)"));

        String drain = section(ticks, "private static void drainMainIngress(PlayerState state,",
                "private static boolean isOwnVenueIngressHead(");
        int sequence = drain.indexOf("hasInvalidBlockAckSequence(inbound.packet)");
        int sequenceGate = drain.indexOf(
                "vanillaHandlesQueuedPacket(inbound.packet, inbound.listener)", sequence);
        // 26.4: onPacketError lives on PacketProcessor.Handler, reached through one helper.
        int packetError = drain.indexOf("onPacketError(inbound.listener, inbound.packet,", sequence);
        assertTrue(sequence >= 0 && sequenceGate > sequence && packetError > sequenceGate,
                "vanilla checks the block-ack sequence inside the handler, after both gates");
    }

    @Test
    void anOwedEntityOrdinalRetiresWithoutABodyOnceStopServerBegan() throws Exception {
        String drain = section(TestSources.fabroliaSourceOrThrow("common/regions/AsyncIslandPlayerTicks.java"),
                "private static void drainMainIngress(PlayerState state,",
                "private static boolean isOwnVenueIngressHead(");
        int ordinal = drain.indexOf("if (inbound.entityOrdinal()) {");
        int closed = drain.indexOf("if (vanillaPacketIngressClosed(listener)) {", ordinal);
        int poll = drain.indexOf("state.mainIngress.pollFirst();", closed);
        int account = drain.indexOf("accountMainEntityOrdinalCompletionLocked(state, inbound);", poll);
        int next = drain.indexOf("continue;", account);
        int activation = drain.indexOf("state.activeMainEntityFallback = inbound;", ordinal);
        assertTrue(ordinal >= 0 && closed > ordinal && poll > closed && account > poll
                        && next > account && activation > next,
                "the shutdown retirement must precede activation and publication");
    }

    /**
     * The loaders' stopping event comes between vanilla's {@code stopped} flag and the close of its
     * packet processor. A portal transfer Fabrolia finishes there runs the server's queued tasks: a
     * player's drain met the entity body Main owed, asked the stopped pool for it, and the failure left
     * {@code stopServer} before players and worlds were saved.
     */
    @Test
    void theLoadersStoppingEventAlreadyRetiresTheOwedEntityBody() throws Exception {
        try (var f = new NestedMainCommandTaskTest.Fixture()) {
            MinecraftServer server = f.level.getServer();
            f.withIngressMain(() -> {
                f.bindServer(f.a);
                AtomicInteger decoded = new AtomicInteger();
                AtomicInteger inProcess = new AtomicInteger();
                f.oweEntityBody(f.a);
                f.enqueue(f.a, new AsyncIslandPlayerTicks.InboundPacket(
                        new DecodedPacket(decoded), f.a.connection));
                f.enqueue(f.a, new AsyncIslandPlayerTicks.InboundPacket(
                        new InProcessPacket(inProcess), f.a.connection));
                assertEquals(1, f.a.state.owedMainEntityOrdinals);
                assertFalse(AsyncIslandPlayerTicks.vanillaPacketIngressClosed(f.a.connection), "the server runs");

                TestUnsafe.set(MinecraftServer.class, server, "stopped", true);
                TestUnsafe.set(RegionScheduler.class, null, "active", false);
                try {
                    assertTrue(AsyncIslandPlayerTicks.vanillaPacketIngressClosed(f.a.connection));
                    f.runAll(List.of());
                } finally {
                    TestUnsafe.set(RegionScheduler.class, null, "active", true);
                }
                assertNull(RegionScheduler.workerFailureOrNull());
                assertEquals(0, f.a.state.owedMainEntityOrdinals);
                assertEquals(0, decoded.get(), "vanilla handles no queued packet any more");
                assertEquals(1, inProcess.get(), "the server's own queued work still runs");
                f.assertDrained();
            });
        }
    }

    private record Listener(boolean accepting) implements PacketListener {
        @Override public PacketFlow flow() { return PacketFlow.SERVERBOUND; }
        @Override public ConnectionProtocol protocol() { return ConnectionProtocol.PLAY; }
        @Override public void onDisconnect(DisconnectionDetails details) {}
        @Override public boolean isAcceptingMessages() { return accepting; }
    }

    private record DecodedPacket(AtomicInteger handled) implements Packet<PacketListener> {
        @Override public PacketType<? extends Packet<PacketListener>> type() { return null; }
        @Override public void handle(PacketListener listener) { handled.incrementAndGet(); }
    }

    private record InProcessPacket(AtomicInteger handled)
            implements Packet<PacketListener>, InProcessListenerPacket {
        @Override public PacketType<? extends Packet<PacketListener>> type() { return null; }
        @Override public void handle(PacketListener listener) { handled.incrementAndGet(); }
    }
}

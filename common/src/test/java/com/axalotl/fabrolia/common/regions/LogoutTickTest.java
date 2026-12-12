package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.Connection;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 26.4 (owner question 13, the logout tick): a listener tick outside vanilla's connection loop
 * makes that loop's two checks around it, and a channel still open after it counts as open for the
 * loop of the same tick, so the disconnect tick keeps the entity body and loses doTick.
 */
class LogoutTickTest {

    @Test
    void aConnectionWithoutAPlayListenerKeepsVanillaAdmission() throws Exception {
        Connection noListener = (Connection) unsafe().allocateInstance(Connection.class);
        assertTrue(AsyncIslandPlayerTicks.connectedForConnectionTick(noListener, true, true));
        assertFalse(AsyncIslandPlayerTicks.connectedForConnectionTick(noListener, false, true),
                "a closed connection without a play listener is never kept");
    }

    @Test
    void bothConnectionChecksAreWrapped() throws Exception {
        String loop = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/network/ServerConnectionListenerMixin.java"));
        assertTrue(loop.contains("@Mixin(ServerConnectionListener.class)")
                        && loop.contains("target = \"Lnet/minecraft/network/Connection;isConnected()Z\"")
                        && loop.contains("connectedForConnectionTick(connection, original.call(connection), true)"),
                "the loop's check is wrapped and counted");
        String connection = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/network/ConnectionIslandPlayerMixin.java"));
        int wrap = connection.indexOf("private boolean fabrolia$connectedAfterListenerTick(");
        assertTrue(wrap > 0 && connection.indexOf("connection, original.call(connection), false);", wrap) > wrap,
                "Connection.tick's check after the listener tick is wrapped, not counted");
        String mixins = Files.readString(Path.of("src/main/resources/fabrolia.common.mixins.json"));
        assertTrue(mixins.contains("\"network.ServerConnectionListenerMixin\""), "the loop mixin is registered");
    }

    @Test
    void mainWaitsForTheIslandTurnOfAClosedPlayerBeforeItsLoop() throws Exception {
        String v2 = source("RegionalPlayerEntityTicksV2.java");
        int order = v2.indexOf("PlayerTickOrder.beforeConnections(server);");
        int wait = v2.indexOf("AsyncIslandPlayerTicks.awaitClosedPlayerTurns(server);", order);
        int land = v2.indexOf("AsyncIslandPlayerTicks.landBeforeConnections(server);", wait);
        assertTrue(order > 0 && wait > order && land > wait,
                "the closed players' island turns of T run before the owed bodies and the connection loop");

        String a5 = source("AsyncIslandPlayerTicks.java");
        int start = a5.indexOf("public static void awaitClosedPlayerTurns(MinecraftServer server) {");
        int end = a5.indexOf("private static boolean closedTurnPending(", start);
        String body = a5.substring(start, end);
        int closed = body.indexOf("if (connection.isConnected()) continue;");
        int done = body.indexOf("island.logicalTick >= t) continue;", closed);
        int lagging = body.indexOf("island.logicalTick < t - PlayerTickOrder.ACTIVE_TICKS", done);
        int held = body.indexOf("IslandCommands.mainHoldsAnyClaim()", lagging);
        int bound = body.indexOf("long deadline = start + PlayerTickOrder.WAIT_NANOS;", held);
        int timeout = body.indexOf("CLOSED_TURN_TIMEOUTS.increment();", bound);
        int pump = body.indexOf("IslandCommands.drainRoutedBatchUntil(deadline);", timeout);
        assertTrue(start > 0 && closed > 0 && done > closed && lagging > done && held > lagging
                        && bound > held && timeout > bound && pump > timeout,
                "only closed players of an island not done with T; lagging and held cases skip; bounded and pumping");
    }

    @Test
    void countersReachTheDiagnosticsLine() throws Exception {
        String order = source("PlayerTickOrder.java");
        assertTrue(order.contains("\" d12ClosedListenerSkips=\"")
                        && order.contains("\" d12ClosedListenerDeferrals=\"")
                        && order.contains("\" d12DisconnectsAfterIslandListener=\"")
                        && order.contains("\" d12ClosedTurnWaits=\"")
                        && order.contains("\" d12ClosedTurnTimeouts=\"")
                        && order.contains("\" d12ClosedTurnLagging=\""),
                "the counters reach the d12 diagnostics line");
    }

    private static Unsafe unsafe() throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    private static String source(String name) throws Exception {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/regions/" + name));
    }
}

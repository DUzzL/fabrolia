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
    void islandLateHalfTicksItsListenerLikeTheConnectionLoop() throws Exception {
        String a5 = source("AsyncIslandPlayerTicks.java");
        int body = a5.indexOf("private static boolean runOneLateBody(");
        int record = a5.indexOf("pending.state.lastIslandListenerServerTick = server.getTickCount();", body);
        int loop = a5.indexOf("tickListenerAsConnectionLoop(pending.state, pending.listener, server, () -> {", record);
        int tick = a5.indexOf("pending.listener.tick();", loop);
        int departure = a5.indexOf("NetherPortalTransfers.completeTickLocalDeparture(pending.player);", tick);
        assertTrue(body > 0 && record > body && loop > record && tick > loop && departure > tick,
                "the island's late half runs its listener tick through the connection-loop checks");
    }

    @Test
    void bothVanillaChecksSurroundTheListenerTick() throws Exception {
        String a5 = source("AsyncIslandPlayerTicks.java");
        int helper = a5.indexOf("private static boolean tickListenerAsConnectionLoop(");
        int end = a5.indexOf("public static boolean connectedForConnectionTick(", helper);
        String body = a5.substring(helper, end);
        int connection = body.indexOf("fabrolia$getConnection();");
        int pre = body.indexOf("if (!connection.isConnected()) {", connection);
        int seen = body.indexOf("loopSawOpen = state.loopOpenTick == turnTick;", pre);
        int consume = body.indexOf("if (loopSawOpen) state.loopOpenTick = Integer.MIN_VALUE;", seen);
        int skip = body.indexOf("CLOSED_LISTENER_SKIPS.increment();", consume);
        int afterLoop = body.indexOf("CLOSED_LISTENER_AFTER_LOOP.increment();", skip);
        int lateTick = body.indexOf("tick.run();", afterLoop);
        int tick = body.indexOf("tick.run();", lateTick + 1);
        int post = body.indexOf("if (connection.isConnected()) {", tick);
        int latch = body.indexOf("state.connectedThroughTick = server.getTickCount();", post);
        assertTrue(helper > 0 && connection > 0 && pre > connection && seen > pre && consume > seen
                        && skip > consume && afterLoop > skip && lateTick > afterLoop && tick > lateTick
                        && post > tick && latch > post,
                "closed before the loop: skipped; closed after the loop of this tick found it open: runs once;"
                        + " closed during: dropped this tick; open after: open for this tick's loop");
        assertFalse(body.contains("isAcceptingMessages"),
                "the loop reads the connection, not the listener's config-switch-aware check");
        assertTrue(a5.contains("System.getProperty(\"fabrolia.d12.closedListener\", \"true\")"),
                "the fix is on by default and has a switch");
    }

    @Test
    void mainKeepsOnlyAnUnhandledConnectionOfTheSameTick() throws Exception {
        String a5 = source("AsyncIslandPlayerTicks.java");
        int start = a5.indexOf("public static boolean connectedForConnectionTick(");
        int end = a5.indexOf("\n    }\n", start);
        String body = a5.substring(start, end);
        assertTrue(body.contains("if (!CLOSED_LISTENER_SKIP) return connected;")
                        && body.contains("if (loop) noteLoopOpen(connection);")
                        && body.contains("player.hasDisconnected()")
                        && body.contains("state.mainDisconnectPending")
                        && body.contains("state.connectedThroughPlayer != player")
                        && body.contains("state.connectedThroughTick != server.getTickCount()")
                        && body.contains("isPhysicalServerThread(server)")
                        && body.contains("if (loop) CLOSED_LISTENER_DEFERRALS.increment();"),
                "only an open-after-tick latch of this server tick, for this player, keeps a closed connection");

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
        String a5 = source("AsyncIslandPlayerTicks.java");
        int run = a5.indexOf("public static void runPhysicalMainDisconnect(");
        int note = a5.indexOf("noteDisconnectAfterIslandListener(listener, server);", run);
        int begin = a5.indexOf("MainDisconnectScope scope = beginPhysicalMainDisconnect(listener, server);", note);
        assertTrue(run > 0 && note > run && begin > note,
                "the diagnostic reads the latch before the disconnect body");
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

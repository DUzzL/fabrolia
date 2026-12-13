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
        int record = a5.indexOf("pending.state.lastIslandListenerServerTick = turnTick;", body);
        int loop = a5.indexOf(
                "tickListenerAsConnectionLoop(pending.state, pending.listener, turnTick, pending.unitL, () -> {",
                record);
        int tick = a5.indexOf("pending.listener.tick();", loop);
        int departure = a5.indexOf("NetherPortalTransfers.completeTickLocalDeparture(pending.player);", tick);
        assertTrue(body > 0 && record > body && loop > record && tick > loop && departure > tick,
                "the island's late half runs its listener tick through the connection-loop checks");
    }

    @Test
    void bothVanillaChecksSurroundTheListenerTick() throws Exception {
        String a5 = source("AsyncIslandPlayerTicks.java");
        int helper = a5.indexOf("private static boolean tickListenerAsConnectionLoop(");
        int beginAt = a5.indexOf("private static ListenerTurnAdmission beginListenerOutsideLoop(", helper);
        int finishAt = a5.indexOf("private static void finishListenerOutsideLoop(", beginAt);
        int end = a5.indexOf("public static void awaitClosedPlayerTurns(", finishAt);
        assertTrue(helper > 0 && beginAt > helper && finishAt > beginAt && end > finishAt,
                "the helper, its two checks and the closed-turn wait keep their order");

        String around = a5.substring(helper, beginAt);
        int admit = around.indexOf("ListenerTurnAdmission admission = beginListenerOutsideLoop(");
        int skipped = around.indexOf("if (admission == ListenerTurnAdmission.SKIP) return false;", admit);
        int run = around.indexOf("tick.run();", skipped);
        int after = around.indexOf("finishListenerOutsideLoop(state, listener, turnTick, unitL, admission);", run);
        assertTrue(admit > 0 && skipped > admit && run > skipped && after > run,
                "the check before the listener tick may skip it; the check after it follows the tick");

        String before = a5.substring(beginAt, finishAt);
        int off = before.indexOf("if (!CLOSED_LISTENER_SKIP) return ListenerTurnAdmission.UNCHECKED;");
        int connection = before.indexOf("fabrolia$getConnection();", off);
        int open = before.indexOf("if (connection.isConnected()) {", connection);
        int admitted = before.indexOf("return ListenerTurnAdmission.OPEN;", open);
        int seen = before.indexOf("if (latestOpen || retainedOpen) {", admitted);
        int afterLoop = before.indexOf("CLOSED_LISTENER_AFTER_LOOP.increment();", seen);
        int once = before.indexOf("return ListenerTurnAdmission.OPEN_AT_LOOP;", afterLoop);
        int skip = before.indexOf("CLOSED_LISTENER_SKIPS.increment();", once);
        int dropped = before.indexOf("return ListenerTurnAdmission.SKIP;", skip);
        assertTrue(off > 0 && connection > off && open > connection && admitted > open && seen > admitted
                        && afterLoop > seen && once > afterLoop && skip > once && dropped > skip,
                "open: runs; closed after the loop of this tick found it open: runs once; closed before: skipped");

        String afterTick = a5.substring(finishAt, end);
        int onlyOpen = afterTick.indexOf("if (admission != ListenerTurnAdmission.OPEN) return;");
        int closedDuring = afterTick.indexOf("if (!connection.isConnected()) {", onlyOpen);
        int counted = afterTick.indexOf("CLOSED_LISTENER_CLOSED_DURING.increment();", closedDuring);
        int latch = afterTick.indexOf("state.connectedThroughTick = turnTick;", counted);
        int latchPlayer = afterTick.indexOf("state.connectedThroughPlayer = listener.player;", latch);
        assertTrue(onlyOpen > 0 && closedDuring > onlyOpen && counted > closedDuring && latch > counted
                        && latchPlayer > latch,
                "closed during the listener tick: dropped this tick; open after it: open for this tick's loop");

        assertFalse(a5.substring(helper, end).contains("isAcceptingMessages"),
                "the loop reads the connection, not the listener's config-switch-aware check");
        assertTrue(a5.contains("System.getProperty(\"fabrolia.d12.closedListener\", \"true\")"),
                "the fix is on by default and has a switch");

        // The listener tick a source island hands to Main keeps both checks: admission at the
        // source slot, the check after the tick where Main runs it. No third caller bypasses them.
        int handoff = a5.indexOf("private static void handOwedListenerTickToMain(");
        int handoffAdmit = a5.indexOf("ListenerTurnAdmission admission = beginListenerOutsideLoop(", handoff);
        int replay = a5.indexOf("private static void replayTransferredLate(", handoffAdmit);
        int replayTick = a5.indexOf("pending.listener.tick();", replay);
        int replayFinish = a5.indexOf(
                "finishListenerOutsideLoop(state, pending.listener, pending.mainListenerServerTick,", replayTick);
        assertTrue(handoff > 0 && handoffAdmit > handoff && replay > handoffAdmit && replayTick > replay
                        && replayFinish > replayTick,
                "the transferred listener tick is admitted at its source slot and checked after Main runs it");
        assertTrue(count(a5, "beginListenerOutsideLoop(") == 3 && count(a5, "finishListenerOutsideLoop(") == 3,
                "only the island's late half and the transferred slot tick a listener outside the loop");
    }

    @Test
    void mainKeepsOnlyAnUnhandledConnectionOfTheSameTick() throws Exception {
        String a5 = source("AsyncIslandPlayerTicks.java");
        int start = a5.indexOf("public static boolean connectedForConnectionTick(");
        int end = a5.indexOf("\n    }\n", start);
        assertTrue(start > 0 && end > start, "Main's connection check exists");
        String body = a5.substring(start, end);
        assertTrue(body.contains("if (!CLOSED_LISTENER_SKIP || connected && !loop) return connected;")
                        && body.contains("isPhysicalServerThread(server)")
                        && body.contains("state.loopOpenTick = tick;")
                        && body.contains("if (player == null || player.hasDisconnected()) return false;")
                        && body.contains("state.mainDisconnectPending")
                        && body.contains("state.connectedThroughPlayer != player")
                        && body.contains("state.connectedThroughTick != tick")
                        && body.contains("if (loop) CLOSED_LISTENER_DEFERRALS.increment();"),
                "only an open-after-tick latch of this server tick, for this player, keeps a closed connection");
    }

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
        String a5 = source("AsyncIslandPlayerTicks.java");
        int run = a5.indexOf("private static void runPhysicalMainDisconnect(");
        int note = a5.indexOf("if (deferred == null) noteDisconnectAfterIslandListener(listener, server);", run);
        int begin = a5.indexOf(
                "MainDisconnectScope scope = beginPhysicalMainDisconnect(listener, server, disconnect, deferred);",
                note);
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

    private static int count(String text, String needle) {
        int n = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) n++;
        return n;
    }
}

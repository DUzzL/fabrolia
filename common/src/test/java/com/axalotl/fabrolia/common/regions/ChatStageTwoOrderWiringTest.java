package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;

/**
 * Found while testing the 3.3.0 pre-release 2 respawn fix: a dead Main-owned player sent a command
 * and then its respawn. The command's first stage ran inside the player's Main ingress handler and
 * appended its second stage behind the respawn; the respawn ran first, and its wait for the spawn
 * chunk pumped the command task into a second handler body ("A5 Main ingress entered two handler
 * bodies concurrently"). Vanilla queues the second stage when the packet arrives, ahead of the
 * respawn.
 */
class ChatStageTwoOrderWiringTest {

    @Test
    void bothChatSecondStagesUseTheArrivalOrderedPublication() throws Exception {
        String continuations = TestSources.commonSource("regions/AsyncIslandPacketContinuations.java");
        String command = section(continuations, "public static Runnable enqueueMainCommand(",
                "public static <T> T register(");
        assertTrue(command.contains("AsyncIslandPlayerTicks.enqueueChatStageTwo(\n                packet, owner.listener);"));
        assertFalse(command.contains("AsyncIslandPlayerTicks.enqueuePacket("));
        String message = section(continuations, "public static boolean enqueueMainChatStageTwo(",
                "public static Runnable enqueueMainCommand(");
        assertTrue(message.contains("AsyncIslandPlayerTicks.enqueueChatStageTwo("));

        String mixin = TestSources.commonSource("mixin/server/ServerGamePacketListenerDeferredContinuationMixin.java");
        String chat = section(mixin, "private void fabrolia$publishChatStageOneBeforeMainEmpty(",
                "private void fabrolia$frameUnsignedPlayerCommand(");
        assertTrue(chat.contains("AsyncIslandPacketContinuations.enqueueMainCommand("));
        assertTrue(chat.contains("AsyncIslandPacketContinuations.enqueueMainChatStageTwo(\n"
                + "                        owner, \"chat-stage-one\", handler);"));
    }

    @Test
    void aSecondStageFromInsideTheListenersHandlerGoesToTheFifoHead() throws Exception {
        String a5 = TestSources.commonSource("regions/AsyncIslandPlayerTicks.java");
        String publish = section(a5, "public static boolean enqueueChatStageTwo(",
                "Pure decoded-input validation");
        int main = publish.indexOf("physicalMain(game.player) == MinecraftThreadCheck.YES");
        int active = publish.indexOf("state.mainIngressHandlerActive && state.mainIngressScheduled", main);
        // Nothing goes ahead of a Nether transfer's marker.
        int nether = publish.indexOf("&& state.netherReservation == null", active);
        int phase = publish.indexOf("state.session.view().phase() == IslandPlayerTurnSession.Phase.MAIN", nether);
        int head = publish.indexOf("state.mainIngress.addFirst(new InboundPacket(packet, listener));", phase);
        int fallback = publish.indexOf("return enqueuePacket(packet, listener);", head);
        assertTrue(main > 0 && active > main && nether > active && phase > nether
                && head > phase && fallback > head);
    }

    @Test
    void aCommandTaskPumpedUnderAHandlerOfItsListenerWaits() throws Exception {
        String a5 = TestSources.commonSource("regions/AsyncIslandPlayerTicks.java");
        String drain = section(a5, "static void drainExactMainCommand(",
                "private static void failExactMainCommand(String message) {");
        assertEquals(4, TestSources.occurrences(drain, "exactMainCommandMustWaitLocked("),
                "the first check, its deferral recheck, the late check and its recheck");
        assertEquals(0, TestSources.occurrences(drain, "exactMainCommandBlockedLocked("));
        String mustWait = section(a5, "private static boolean exactMainCommandMustWaitLocked(",
                "The original/deferred tagged TickTask itself is the retained drain owner.");
        assertTrue(mustWait.contains("return blocked || ownListenerBodyBelowLocked(state, listener, packet);"));
        String below = section(a5, "private static boolean ownListenerBodyBelowLocked(",
                "private static boolean parkBehindOwnMainLeaseLocked(");
        assertTrue(below.contains("return state.mainIngressHandlerActive || state.mainExecutionLeases > 0\n"
                + "                || AsyncIslandPacketContinuations.exactMainCommandListenerTaskBelow(packet, listener);"),
                "a handler body, the listener's own leased Main body or a command task of the same listener"
                        + " further up the stack");
    }
}

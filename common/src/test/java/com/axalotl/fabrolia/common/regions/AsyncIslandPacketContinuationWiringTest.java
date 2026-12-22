package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import net.minecraft.network.protocol.Packet;
import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.regions.AsyncIslandPacketPolicy.Lane.MAIN_FIFO;
import static com.axalotl.fabrolia.common.testsupport.TestSources.occurrences;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncIslandPacketContinuationWiringTest {
    @Test
    void internalContinuationPacketsFailClosedToMain() {
        for (Class<?> nested : AsyncIslandPacketContinuations.class.getDeclaredClasses()) {
            if (Packet.class.isAssignableFrom(nested)) {
                assertSame(MAIN_FIFO, AsyncIslandPacketPolicy.classifyType(nested));
            }
        }
    }

    /**
     * Vanilla runs the second part of a chat message, a signed command argument, a sign's text and a book
     * for whoever is {@code listener.player} by then. Bound to the player's life, a teleport, a mount or a
     * respawn in between made the message disappear without a trace.
     */
    @Test
    void workOfAClientPacketOutlivesTheLifeOfThePlayerThatSentIt() throws Exception {
        String mixin = TestSources.commonSource("mixin/server/ServerGamePacketListenerDeferredContinuationMixin.java");
        assertFalse(mixin.contains("AsyncIslandPacketContinuations.enqueueMain("));
        assertEquals(2, occurrences(mixin, "AsyncIslandPacketContinuations.enqueueListener("),
                "the sign's text and the chat broadcast");

        String continuations = TestSources.commonSource("regions/AsyncIslandPacketContinuations.java");
        for (String route : new String[] {
                section(continuations, "public static boolean enqueuePlayer(", "public static boolean enqueueListener("),
                section(continuations, "public static boolean enqueueListener(", "public static boolean enqueueMain("),
                section(continuations, "public static boolean enqueueMainChatStageTwo(",
                        "public static Runnable enqueueMainCommand("),
                section(continuations, "private record ListenerContinuationPacket(",
                        "private record ChatSessionPublicationPacket(")}) {
            assertTrue(route.contains("connectionStays(owner"));
            assertFalse(route.contains("isCurrent("), "the player's life does not count");
            assertFalse(route.contains("owner.player"), "the player may be another one by now");
        }
        assertTrue(section(continuations, "public static TaskChainer mainTaskChainer(",
                "private static boolean isCurrent(ContinuationOwner owner").contains("enqueueListener(owner, label, body)"));
    }

    /** A portal, the End credits and a held map belong to one life of the player. */
    @Test
    void workOfOnePlayerLifeEndsWithIt() throws Exception {
        String continuations = TestSources.commonSource("regions/AsyncIslandPacketContinuations.java");
        assertTrue(section(continuations, "public static boolean enqueueMain(",
                "public static boolean enqueueMainChatStageTwo(")
                .contains("if (!isCurrent(owner, owner.listener)) return true;"));
        assertTrue(section(continuations, "private record MainContinuationPacket(",
                "private record ListenerContinuationPacket(")
                .contains("if (isCurrent(owner, listener) && !disconnected(owner)) {"));
    }
}

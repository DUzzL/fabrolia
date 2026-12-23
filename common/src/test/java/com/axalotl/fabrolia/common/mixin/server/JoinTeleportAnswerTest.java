package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.FieldInsnNode;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The client's answer to the join teleport may reach Main before the listener has ticked once. */
final class JoinTeleportAnswerTest {
    private static final class Listener extends ServerGamePacketListenerIslandMixin {
        int resets;
        @Override public void resetPosition() { resets++; }
    }

    @Test
    void onlyTheAnswerBeforeTheFirstTickMovesTheAnchorToThePlayer() throws Exception {
        var guard = ServerGamePacketListenerIslandMixin.class.getDeclaredMethod(
                "fabrolia$measureFirstMoveFromThePlayer", ServerboundAcceptTeleportationPacket.class, CallbackInfo.class);
        guard.setAccessible(true);
        Listener listener = new Listener();
        guard.invoke(listener, null, null);
        assertEquals(1, listener.resets);
        set(ServerGamePacketListenerIslandMixin.class, listener, "tickCount", 1);
        guard.invoke(listener, null, null);
        assertEquals(1, listener.resets, "after a tick the check measures from that tick, as in vanilla");
    }

    /** The guard can go when vanilla asks here as well. */
    @Test
    void vanillaAsksForTheFirstTickOnlyInTheMovePacket() throws Exception {
        assertTrue(readsTickCount("handleMovePlayer"));
        assertFalse(readsTickCount("handleAcceptTeleportPacket"));
    }

    private static boolean readsTickCount(String method) throws Exception {
        for (var insn : TestAsm.method(TestAsm.readClass(TestAsm.readClassBytes(ServerGamePacketListenerImpl.class)), method)
                .instructions) {
            if (insn instanceof FieldInsnNode field && field.name.equals("tickCount")) return true;
        }
        return false;
    }
}

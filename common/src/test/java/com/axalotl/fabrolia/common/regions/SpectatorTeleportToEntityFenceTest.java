package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.server.PlayerInteractionOwnerMixin;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ServerboundTeleportToEntityPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spectator entity teleports drain on Main in MAIN phase, where {@link AsyncIslandPlayerLifecycle}
 * does not fence {@code ServerPlayer.teleport}; the packet handler must fence lookup and teleport.
 */
class SpectatorTeleportToEntityFenceTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void mainPhaseSpectatorIsNotFencedByPlayerLifecycleAlone() throws Exception {
        ServerPlayer spectator = TestUnsafe.allocate(ServerPlayer.class);
        assertSame(AsyncIslandPacketPolicy.Lane.MAIN_FIFO,
                AsyncIslandPacketPolicy.classifyType(ServerboundTeleportToEntityPacket.class));
        assertFalse(AsyncIslandPlayerLifecycle.participatesInLifecycle(spectator),
                "a MAIN-phase spectator has no attached island owner, so ServerPlayer.teleport gets Scope.NOOP");
    }

    @Test
    void handleTeleportToEntityPacketFencesSpectatorsAndSkipsNonSpectators() throws Exception {
        ClassNode mixin = TestAsm.readClass(PlayerInteractionOwnerMixin.class);
        MethodNode handler = TestAsm.method(mixin, "fabrolia$fenceTeleportToEntity",
                "(Lnet/minecraft/network/protocol/game/ServerboundTeleportToEntityPacket;"
                        + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)V");
        var wrap = TestAsm.annotation(handler,
                "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
        assertNotNull(wrap);
        assertEquals(List.of("handleTeleportToEntityPacket"), TestAsm.annotationValue(wrap, "method"));
        assertTrue(TestAsm.hasCall(handler, AsyncIslandPlayerTicks.class.getName().replace('.', '/'),
                "runVanillaPacketBody"));

        String body = TestSources.section(
                TestSources.fabroliaSource("common/mixin/server/PlayerInteractionOwnerMixin.java"),
                "private void fabrolia$fenceTeleportToEntity(", "@WrapMethod(method = \"handlePlayerAction\")");
        int guard = body.indexOf("fabrolia$rawEntry() || !this.player.isSpectator()");
        int fence = body.indexOf("runFencedMainMutation(");
        assertTrue(guard >= 0 && fence > guard, body);
    }
}

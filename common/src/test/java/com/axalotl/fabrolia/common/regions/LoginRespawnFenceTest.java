package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.MethodNode;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A login and a respawn change several places of the world one after the other. No island tick comes in between, as in
 * vanilla. The lifecycle lease alone stops the islands only for a player that one of them ticks.
 */
class LoginRespawnFenceTest {

    private static final String READY = "net/minecraft/server/network/config/PrepareSpawnTask$Ready";

    /** The shape of vanilla's login on which the mixin builds. */
    @Test
    void vanillaWaitsForTheEntitiesFirstAndPlacesThePlayerThen() throws Exception {
        MethodNode spawn = method(readClass(READY), "spawn", "(Lnet/minecraft/network/Connection;"
                + "Lnet/minecraft/server/network/CommonListenerCookie;)Lnet/minecraft/server/level/ServerPlayer;");
        int wait = callIndex(spawn, "net/minecraft/server/level/ServerLevel", "waitForEntities");
        int place = callIndex(spawn, "net/minecraft/server/players/PlayerList", "placeNewPlayer");
        assertTrue(wait >= 0 && wait < place, "the wait comes before anything that needs the fence");
        assertEquals(org.objectweb.asm.Opcodes.ICONST_3, spawn.instructions.toArray()[wait - 1].getOpcode(),
                "the mixin waits for the same radius");
    }

    @Test
    void theWholeLoginRunsUnderOneFence() throws Exception {
        String login = TestSources.fabroliaSourceOrThrow("common/mixin/server/PrepareSpawnReadyMixin.java");
        int wait = login.indexOf("this.spawnLevel.waitForEntities(");
        int fence = login.indexOf("AsyncIslandPlayerTicks.runFencedMainMutation(");
        int vanilla = login.indexOf("player[0] = original.call(connection, cookie)");
        assertTrue(wait > 0 && wait < fence && fence < vanilla, "Main waits for chunks while the islands go on");
        assertTrue(TestSources.resourceOrThrow("fabrolia.common.mixins.json").contains("\"server.PrepareSpawnReadyMixin\""));
    }

    /** Fake players and respawns by mods do not come through the packets. */
    @Test
    void placeAndRespawnTakeTheFenceBeforeTheLease() throws Exception {
        String list = TestSources.fabroliaSourceOrThrow("common/mixin/server/PlayerListMixin.java");
        assertTrue(list.contains("fabrolia$betweenIslandTicks(\"a player's login\", () -> fabrolia$withPlayerLifecycleLease("));
        assertTrue(list.contains("fabrolia$betweenIslandTicks(\"a player's respawn\", () -> fabrolia$withPlayerLifecycleLease("));
    }

    /** Vanilla goes on with the new player after the respawn, and ignores the button of a living one. */
    @Test
    void theRespawnButtonHoldsTheFenceToTheEnd() throws Exception {
        String packets = TestSources.fabroliaSourceOrThrow("common/mixin/server/PlayerInteractionOwnerMixin.java");
        assertTrue(packets.contains("runVanillaPacketBody(this::withRespawnFence, () -> original.call(packet))"));
        int from = packets.indexOf("private void withRespawnFence(Runnable body)");
        String gate = packets.substring(from, packets.indexOf("\n    }\n", from));
        assertTrue(gate.contains("!this.player.wonGame && this.player.getHealth() > 0.0F) body.run();"),
                "a living player's client cannot stop the islands with it");
    }
}

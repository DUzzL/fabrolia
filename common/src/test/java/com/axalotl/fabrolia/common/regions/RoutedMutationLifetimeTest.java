package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks.ClientRoutedOffer;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks.InboundPacket;
import com.axalotl.fabrolia.common.regions.NestedMainCommandTaskTest.CheckedBody;
import com.axalotl.fabrolia.common.regions.NestedMainCommandTaskTest.Fixture;
import com.axalotl.fabrolia.common.regions.NestedMainCommandTaskTest.InProcess;
import com.axalotl.fabrolia.common.regions.NestedMainCommandTaskTest.TestPlayer;
import example.foreignmod.ForeignMod;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 3.3.1: a {@code /player} command of Carpet, or the text of a book, that waited in a player's ingress
 * while the player left, died or respawned stopped the server.
 */
@Isolated
@Timeout(20)
final class RoutedMutationLifetimeTest {

    private final List<String> effects = new ArrayList<>();

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    /** {@code /player Bot dropStack all} and {@code /kill Bot} in one tick: Carpet has dropped the items first. */
    @Test
    void aDisconnectRunsTheCommandsThatCameBeforeIt() throws Exception {
        withPlayers(f -> {
            f.enqueue(f.a, new InboundPacket(new InProcess(() -> effects.add("packet")), f.a.connection));
            command(f.a, () -> effects.add("drop"));
            command(f.a, () -> effects.add("stop"));
            disconnect(f);
            f.runAll(List.of());
            assertEquals(List.of("drop", "stop", "disconnect"), effects);
            assertLeft(f.a);
        });
    }

    /** The bot ticks on its island: the command asks for a handoff, whose end is queued before the disconnect. */
    @Test
    void aCommandForAPlayerOfAnIslandRunsBeforeTheDisconnect() throws Exception {
        for (boolean disconnectFirst : new boolean[]{false, true}) {
            effects.clear();
            withPlayers(f -> {
                attach(f);
                command(f.a, () -> effects.add("stop"));
                TickTask closer = f.mainTasks.remove();
                MinecraftServer server = f.level.getServer();
                TickTask disconnect = new TickTask(server.getTickCount(), () -> disconnect(f));
                f.mainTasks.add(disconnectFirst ? disconnect : closer);
                f.mainTasks.add(disconnectFirst ? closer : disconnect);
                f.runAll(List.of());
                assertEquals(List.of("stop", "disconnect"), effects);
                assertLeft(f.a);
            });
        }
    }

    @Test
    void aFailingCommandNeitherStopsTheServerNorTheDisconnect() throws Exception {
        withPlayers(f -> {
            command(f.a, () -> { throw ForeignMod.exception("a mod's command"); });
            command(f.a, () -> effects.add("next"));
            f.runAll(List.of());
            command(f.a, () -> { throw ForeignMod.exception("a mod's command"); });
            command(f.a, () -> effects.add("last"));
            disconnect(f);
            assertEquals(List.of("next", "last", "disconnect"), effects);
        });
    }

    /** Carpet finds a dead player in the player list until the respawn and works on them. */
    @Test
    void aCommandWorksOnAPlayerWhoDied() throws Exception {
        withPlayers(f -> {
            set(Entity.class, f.a, "removalReason", Entity.RemovalReason.KILLED);
            command(f.a, () -> effects.add("stop"));
            f.runAll(List.of());
            assertEquals(List.of("stop"), effects);
        });
    }

    /** The respawn packet was first: the command's player object is out of use, the book is the new player's. */
    @Test
    void aRespawnEndsTheCommandButNotTheWorkOfTheConnection() throws Exception {
        withPlayers(f -> {
            f.enqueue(f.a, new InboundPacket(new InProcess(() -> {
                try {
                    TestPlayer fresh = f.player("player A", 3L);
                    fresh.state = f.a.state;
                    fresh.connection = f.a.connection;
                    f.a.connection.player = fresh;
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                effects.add("respawn");
            }), f.a.connection));
            command(f.a, () -> effects.add("stop"));
            assertEquals(ClientRoutedOffer.ACCEPTED, AsyncIslandPlayerTicks.offerClientRoutedMutation(
                    f.a, "book", (runtime, region, island) -> effects.add("book")));
            f.runAll(List.of());
            assertEquals(List.of("respawn", "book"), effects);
            assertEquals(0, f.a.state.routedIngressCount);
        });
    }

    @Test
    void nothingIsAcceptedForAPlayerWhoIsLeaving() throws Exception {
        withPlayers(f -> {
            AsyncIslandPlayerTicks.runPhysicalMainDisconnect(f.a.connection, f.level.getServer(),
                    () -> command(f.a, () -> effects.add("during")));
            command(f.a, () -> effects.add("after"));
            assertEquals(ClientRoutedOffer.DROPPED, AsyncIslandPlayerTicks.offerClientRoutedMutation(
                    f.a, "book", (runtime, region, island) -> effects.add("book")));
            f.runAll(List.of());
            assertEquals(List.of(), effects);
            assertLeft(f.a);
        });
    }

    private interface PlayersBody { void run(Fixture fixture) throws Exception; }

    private static void withPlayers(PlayersBody body) throws Exception {
        AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(TestPlayer.class);
        try (Fixture f = new Fixture()) {
            CheckedBody onMain = () -> {
                body.run(f);
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
            };
            f.withIngressMain(onMain);
        } finally {
            AsyncIslandPlayerTicks.classifyAsRealPlayerForTest(null);
        }
    }

    /** What the mixin on Carpet's {@code /player} does; true: Carpet's own call is not made. */
    private static void command(TestPlayer player, Runnable body) {
        assertTrue(AsyncIslandPlayerTicks.enqueueRoutedMutation(player, "action-pack",
                (runtime, region, island) -> body.run()));
    }

    private void disconnect(Fixture f) {
        AsyncIslandPlayerTicks.runPhysicalMainDisconnect(f.a.connection, f.level.getServer(),
                () -> effects.add("disconnect"));
    }

    private static void attach(Fixture f) {
        assertTrue(f.a.state.session.attach(new IslandPlayerTurnSession.OwnerStamp(f.a, f.a.connection, f.island,
                f.island.id, f.island.gen, f.island.domain, 0L, 9L, IslandPlayerTurnSession.PlayerKind.REAL)));
    }

    private static void assertLeft(TestPlayer player) {
        synchronized (player.state) {
            assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED, player.state.session.view().phase());
            assertEquals(0, player.state.routedIngressCount);
            assertTrue(player.state.mainIngress.isEmpty());
        }
    }
}

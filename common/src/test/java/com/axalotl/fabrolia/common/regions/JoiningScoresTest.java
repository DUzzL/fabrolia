package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.commands.PlayerListFunctionSnapshotMixin;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundResetScorePacket;
import net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSetScorePacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.FutureTask;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An island changes a score while Main logs a player in: that player gets it exactly once, after the scoreboard. */
@Isolated
class JoiningScoresTest {

    private final List<Packet<?>> listed = new ArrayList<>();
    private final List<Packet<?>> joined = new ArrayList<>();

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void reset() {
        FunctionPlayerSnapshot.publish(List.of());
    }

    @Test
    void scoreChangedDuringALoginFollowsTheScoreboard() throws Exception {
        ServerPlayer old = player(listed);
        ServerPlayer joining = player(joined);
        FunctionPlayerSnapshot.publish(List.of(old));
        Packet<?> before = score(1);
        Packet<?> scoreboard = score(1);
        Packet<?> duringSync = score(2);
        Packet<?> reset = new ClientboundResetScorePacket("miner", "mined");
        Packet<?> listedAlready = score(3);
        Packet<?> foreign = new ClientboundSetHeldSlotPacket(1);
        Packet<?> after = score(4);

        broadcast(before);
        login(joining, () -> {
            broadcast(duringSync);
            joining.connection.send(scoreboard);
        }, () -> {
            broadcast(reset);
            broadcast(foreign);
            FunctionPlayerSnapshot.publish(List.of(old, joining));
            broadcast(listedAlready);
        });
        broadcast(after);

        assertEquals(List.of(scoreboard, duringSync, reset, listedAlready, after), joined,
                "every change since the scoreboard was read, once and behind it");
        assertEquals(List.of(before, duringSync, reset, foreign, listedAlready, after), listed);
    }

    @Test
    void failedLoginKeepsNothing() throws Exception {
        ServerPlayer joining = player(joined);
        assertThrows(IllegalStateException.class, () -> login(joining, () -> {}, () -> {
            broadcast(score(1));
            throw new IllegalStateException("login failed");
        }));
        broadcast(score(2));
        assertEquals(List.of(), joined);
    }

    /** Vanilla lists the player after the scoreboard; the snapshot follows at the method's end. */
    @Test
    void vanillaSendsTheScoreboardBeforeItListsThePlayer() throws Exception {
        var place = method(readClass("net/minecraft/server/players/PlayerList"), "placeNewPlayer",
                "(Lnet/minecraft/network/Connection;Lnet/minecraft/server/level/ServerPlayer;"
                        + "Lnet/minecraft/server/network/CommonListenerCookie;)V");
        assertEquals(1, callCount(place, "net/minecraft/server/players/PlayerList", "updateEntireScoreboard"));
        assertTrue(callIndex(place, "net/minecraft/server/players/PlayerList", "updateEntireScoreboard")
                < callIndex(place, "java/util/List", "add"));
    }

    private static Packet<?> score(int value) {
        return new ClientboundSetScorePacket("miner", "mined", value, Optional.empty(), Optional.empty());
    }

    /** placeNewPlayer through the mixin's own handlers. */
    private static void login(ServerPlayer player, Step scoreboard, Step rest) throws Exception {
        PlayerListFunctionSnapshotMixin mixin = new PlayerListFunctionSnapshotMixin() {};
        var sync = PlayerListFunctionSnapshotMixin.class.getDeclaredMethod("fabrolia$holdScoresFromHere",
                PlayerList.class, ServerScoreboard.class, ServerPlayer.class, Operation.class);
        var place = PlayerListFunctionSnapshotMixin.class.getDeclaredMethod("fabrolia$deliverScoresOfTheLogin",
                Connection.class, ServerPlayer.class, CommonListenerCookie.class, Operation.class);
        sync.setAccessible(true);
        place.setAccessible(true);
        Operation<Void> body = ignored -> {
            run(() -> sync.invoke(mixin, null, null, player, (Operation<Void>) arguments -> {
                run(scoreboard);
                return null;
            }));
            run(rest);
            return null;
        };
        try {
            place.invoke(mixin, null, player, null, body);
        } catch (java.lang.reflect.InvocationTargetException thrown) {
            if (thrown.getCause() instanceof RuntimeException problem) throw problem;
            throw thrown;
        }
    }

    /** ServerScoreboard's broadcast on an island worker. */
    private static void broadcast(Packet<?> packet) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> {
            var handler = PlayerListFunctionSnapshotMixin.class.getDeclaredMethod(
                    "fabrolia$broadcastFromWorker", Packet.class, CallbackInfo.class);
            handler.setAccessible(true);
            handler.invoke(new PlayerListFunctionSnapshotMixin() {}, packet, new CallbackInfo("broadcastAll", true));
            return null;
        });
        new RegionWorkerThread(task, "score-worker").start();
        task.get();
    }

    private interface Step {
        void run() throws Exception;
    }

    private static void run(Step step) {
        try {
            step.run();
        } catch (RuntimeException problem) {
            throw problem;
        } catch (Exception problem) {
            throw new AssertionError(problem);
        }
    }

    private static ServerPlayer player(List<Packet<?>> sent) throws Exception {
        ServerPlayer player = (ServerPlayer) unsafe().allocateInstance(Named.class);
        Listener listener = (Listener) unsafe().allocateInstance(Listener.class);
        listener.sent = sent;
        set(ServerPlayer.class, player, "connection", listener);
        return player;
    }

    private static final class Named extends ServerPlayer {
        private Named() { super(null, null, null, null); }
        @Override public String getScoreboardName() { return "player" + System.identityHashCode(this); }
    }

    private static final class Listener extends ServerGamePacketListenerImpl {
        List<Packet<?>> sent;
        private Listener() { super(null, null, null, null); }
        @Override public void send(Packet<?> packet) { sent.add(packet); }
    }
}

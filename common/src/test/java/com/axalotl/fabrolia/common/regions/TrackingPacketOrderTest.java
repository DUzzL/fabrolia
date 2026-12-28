package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.axalotl.fabrolia.common.regions.TrackingPacketFixture.packet;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertEquals;

@Isolated
class TrackingPacketOrderTest {
    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void bulkRefreshEvaluatesReturnedAndRespawnedViewersBehindTheirRemovals() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var returned = f.viewer();
            var old = f.viewer();
            var successor = f.viewer();
            successor.setId(old.getId());
            f.tracker.updatePlayer(returned);
            f.tracker.updatePlayer(old);
            f.wire.clear();

            f.world.runtime.asyncActive = true;
            f.tracker.removePlayer(returned);
            f.tracker.updatePlayer(returned);
            f.tracker.removePlayer(old);
            successor.connection = old.connection;
            successor.connection.player = successor;
            set(ServerLevel.class, f.level, "players", List.of(returned, successor));
            f.tracker.updatePlayers(f.level.players());
            f.flushPairings();

            var oldRemoval = packet("remove", successor);
            assertEquals(List.of(oldRemoval, packet("spawn", successor)), f.wire.stream()
                    .filter(sent -> sent.recipient() == oldRemoval.recipient()).toList(),
                    "the successor must receive its spawn after the predecessor's removal");
            var returnedRemoval = packet("remove", returned);
            assertEquals(List.of(returnedRemoval, packet("spawn", returned)), f.wire.stream()
                    .filter(sent -> sent.recipient() == returnedRemoval.recipient()).toList());
        }
    }

    @ParameterizedTest(name = "callback before successor: {0}")
    @ValueSource(booleans = {false, true})
    void bulkRespawnRespectsAWithdrawalInAnotherViewersCallback(boolean callbackFirst) throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var old = f.viewer();
            var successor = f.viewer();
            var joining = f.viewer();
            f.tracker.updatePlayer(old);
            f.wire.clear();

            f.world.runtime.asyncActive = true;
            f.tracker.removePlayer(old);
            successor.connection = old.connection;
            successor.connection.player = successor;
            f.frame.onSeen = viewer -> {
                if (viewer == joining) f.tracker.removePlayer(callbackFirst ? old : successor);
            };
            set(ServerLevel.class, f.level, "players", callbackFirst
                    ? List.of(joining, successor) : List.of(successor, joining));
            f.tracker.updatePlayers(f.level.players());
            f.flushPairings();

            var removal = packet("remove", successor);
            var spawn = packet("spawn", successor);
            assertEquals(callbackFirst ? List.of(removal, spawn) : List.of(removal, spawn, removal),
                    f.wire.stream().filter(sent -> sent.recipient() == removal.recipient()).toList(),
                    "the successor must spawn once at its bulk slot, not behind a later withdrawal");
        }
    }

    @Test
    void declinedPredecessorRemovalKeepsSuccessorRenewalBehindItsRetry() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var old = f.viewer();
            var successor = f.viewer();
            f.tracker.updatePlayer(old);
            f.wire.clear();

            f.world.runtime.asyncActive = true;
            f.tracker.removePlayer(old);
            successor.connection = old.connection;
            successor.connection.player = successor;
            f.tracker.removePlayer(successor);
            f.tracker.updatePlayer(successor);
            f.tracker.declineRemovals = 1;

            f.enableCadence();
            f.ownerTrackingPass(f.world.island);
            assertEquals(List.of(), f.wire, "the successor cannot renew ahead of the predecessor's declined removal");
            f.ownerTrackingPass(f.world.island);
            assertEquals(List.of(packet("remove", successor), packet("spawn", successor)), f.wire);
        }
    }

    @Test
    void declinedPredecessorRemovalStaysAheadOfItsRespawnSuccessor() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var old = f.viewer();
            var successor = f.viewer();
            var other = f.viewer();
            successor.setId(old.getId());
            f.tracker.updatePlayer(old);
            f.wire.clear();

            f.world.runtime.asyncActive = true;
            f.tracker.removePlayer(old);
            successor.connection = old.connection;
            successor.connection.player = successor;
            f.tracker.updatePlayer(successor);
            f.tracker.updatePlayer(other);
            f.tracker.declineRemovals = 1;
            f.enableCadence();
            f.ownerTrackingPass(f.world.island);
            assertEquals(List.of(packet("spawn", other)), f.wire, "only the unrelated connection can pair yet");
            f.ownerTrackingPass(f.world.island);
            assertEquals(List.of(packet("spawn", other), packet("remove", successor), packet("spawn", successor)),
                    f.wire, "a declined predecessor removal must not lose the successor's spawn");
        }
    }

    @Test
    void roundTripBeforeTheTailRemovesThenSpawnsOnceOnTheUnchangedListener() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var traveller = f.viewer();
            var bystander = f.viewer();
            f.tracker.updatePlayer(traveller);
            f.tracker.updatePlayer(bystander);
            f.wire.clear();
            f.world.runtime.asyncActive = true;
            var other = allocate(ServerLevel.class);
            for (int trip = 0; trip < 2; trip++) {
                f.tracker.removePlayer(traveller);
                set(Entity.class, traveller, "level", other);
                set(Entity.class, traveller, "level", f.level);
                f.tracker.updatePlayer(traveller);
                f.tracker.updatePlayer(traveller);
            }
            assertEquals(List.of(), f.wire, "staging sends nothing");
            f.flushPairings();
            f.flushPairings();
            assertEquals(List.of(packet("remove", traveller), packet("spawn", traveller)), f.wire);
        }
    }

    @Test
    void returnWithdrawnOrInvalidByTheTailLeavesOnlyTheRemoval() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var left = f.viewer();
            var elsewhere = f.viewer();
            var replaced = f.viewer();
            for (var viewer : List.of(left, elsewhere, replaced)) f.tracker.updatePlayer(viewer);
            f.wire.clear();
            f.world.runtime.asyncActive = true;
            for (var viewer : List.of(left, elsewhere, replaced)) {
                f.tracker.removePlayer(viewer);
                f.tracker.updatePlayer(viewer);
            }
            f.tracker.removePlayer(left);
            set(Entity.class, elsewhere, "level", allocate(ServerLevel.class));
            replaced.connection.player = f.viewer();
            f.flushPairings();
            assertEquals(List.of(packet("remove", elsewhere), packet("remove", replaced), packet("remove", left)), f.wire);
        }
    }

    @Test
    void declinedRemovalKeepsTheReturnBehindItsRetry() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var returned = f.viewer();
            set(ServerLevel.class, f.level, "players", List.of(returned));
            f.tracker.updatePlayer(returned);
            f.world.runtime.asyncActive = true;
            for (boolean bulk : new boolean[]{false, true}) {
                f.wire.clear();
                f.tracker.removePlayer(returned);
                if (bulk) f.tracker.updatePlayers(f.level.players());
                else f.tracker.updatePlayer(returned);
                f.tracker.declineRemovals = 1;
                f.flushPairings();
                assertEquals(List.of(), f.wire, "nothing reaches the client before its removal is accepted");
                f.flushPairings();
                assertEquals(List.of(packet("remove", returned), packet("spawn", returned)), f.wire);
            }
        }
    }

}

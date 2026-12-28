package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;

import static com.axalotl.fabrolia.common.regions.TrackingPacketFixture.packet;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertEquals;

@Isolated
class TrackerRefreshViewersTest {
    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void bulkCallbackWithdrawalBeatsEarlierSubsetRefresh() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var withdrawn = f.viewer();
            var joining = f.viewer();
            set(ServerLevel.class, f.level, "players", List.of(withdrawn, joining));
            f.tracker.updatePlayer(withdrawn);
            f.wire.clear();
            f.frame.onSeen = viewer -> {
                if (viewer == joining) f.tracker.removePlayer(withdrawn);
            };

            f.world.runtime.asyncActive = true;
            f.tracker.updatePlayers(List.of(withdrawn));
            f.tracker.updatePlayers(f.level.players());
            f.flushPairings();
            assertEquals(List.of(packet("spawn", joining), packet("remove", withdrawn)), f.wire,
                    "the later callback withdrawal must supersede the subset update");
        }
    }

    @Test
    void aSubsetRefreshDoesNotRestoreAHiddenViewer() throws Exception {
        try (var f = new TrackingPacketFixture()) {
            var hidden = f.viewer();
            var moved = f.viewer();
            set(ServerLevel.class, f.level, "players", List.of(hidden, moved));
            f.tracker.updatePlayer(hidden);
            f.wire.clear();

            f.world.runtime.asyncActive = true;
            f.tracker.removePlayer(hidden);
            f.tracker.updatePlayers(List.of(moved));
            f.flushPairings();

            var hiddenRemoval = packet("remove", hidden);
            assertEquals(List.of(hiddenRemoval), f.wire.stream()
                    .filter(sent -> sent.recipient() == hiddenRemoval.recipient()).toList(),
                    "refreshing only the moved viewer must not spawn the entity for the hidden viewer");
            var movedSpawn = packet("spawn", moved);
            assertEquals(List.of(movedSpawn), f.wire.stream()
                    .filter(sent -> sent.recipient() == movedSpawn.recipient()).toList());
            f.wire.clear();
            f.tracker.updatePlayers(f.level.players());
            f.flushPairings();
            assertEquals(List.of(packet("spawn", hidden)), f.wire, "a later full refresh includes the hidden viewer");
        }
    }
}

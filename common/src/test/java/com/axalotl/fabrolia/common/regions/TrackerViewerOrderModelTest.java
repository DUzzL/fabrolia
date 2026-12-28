package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;

import static com.axalotl.fabrolia.common.regions.TrackingPacketFixture.packet;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.*;

/** Two connections: A is already paired; the first spawn on B can change A's membership. */
@Isolated
class TrackerViewerOrderModelTest {
    enum Stop { NEVER, BEFORE_PASS, BEFORE_RETRY, AFTER_RETRY }

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    /** All permutations of all subsets, including the empty sequence. */
    private static List<String> orders(String actions) {
        List<String> result = new ArrayList<>(List.of(""));
        for (char action : actions.toCharArray()) {
            for (String suffix : orders(actions.replace(String.valueOf(action), ""))) result.add(action + suffix);
        }
        return result;
    }

    @Test
    void twoListenersFollowSequentialMembershipAndPacketOrder() throws Exception {
        var requests = orders("B-+"); // B = bulk, - = remove A, + = want A
        var callbacks = orders("-+X"); // X = retire during B's spawn
        var differences = new ArrayList<String>();
        try (var f = new TrackingPacketFixture()) {
            var a = f.viewer();
            var b = f.viewer();
            f.enableCadence();
            for (boolean bFirst : new boolean[]{true, false}) {
                set(ServerLevel.class, f.level, "players", bFirst ? List.of(b, a) : List.of(a, b));
                for (String sequence : requests) {
                    for (String callback : sequence.contains("B") ? callbacks : List.of("")) {
                        for (boolean decline : new boolean[]{false, true}) {
                            for (Stop stop : Stop.values()) {
                                var expected = new Reference();
                                var tracker = new TrackingPacketFixture.Tracker(f.frame);
                                try {
                                    f.world.runtime.asyncActive = false;
                                    tracker.updatePlayer(a);
                                    f.wire.clear();
                                    f.frame.onSeen = player -> {
                                        if (player == b) apply(callback, tracker, f.level, a);
                                    };
                                    f.world.runtime.asyncActive = true;
                                    apply(sequence, tracker, f.level, a);
                                    tracker.declineOwnerRemoval = decline;
                                    if (stop == Stop.BEFORE_PASS) tracker.retire();
                                    expected.run(sequence, callback, bFirst, decline, stop);
                                    f.ownerTrackingPass(f.world.island);
                                    if (stop == Stop.BEFORE_RETRY) tracker.retire();
                                    f.ownerTrackingPass(f.world.island);
                                    if (stop == Stop.AFTER_RETRY) tracker.retire();
                                    String actual = result(f, tracker, a, b);
                                    if (!expected.result().equals(actual)) {
                                        differences.add(sequence + " " + (bFirst ? "BA" : "AB") + " callback=" + callback
                                                + " decline=" + decline + " stop=" + stop + " expected " + expected.result()
                                                + " but got " + actual);
                                    }
                                } finally {
                                    f.frame.onSeen = null;
                                    IslandEntityTracking.retire(tracker);
                                }
                            }
                        }
                    }
                }
            }
        }
        assertEquals(0, differences.size(), () -> String.join("\n", differences.stream().limit(20).toList()));
    }

    private static void apply(String actions, TrackingPacketFixture.Tracker tracker, ServerLevel level, ServerPlayer a) {
        for (char action : actions.toCharArray()) {
            switch (action) {
                case 'B' -> tracker.updatePlayers(level.players());
                case '+' -> tracker.updatePlayers(List.of(a));
                case '-' -> tracker.removePlayer(a);
                case 'X' -> tracker.retire();
            }
        }
    }

    private static String result(TrackingPacketFixture f, TrackingPacketFixture.Tracker tracker,
                                 ServerPlayer a, ServerPlayer b) throws ReflectiveOperationException {
        String result = "";
        for (var player : List.of(a, b)) {
            var connection = packet("spawn", player).recipient();
            boolean active = tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_ACTIVE;
            result += active && tracker.viewers.contains(player.connection) ? "visible:" : "hidden:";
            for (var event : f.wire) {
                if (event.recipient() == connection) result += event.action().equals("spawn") ? "+" : "-";
            }
            result += " ";
        }
        return result;
    }

    /** A literal sequential roster walk. A queued departure blocks exposure until the removal succeeds. */
    private static final class Reference {
        boolean visible = true, joined, retired, blocked, wanted;
        String a = "", b = "";

        void run(String requests, String callback, boolean bFirst, boolean decline, Stop stop) {
            if (stop == Stop.BEFORE_PASS) retire();
            for (char request : requests.toCharArray()) {
                if (retired) break;
                if (request == 'B') {
                    if (!bFirst) visit('+');
                    joined = true;
                    b += "+";
                    for (char action : callback.toCharArray()) visit(action);
                    if (bFirst) visit('+');
                } else {
                    if (request == '-' && visible && decline) blocked = true;
                    visit(request);
                }
            }
            if (stop == Stop.BEFORE_RETRY) retire();
            if (blocked && !retired) {
                blocked = false;
                visit('-');
                if (wanted) visit('+');
            }
            if (stop != Stop.NEVER) retire();
        }

        void visit(char action) {
            if (retired) return;
            if (action == 'X') retire();
            else if (blocked) wanted = action == '+';
            else if (visible != (action == '+')) {
                visible = !visible;
                a += action;
            }
        }

        void retire() {
            if (visible) a += "-";
            if (joined) b += "-";
            visible = joined = false;
            retired = true;
        }

        String result() {
            return (visible ? "visible:" : "hidden:") + a + " " + (joined ? "visible:" : "hidden:") + b + " ";
        }
    }
}

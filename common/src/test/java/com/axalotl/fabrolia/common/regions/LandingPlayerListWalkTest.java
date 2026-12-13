package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Owner crash 2026-12-12 20:19:19 on 3.3.0-alpha pre-release 1: the post-tick landing
 * ({@code AsyncIslandPlayerTicks.landBeforeConnections}) ran a player's Main ingress task inside a
 * for-each over {@code PlayerList.players}. A respawn packet in that task removes the player and
 * appends its successor ({@code PlayerList.respawn}), and the next iteration threw
 * ConcurrentModificationException. A command in the task can kick, ban or spawn players the same way.
 */
class LandingPlayerListWalkTest {

    private static final Pattern LIVE_WALK = Pattern.compile(
            "for \\(ServerPlayer \\w+ : [\\w.()]*getPlayerList\\(\\)\\.getPlayers\\(\\)\\) \\{");

    @Test
    void noWalkOverTheLivePlayerListRunsPlayerCode() throws Exception {
        String a5 = source("AsyncIslandPlayerTicks.java");
        Matcher walk = LIVE_WALK.matcher(a5);
        int walks = 0;
        while (walk.find()) {
            String body = blockAt(a5, walk.end() - 1);
            walks++;
            assertFalse(body.contains(".run()"), "a live player-list walk runs a task: " + body);
            assertFalse(body.contains("landEarly("), "a live player-list walk lands a handoff: " + body);
        }
        assertTrue(walks >= 4, "the landing's collecting walks are still found (" + walks + ")");
    }

    @Test
    void theIngressLandingWalksTheListedPlayersAndSkipsRemovedOnes() throws Exception {
        String a5 = source("AsyncIslandPlayerTicks.java");
        int land = a5.indexOf("static void landBeforeConnections(MinecraftServer server) {");
        assertTrue(land > 0, "landBeforeConnections");
        String body = blockAt(a5, a5.indexOf('{', land));
        int listed = body.indexOf("List<ServerPlayer> listed = server.getPlayerList().getPlayers();");
        int ran = body.indexOf("boolean ranIngress = false;", listed);
        int walk = body.indexOf("for (ServerPlayer player : listed.toArray(new ServerPlayer[0])) {", ran);
        int skip = body.indexOf("if (ranIngress && !listed.contains(player)) continue;", walk);
        int mark = body.indexOf("ranIngress = true;", skip);
        int run = body.indexOf("task.run();", mark);
        assertTrue(listed > 0 && ran > listed && walk > ran && skip > walk && mark > skip && run > mark,
                "the ingress landing walks a snapshot, skips a player removed by an earlier task, and marks a"
                        + " task before it runs");
        assertEquals(run, body.lastIndexOf("task.run();"), "the landing runs ingress tasks only in that walk");
    }

    @Test
    void theSnapshotWalkSurvivesARespawnAndSkipsAKickedPlayer() {
        List<String> live = new ArrayList<>(List.of("a", "b", "c"));
        // Vanilla PlayerList.respawn on a live walk: remove the player, append its successor.
        assertThrows(ConcurrentModificationException.class, () -> {
            for (String player : live) {
                if (player.equals("a")) {
                    live.remove("a");
                    live.add("a'");
                }
            }
        });

        // The landing's walk: a's task respawns a and kicks b; c still lands.
        live.clear();
        live.addAll(List.of("a", "b", "c"));
        List<String> visited = new ArrayList<>();
        boolean ranIngress = false;
        for (String player : live.toArray(new String[0])) {
            if (ranIngress && !live.contains(player)) continue;
            visited.add(player);
            if (player.equals("a")) {
                ranIngress = true;
                live.remove("a");
                live.add("a'");
                live.remove("b");
            }
        }
        assertEquals(List.of("a", "c"), visited);
        assertEquals(List.of("c", "a'"), live);
    }

    private static String blockAt(String source, int open) {
        assertEquals('{', source.charAt(open));
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return source.substring(open, i + 1);
        }
        throw new AssertionError("unbalanced block at " + open);
    }

    private static String source(String name) throws Exception {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/regions/" + name));
    }
}

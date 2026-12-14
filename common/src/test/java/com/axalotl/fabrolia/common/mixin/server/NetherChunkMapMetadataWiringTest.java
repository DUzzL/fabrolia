package com.axalotl.fabrolia.common.mixin.server;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * During a captured Nether transfer a player's ChunkMap status changes are deferred to the
 * transfer's ordered Main tail. A section move made after one of them in the same body must go to
 * the same tail, behind them: a Carpet fake player's connection moves the player from
 * {@code startRiding} on the new vehicle, and a move ahead of the deferred join stopped the server
 * (the player was not in the destination map yet). A move made before any status change of the
 * player (Carpet's dismount on the source side) runs inline: deferred, it replayed on Main with the
 * destination position against the source map.
 */
class NetherChunkMapMetadataWiringTest {

    private static String source() throws Exception {
        return Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/server/NetherChunkMapMetadataMixin.java"));
    }

    private static String access() throws Exception {
        return Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/NetherPortalPlayerAccess.java"));
    }

    private static String handler(String src, String wrapTarget, String nextMarker) {
        int start = src.indexOf("@WrapMethod(method = \"" + wrapTarget + "\")");
        assertTrue(start >= 0, "ChunkMap." + wrapTarget + " is wrapped");
        int end = nextMarker == null ? src.length() : src.indexOf(nextMarker, start + 1);
        return src.substring(start, end < 0 ? src.length() : end);
    }

    private static void assertDefersInOrderOrRunsInline(String body, String deferral, String call) {
        int captures = body.indexOf("NetherPortalPlayerAccess.capturesMetadata()");
        int defers = body.indexOf("NetherPortalPlayerAccess." + deferral + "(player, ");
        assertTrue(captures >= 0 && defers > captures, "only a capturing transfer defers");
        assertTrue(body.contains("!NetherPortalPlayerAccess.capturesMetadata()")
                        && body.contains("|| !NetherPortalPlayerAccess." + deferral + "(player, "),
                "a refused deferral runs the call inline instead of dropping it");
        assertFalse(body.contains("NetherPortalPlayerAccess.deferMetadata("),
                "ChunkMap calls defer per player, never through the unkeyed builder capture");
        String deferred = body.substring(defers, body.indexOf("})", defers));
        assertTrue(deferred.contains("synchronized (this) { " + call + " }"),
                "the deferred call keeps ChunkMap's membership monitor");
        int inline = body.lastIndexOf(call);
        assertTrue(inline > body.indexOf("})", defers), "the call also runs inline outside a capture");
    }

    @Test
    void playerStatusAndLaterSectionMovesShareTheTransfersOrderedTail() throws Exception {
        String src = source();
        assertDefersInOrderOrRunsInline(
                handler(src, "updatePlayerStatus", "@WrapMethod(method = \"move\")"),
                "deferPlayerStatus", "fabrolia$membershipBody(player, added, original);");
        // The membership body begins chunk delivery, then runs the wrapped status change.
        int body = src.indexOf("private void fabrolia$membershipBody(");
        assertTrue(body > 0);
        String membership = src.substring(body, src.indexOf("\n    }\n", body));
        int begin = membership.indexOf("if (added) ChunkDelivery.beginTrackingLevel(player, this.level);");
        assertTrue(begin > 0 && membership.indexOf("original.call(player, added);") > begin);
        assertDefersInOrderOrRunsInline(handler(src, "move", null), "deferPlayerMove", "original.call(player);");
    }

    @Test
    void aMoveIsDeferredOnlyBehindADeferredStatusChangeOfTheSamePlayer() throws Exception {
        String src = access();
        int status = src.indexOf("public synchronized boolean deferPlayerStatus(ServerPlayer player, Runnable operation)");
        int move = src.indexOf("public synchronized boolean deferPlayerMove(ServerPlayer player, Runnable operation)");
        assertTrue(status > 0 && move > 0, "both reservation deferrals exist under the reservation monitor");
        String statusBody = src.substring(status, src.indexOf("\n        }\n", status));
        assertTrue(statusBody.indexOf("if (!deferMetadata(operation)) return false;")
                        < statusBody.indexOf("statusDeferred.put(player, Boolean.TRUE);"),
                "only a status change that entered the tail marks its player");
        String moveBody = src.substring(move, src.indexOf("\n        }\n", move));
        assertTrue(moveBody.indexOf("if (!statusDeferred.containsKey(Objects.requireNonNull(player))) return false;")
                        < moveBody.indexOf("return deferMetadata(operation);"),
                "an unmarked player's move runs inline");
        int marks = src.split("statusDeferred\\.clear\\(\\);", -1).length - 1;
        int outboxes = src.split("outbox\\.clear\\(\\);", -1).length - 1;
        assertTrue(marks == outboxes && marks > 0, "the marks are cleared wherever the tail is cleared");
    }
}

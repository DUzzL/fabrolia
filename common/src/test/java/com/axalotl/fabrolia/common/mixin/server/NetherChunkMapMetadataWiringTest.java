package com.axalotl.fabrolia.common.mixin.server;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * During a captured Nether transfer a player's ChunkMap status changes are deferred to the
 * transfer's ordered Main tail. A section move made in the same body must go to the same tail,
 * behind them: a Carpet fake player's connection moves the player from {@code startRiding} on the
 * new vehicle, and a move ahead of the deferred join stopped the server (the player was not in the
 * destination map yet).
 */
class NetherChunkMapMetadataWiringTest {

    private static String source() throws Exception {
        return Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/server/NetherChunkMapMetadataMixin.java"));
    }

    private static String handler(String src, String wrapTarget, String nextMarker) {
        int start = src.indexOf("@WrapMethod(method = \"" + wrapTarget + "\")");
        assertTrue(start >= 0, "ChunkMap." + wrapTarget + " is wrapped");
        int end = nextMarker == null ? src.length() : src.indexOf(nextMarker, start + 1);
        return src.substring(start, end < 0 ? src.length() : end);
    }

    private static void assertDefersInOrderOrRunsInline(String body, String call) {
        int captures = body.indexOf("NetherPortalPlayerAccess.capturesMetadata()");
        int defers = body.indexOf("NetherPortalPlayerAccess.deferMetadata(");
        assertTrue(captures >= 0 && defers > captures, "only a capturing transfer defers");
        assertTrue(body.contains("!NetherPortalPlayerAccess.capturesMetadata()")
                        && body.contains("|| !NetherPortalPlayerAccess.deferMetadata("),
                "a refused deferral runs the call inline instead of dropping it");
        String deferred = body.substring(defers, body.indexOf("})", defers));
        assertTrue(deferred.contains("synchronized (this) { " + call + " }"),
                "the deferred call keeps ChunkMap's membership monitor");
        int inline = body.lastIndexOf(call);
        assertTrue(inline > body.indexOf("})", defers), "the call also runs inline outside a capture");
    }

    @Test
    void playerStatusAndSectionMovesShareTheTransfersOrderedTail() throws Exception {
        String src = source();
        assertDefersInOrderOrRunsInline(
                handler(src, "updatePlayerStatus", "@WrapMethod(method = \"move\")"),
                "original.call(player, added);");
        assertDefersInOrderOrRunsInline(handler(src, "move", null), "original.call(player);");
    }
}

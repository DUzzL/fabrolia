package com.axalotl.fabrolia.common.mixin.server;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A mod thread (neither the server thread nor a region worker) that saves players must not take
 * island claims: the claim spin pumps the server thread's routed batch, and a routed body entered
 * from that thread stops the server (2026-12-12, a chat bridge's timer calling saveAll while a
 * player rode a vehicle). Both entries hand the save to the server thread before any claim.
 */
class ForeignThreadPlayerSaveWiringTest {

    @Test
    void bothSaveEntriesHandAForeignThreadToTheServerThreadFirst() throws Exception {
        String mixin = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/server/PlayerListMixin.java"));
        String saveAll = mixin.substring(mixin.indexOf("private void fabrolia$deferPlayerFileWrites("));
        assertTrue(saveAll.indexOf("fabrolia$runOnMainForForeignThread(\"saveAll\"")
                        < saveAll.indexOf("SaveDurability.runDeferred("),
                "saveAll hands a foreign thread over before its save group");
        String save = mixin.substring(mixin.indexOf("private void fabrolia$ownerSafePlayerSave("));
        assertTrue(save.indexOf("fabrolia$runOnMainForForeignThread(\"save\"")
                        < save.indexOf("fabrolia$ownerSafePlayerSaveBody(player, original)"),
                "save hands a foreign thread over before the owner claim");
        String hop = mixin.substring(mixin.indexOf("private boolean fabrolia$runOnMainForForeignThread("),
                mixin.indexOf("private static final java.util.concurrent.atomic.AtomicBoolean FABROLIA$FOREIGN_SAVE_LOGGED"));
        assertTrue(hop.contains("instanceof com.axalotl.fabrolia.common.regions.RegionWorkerThread")
                        && hop.contains(".isPhysicalServerThread(this.server)")
                        && hop.contains("this.server.submit(body)")
                        && hop.contains("done.get(30, java.util.concurrent.TimeUnit.SECONDS)"),
                "only foreign threads hop, and they wait (bounded) for the server thread");
    }
}

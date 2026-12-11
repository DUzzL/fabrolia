package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 26.4 (item 2): Main's connection tick that leaves a Main-phase player's listener tick to the
 * island about to admit it (the venue skip) notes it in the skipped-turn ledger, as the cut skip does.
 * Without the note the player's doTick of that tick was lost whenever the island then fell back to a
 * Main entity body (f264-d2t-f11_player_lN-r2). The ledger's resolution (the island ran the turn, its
 * Main fallback body carries the listener tick, the landing keeps it armed) and the venue decision
 * (owner question 12: Main ran the entity body of the tick already, so Main runs the listener tick) are
 * executed by {@link ListenerSkipExecutionTest}.
 */
class VenueSkipLedgerWiringTest {

    @Test
    void theVenueSkipIsNotedBeforeItReturns() throws Exception {
        String src = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks.java"));
        int admitted = src.indexOf("// eligible exact player is about to be admitted by its autonomous");
        int decide = src.indexOf("if (!venueListenerSkipLocked(state, listener, body, phase)) {", admitted);
        int run = src.indexOf("return runMainListenerLeaseLocked(state, player, phase);", decide);
        int trace = src.indexOf("ClockTrace.listener(player, \"venueSkip\"", admitted);
        int ret = src.indexOf("return new MainExecutionLease(state, false);", trace);
        assertTrue(admitted > 0 && decide > admitted && run > decide && trace > run && ret > trace,
                "the venue branch decides, runs the listener tick on Main or skips it");
        int method = src.indexOf("static boolean venueListenerSkipLocked(");
        int ran = src.indexOf("if (state.lastIslandTurnL == t) return true;", method);
        int mainBody = src.indexOf("if (mainHasEntityBodyOfTickLocked(state, t)) {", method);
        int count = src.indexOf("VENUE_LISTENER_SKIPS.increment();", method);
        int note = src.indexOf("noteConnSkipLocked(state, listener, body, phase);", method);
        assertTrue(method > 0 && ran > method && mainBody > ran && count > mainBody && note > count,
                "the venue skip notes the listener tick (unless the island already ran its turn of the tick,"
                        + " or Main already ran the player's entity body of the tick: owner question 12)");
        // The cut skip takes the same decision (owner question 12, f264-b32j3-f11_join-r2).
        int cut = src.indexOf("boolean queued = cutListenerSkipLocked(state, listener, body, phase);");
        int cutMethod = src.indexOf("static boolean cutListenerSkipLocked(");
        int cutMainBody = src.indexOf("mainHasEntityBodyOfTickLocked(state, t)", cutMethod);
        int cutCount = src.indexOf("CUT_LISTENER_SKIPS.increment();", cutMethod);
        int cutNote = src.indexOf("noteConnSkipLocked(state, listener, body, phase);", cutMethod);
        assertTrue(cut > 0 && cut < admitted && cutMethod > 0 && cutMainBody > cutMethod && cutCount > cutMainBody
                && cutNote > cutCount, "the cut skip queues the listener tick behind Main's entity body of the tick");
    }
}

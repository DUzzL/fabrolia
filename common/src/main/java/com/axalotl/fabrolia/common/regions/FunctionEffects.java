package com.axalotl.fabrolia.common.regions;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Effect summary of a command line (and its call closure) with {@code @s} bound to one
 * partition-owned entity. Non-null {@link #globalReason} means not owner-local; read/write keys
 * feed Main-resident conflict checks.
 */
final class FunctionEffects {

    record FakeScore(String holder, String objective) {}

    String globalReason;
    /** Only a root fan-out can supply an executor from a different level. */
    boolean copiedColumn;
    /** Non-null on {@code schedule} writes; TimerQueue dedupes by world tick so roots stay Main-resident. */
    String timerReason;
    final Set<String> reads = new LinkedHashSet<>();
    final Set<String> writes = new LinkedHashSet<>();
    final Set<FakeScore> fakeReads = new LinkedHashSet<>();
    /** Body sends to vanilla's default viewer list (all players). */
    boolean playerSnapshot;
    /** A grant may leave work for Main when the enclosing root line returns. */
    boolean mayRouteReward;

    boolean isGlobal() {
        return globalReason != null;
    }

    void global(String where, String why) {
        if (globalReason == null) globalReason = where + ": " + why;
    }

    /** A TimerQueue write: global (Main-only state) and root-blocking. */
    void timerQueue(String where, String why) {
        global(where, why);
        if (timerReason == null) timerReason = where + ": " + why;
    }

    void read(String key) {
        reads.add(oneSpelling(key));
    }

    void write(String key) {
        writes.add(oneSpelling(key));
    }

    private static String oneSpelling(String key) {
        for (String family : new String[]{"storage:", "adv:"}) {
            if (key.startsWith(family)) return family + FunctionFootprint.id(key.substring(family.length()));
        }
        return key;
    }

    void fakeRead(String holder, String objective) {
        fakeReads.add(new FakeScore(holder, objective));
        reads.add("fake:" + holder + ":" + objective);
    }

    void addAll(FunctionEffects other) {
        copiedColumn |= other.copiedColumn;
        if (other.globalReason != null && globalReason == null) globalReason = other.globalReason;
        if (other.timerReason != null && timerReason == null) timerReason = other.timerReason;
        reads.addAll(other.reads);
        writes.addAll(other.writes);
        fakeReads.addAll(other.fakeReads);
        playerSnapshot |= other.playerSnapshot;
        mayRouteReward |= other.mayRouteReward;
    }
}

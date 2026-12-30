package com.axalotl.fabrolia.common.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.axalotl.fabrolia.common.config.OptimizationStatus.State.OFF;
import static com.axalotl.fabrolia.common.config.OptimizationStatus.State.ON;
import static com.axalotl.fabrolia.common.config.OptimizationStatus.State.SUSPENDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class OptimizationStatusTest {
    private static final long MINUTE = Duration.ofMinutes(1).toNanos();
    private final List<OptimizationStatus.View> notices = new ArrayList<>();
    private final OptimizationStatus status = new OptimizationStatus(this::now, this::schedule, notices::add);
    private long now;
    private long deadline;
    private Runnable pending;

    @Test
    void configuredOffIsNotACompatibilitySuspension() {
        status.update(false, "another mod", false);
        assertEquals(OFF, status.view().state());
        assertNull(status.view().reason());
        assertEquals(List.of(), notices);

        status.update(true, null, false);
        assertEquals(ON, status.view().state());
        assertEquals(List.of(), notices);

        status.update(true, "ServerCore (servercore) requires the original list", true);
        assertEquals(SUSPENDED, status.view().state());
        assertEquals("ServerCore (servercore) requires the original list", status.view().reason());
        assertEquals(true, status.view().restart());
        assertEquals(List.of(status.view()), notices);
    }

    @Test
    void changingModeExplainsWhyTheOptimizationIsOffWithoutWarningOrRecoveryNotices() {
        status.update(true, null, false);
        status.offForMode("not used with region threading");
        assertEquals(new OptimizationStatus.View(OFF, "not used with region threading", false), status.view());
        status.update(true, null, false);
        advance(MINUTE);
        assertEquals(ON, status.view().state());
        assertEquals(List.of(), notices);
    }

    @Test
    void reasonChangesImmediatelyButOnlyLatestReasonIsLoggedAfterCooldown() {
        status.update(true, "first blocker", false);
        status.update(true, "second blocker", false);
        assertEquals("second blocker", status.view().reason());
        status.update(true, "third blocker", false);
        advance(MINUTE - 1);
        assertEquals(1, notices.size());
        advance(1);
        assertEquals(List.of("first blocker", "third blocker"),
                notices.stream().map(OptimizationStatus.View::reason).toList());
    }

    @Test
    void recoveryIsReportedOnceEvenWithoutAnotherUpdate() {
        status.update(true, "hook installed", false);
        status.update(true, null, false);
        assertEquals(ON, status.view().state());
        advance(MINUTE);
        status.update(true, null, false);
        advance(MINUTE);
        assertEquals(List.of(SUSPENDED, ON), notices.stream().map(OptimizationStatus.View::state).toList());
    }

    @Test
    void revertingToAnnouncedReasonCancelsThePendingNotice() {
        status.update(true, "actual blocker", false);
        status.update(true, null, false);
        status.update(true, "actual blocker", false);
        advance(MINUTE);
        assertEquals(1, notices.size());
    }

    private long now() {
        return now;
    }

    private void schedule(long delay, Runnable work) {
        assertNull(pending);
        deadline = now + delay;
        pending = work;
    }

    private void advance(long nanos) {
        now += nanos;
        if (pending != null && now >= deadline) {
            Runnable work = pending;
            pending = null;
            work.run();
        }
    }
}

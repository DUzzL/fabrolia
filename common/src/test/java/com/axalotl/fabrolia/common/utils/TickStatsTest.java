package com.axalotl.fabrolia.common.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The clock of {@code /fabrolia stats entity <count> <ticks>}. */
class TickStatsTest {

    @AfterEach
    void stopRecording() {
        TickStats.resetEntityTickStats();
    }

    /** It used to count one slot per level and batch, so "200 ticks" ended after about 67. */
    @Test
    void aRecordingCoversTheAskedServerTicksAndReportsOnce() {
        AtomicInteger reports = new AtomicInteger();
        assertTrue(TickStats.startRecording(3, reports::incrementAndGet));
        TickStats.endServerTick();
        TickStats.endServerTick();
        assertTrue(TickStats.isRecording());
        assertEquals(0, reports.get());

        TickStats.endServerTick();
        assertEquals(1, reports.get());
        assertFalse(TickStats.isRecording());

        TickStats.endServerTick();
        assertEquals(1, reports.get());
    }

    @Test
    void aSecondRecordingIsRefusedAndTheFirstKeepsItsReport() {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        assertTrue(TickStats.startRecording(2, first::incrementAndGet));
        assertFalse(TickStats.startRecording(1, second::incrementAndGet));
        TickStats.endServerTick();
        TickStats.endServerTick();
        assertEquals(1, first.get());
        assertEquals(0, second.get());

        assertTrue(TickStats.startRecording(1, second::incrementAndGet), "free again after the report");
    }

    @Test
    void aResetDropsTheRunningRecording() {
        AtomicInteger reports = new AtomicInteger();
        TickStats.startRecording(1, reports::incrementAndGet);
        TickStats.resetEntityTickStats();
        TickStats.endServerTick();
        assertEquals(0, reports.get());
        assertTrue(TickStats.startRecording(1, reports::incrementAndGet));
    }
}

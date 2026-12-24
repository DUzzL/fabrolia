package com.axalotl.fabrolia.common.regions.crowd;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrowdGameEventLevelTest {
    @Test
    void listenerJustAcrossEitherSectionBoundaryStillReceivesTheEvent() {
        var index = new CrowdGameEventLevel.ListenerSections();
        index.register(new ChunkPos(0, 0), -1);
        index.register(new ChunkPos(0, 0), 2);
        assertFalse(index.mayReceive(0, 15, 0, 15));
        assertTrue(index.mayReceive(0, 15, 0, 16));
        assertFalse(index.mayReceive(0, 16, 0, 15));
        assertTrue(index.mayReceive(0, 16, 0, 16));
        assertTrue(index.mayReceive(0, 48, 0, 1024));
    }

    @Test
    void distantListenerAtTheSameHeightDoesNotStopEveryStep() {
        var index = new CrowdGameEventLevel.ListenerSections();
        index.register(new ChunkPos(-2, 1), -1);
        assertFalse(index.mayReceive(0, -1, 0, 16));
        assertFalse(index.mayReceive(-1, -1, -1, 16));
        assertTrue(index.mayReceive(-1, -1, 0, 16));
        assertFalse(new CrowdGameEventLevel.ListenerSections().mayReceive(-1, -1, 0, 16));
    }

    @Test
    void aliasesAndUnboundRegistriesCannotHideAnEarlierListener() {
        var index = new CrowdGameEventLevel.ListenerSections();
        index.register(new ChunkPos(-1, -1), -1);
        index.register(new ChunkPos(63, 63), 64);
        assertTrue(index.mayReceive(0, 0, 0, 1));
        assertTrue(index.mayReceive(1008, 1024, 1008, 0));
        index.register(null, 5);
        assertTrue(index.mayReceive(5000, 80, 6000, 0));
        assertFalse(index.mayReceive(5000, 96, 6000, 0));
        assertTrue(index.mayReceive(Integer.MAX_VALUE, 96, 0, 1));
    }
}

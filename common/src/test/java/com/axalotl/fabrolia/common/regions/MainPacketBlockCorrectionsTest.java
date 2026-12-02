package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A packet body Main runs under an island's claim reports exactly the blocks it changed, so its
 * actor can be corrected before the ACK without publishing the island's other pending holders.
 */
class MainPacketBlockCorrectionsTest {

    private static final BlockPos A = new BlockPos(27, 89, 26);
    private static final BlockPos B = new BlockPos(30, 89, 23);
    private static final BlockPos C = new BlockPos(-5, 64, 300);

    private static List<Long> ordered(LongSet set) {
        List<Long> out = new ArrayList<>();
        set.forEach((long value) -> out.add(value));
        return out;
    }

    @Test
    void aBodyReportsEachChangedBlockOnceInChangeOrder() {
        LongSet changed = MainPacketBlockCorrections.capture(() -> {
            MainPacketBlockCorrections.record(B);
            MainPacketBlockCorrections.record(A);
            MainPacketBlockCorrections.record(B);
        });

        assertEquals(List.of(B.asLong(), A.asLong()), ordered(changed));
    }

    @Test
    void changesOutsideABodyAreNotCollected() {
        MainPacketBlockCorrections.record(A); // an island unit, a tick phase: not a Main packet body

        LongSet changed = MainPacketBlockCorrections.capture(() -> {});

        assertTrue(changed.isEmpty());
        MainPacketBlockCorrections.record(C);
        assertTrue(MainPacketBlockCorrections.capture(() -> {}).isEmpty(),
                "a finished body leaves no capture behind on the thread");
    }

    @Test
    void aNestedBodyAlsoReportsToTheEnclosingOne() {
        List<Long> inner = new ArrayList<>();
        LongSet outer = MainPacketBlockCorrections.capture(() -> {
            MainPacketBlockCorrections.record(A);
            inner.addAll(ordered(MainPacketBlockCorrections.capture(
                    () -> MainPacketBlockCorrections.record(B))));
            MainPacketBlockCorrections.record(C);
        });

        assertEquals(List.of(B.asLong()), inner);
        assertEquals(List.of(A.asLong(), B.asLong(), C.asLong()), ordered(outer));
    }

    @Test
    void aFailedBodyEndsItsCapture() {
        assertThrows(IllegalStateException.class, () -> MainPacketBlockCorrections.capture(() -> {
            MainPacketBlockCorrections.record(A);
            throw new IllegalStateException("body failed");
        }));

        MainPacketBlockCorrections.record(B);
        assertTrue(MainPacketBlockCorrections.capture(() -> {}).isEmpty());
    }
}

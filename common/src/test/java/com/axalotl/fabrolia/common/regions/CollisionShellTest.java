package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.Cursor3D;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CollisionShellTest {
    @Test
    void everyInteriorCellAndTheFinalBorrowedPositionSurviveTheJumps() {
        for (int w = 3; w <= 16; w++) for (int h = 3; h <= 16; h++) for (int d = 3; d <= 16; d++) {
            var vanilla = new Cursor3D(0, 0, 0, w - 1, h - 1, d - 1);
            int next = 0;
            int count = 0;
            int lastRead = -1;
            int lastVisited = -1;
            for (int i = 0; vanilla.advance(); i++) {
                if (vanilla.getNextType() != Cursor3D.TYPE_CORNER) lastRead = i;
                if (i < next) {
                    assertNotEquals(Cursor3D.TYPE_INSIDE, vanilla.getNextType());
                    continue;
                }
                if (vanilla.getNextType() != Cursor3D.TYPE_CORNER) lastVisited = i;
                if (vanilla.getNextType() == Cursor3D.TYPE_INSIDE) count++;
                next = CollisionShell.nextIndex(i + 1, vanilla.nextX(), vanilla.nextY(), vanilla.nextZ(), w, h, d);
                assertTrue(next > i && next <= w * h * d);
                if (i == 1) assertEquals(Cursor3D.TYPE_EDGE, vanilla.getNextType());
                else if (i != 0 && i < w * h * d - 2) assertEquals(Cursor3D.TYPE_INSIDE, vanilla.getNextType());
            }
            assertEquals((w - 2) * (h - 2) * (d - 2), count);
            assertEquals(lastRead, lastVisited);
        }
    }
}

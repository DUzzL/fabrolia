package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FlatWalkTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void stepLimitIsStrictAndBudgetIncludesTheStartAndTheFinalPop() {
        assertEquals(-1L, FlatWalk.directions(4, 0, 4, 100));
        assertEquals(0L, FlatWalk.directions(4, 0, Math.nextUp(4F), 6));
        assertEquals(-1L, FlatWalk.directions(4, 0, 32, 5));
        assertEquals(15L, FlatWalk.directions(4, 4, 6, 6));
        assertEquals(-1L, FlatWalk.directions(4, 4, 5, 6));
        // A diagonal-first shortcut has the same geometric length but takes a different route.
        assertEquals(4L, FlatWalk.directions(4, 1, 32, 6));
    }

    @Test void everyCertifiedStepBeatsAllOpenAlternativesIncludingVerticalMoves() {
        for (int dx = 2; dx <= 48; dx++) {
            for (int dz = 0; dz <= dx; dz++) {
                long bits = FlatWalk.directions(dx, dz, 48, 768);
                if (bits < 0) continue;
                Node target = new Node(dx, 0, dz);
                Node current = new Node(0, 0, 0);
                var alternatives = new BinaryHeap();
                for (int step = 0; step < dx; step++) {
                    // Relax even the illegal moves, without deduplication or penalties. If this
                    // larger frontier has the same unique winner, pruning cannot change it.
                    for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
                        if (x == 0 && z == 0) continue;
                        for (int y = -1; y <= 1; y++) {
                            Node n = new Node(current.x + x, y, current.z + z);
                            n.g = current.g + current.distanceTo(n);
                            n.f = n.g + n.distanceTo(target) * 1.5F;
                            alternatives.insert(n);
                        }
                    }
                    Node winner = alternatives.pop();
                    assertTrue(winner.f < alternatives.peek().f);
                    assertEquals(current.x + 1, winner.x);
                    assertEquals(0, winner.y);
                    assertEquals(current.z + (int) ((bits >>> step) & 1), winner.z);
                    current = winner;
                }
                assertEquals(target, current);
                assertTrue(current.g < 48);
            }
        }
    }
}

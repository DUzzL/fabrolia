package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class IslandVisitsOrderTest {

    /** Payloads of both arrays must follow their list numbers, whatever the runs look like. */
    @Test
    void bothPayloadsFollowTheListNumbers() {
        Random random = new Random(7);
        for (int size : new int[] {0, 1, 2, 3, 64, 4097}) {
            for (int swaps : new int[] {0, 1, size / 8, size * 2}) {
                long[] seqs = new long[size + 3];
                for (int i = 0; i < size; i++) seqs[i] = 1L + 5L * i;
                for (int s = 0; s < swaps && size > 1; s++) {
                    int a = random.nextInt(size);
                    int b = random.nextInt(size);
                    long held = seqs[a];
                    seqs[a] = seqs[b];
                    seqs[b] = held;
                }
                Long[] first = new Long[size + 3];
                String[] second = new String[size + 3];
                for (int i = 0; i < size; i++) {
                    first[i] = seqs[i];
                    second[i] = "p" + seqs[i];
                }
                Long[] expectedFirst = first.clone();
                Arrays.sort(expectedFirst, 0, size);
                String[] expectedSecond = new String[size + 3];
                for (int i = 0; i < size; i++) expectedSecond[i] = "p" + expectedFirst[i];

                RegionizedServer.IslandVisits.sortByListNumber(seqs, first, second, size);

                assertArrayEquals(expectedFirst, first, size + " entries, " + swaps + " swaps");
                assertArrayEquals(expectedSecond, second, size + " entries, " + swaps + " swaps");
            }
        }
    }
}

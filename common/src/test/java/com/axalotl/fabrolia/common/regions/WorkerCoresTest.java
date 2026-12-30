package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class WorkerCoresTest {
    @TempDir Path root;

    private void shared(int cpu, String mask) throws IOException {
        Path directory = Files.createDirectories(root.resolve("cpu" + cpu + "/cache/index3"));
        Files.writeString(directory.resolve("level"), "3\n");
        Files.writeString(directory.resolve("shared_cpu_list"), mask + "\n");
    }

    @Test void onlyAllowedCpusShareWorkersEvenWithSparseSiblings() throws Exception {
        shared(1, "0-1,64-65");
        shared(2, "2-3,66-67");
        BitSet allowed = BitSet.valueOf(new long[]{0b1110, 0b1100});
        var groups = WorkerCores.groups(root, allowed);
        assertEquals(2, groups.length);
        assertArrayEquals(new long[]{2}, groups[0].mask);
        assertArrayEquals(new long[]{12, 12}, groups[1].mask);
        var layout = new WorkerCores(10, groups, null);
        assertEquals(2, groups[0].workers);
        assertEquals(8, groups[1].workers);
        assertTrue(groups[0].needsHelp(MobBatch.WAVE));
        assertFalse(groups[0].needsHelp(64));
        assertFalse(groups[1].needsHelp(MobBatch.WAVE));
        assertNotSame(layout.assignment[0], layout.assignment[1], "first two islands should not compete for one cache");
    }

    @Test void inconsistentCacheFilesCannotOverbookOrLoseACpu() throws Exception {
        shared(0, "0-1");
        shared(2, "1-2");
        assertThrows(IOException.class, () -> WorkerCores.groups(root, BitSet.valueOf(new long[]{7})));
        shared(2, "0-1");
        assertThrows(IOException.class, () -> WorkerCores.groups(root, BitSet.valueOf(new long[]{7})));
    }

    private static int refuseSecondMask(int tid, long size, MemorySegment mask) {
        assertEquals(0, tid);
        assertEquals(Long.BYTES, size);
        return mask.get(ValueLayout.JAVA_LONG, 0) == 2 ? -1 : 0;
    }

    @Test void aRejectedMaskDiscardsEvenTheSuccessfullyPinnedWorkers() throws Exception {
        shared(0, "0");
        shared(1, "1");
        var groups = WorkerCores.groups(root, BitSet.valueOf(new long[]{3}));
        var bind = MethodHandles.lookup().findStatic(WorkerCoresTest.class, "refuseSecondMask",
                MethodType.methodType(int.class, int.class, long.class, MemorySegment.class));
        var layout = new WorkerCores(2, groups, bind);
        var admitted = new ArrayList<FutureTask<Boolean>>();
        for (var group : layout.assignment) {
            var task = new FutureTask<>(() -> layout.bind(group));
            admitted.add(task);
            Thread.ofPlatform().daemon().start(task);
        }
        for (var task : admitted) assertFalse(task.get());
        assertNotNull(layout.outcome.join());
    }
}

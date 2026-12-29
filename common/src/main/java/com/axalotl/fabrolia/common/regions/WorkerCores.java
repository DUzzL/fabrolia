package com.axalotl.fabrolia.common.regions;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** One startup decision: no worker enters the scheduler unless all affinity calls succeeded. */
final class WorkerCores {
    static final class Group {
        final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        final int index;
        final long[] mask;
        final int cpus;
        int workers;

        Group(int index, BitSet cpus) {
            this.index = index;
            this.mask = cpus.toLongArray();
            this.cpus = cpus.cardinality();
        }

        boolean needsHelp(int ranks) {
            // A second cache helped near 128 turns per carrier but hurt near 64.
            return ranks > workers * 96;
        }
    }

    final Group[] groups;
    final Group[] assignment;
    private final MethodHandle setAffinity;
    private final AtomicInteger pending;
    final CompletableFuture<String> outcome = new CompletableFuture<>();

    static WorkerCores discover(int size) throws IOException {
        if (!System.getProperty("os.name").equals("Linux") || ValueLayout.ADDRESS.byteSize() != Long.BYTES) {
            throw new IOException("requires 64-bit Linux");
        }
        String allowed = Files.readAllLines(Path.of("/proc/self/status")).stream()
                .filter(line -> line.startsWith("Cpus_allowed_list:"))
                .findFirst().orElseThrow(() -> new IOException("missing CPU mask"));
        var groups = groups(Path.of("/sys/devices/system/cpu"), parse(allowed.substring(allowed.indexOf(':') + 1)));
        if (groups.length < 2 || size < 2) throw new IOException("only one available cache group or worker");
        Linker linker = Linker.nativeLinker();
        var symbol = linker.defaultLookup().find("sched_setaffinity")
                .orElseThrow(() -> new IOException("sched_setaffinity unavailable"));
        var set = linker.downcallHandle(symbol, FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        return new WorkerCores(size, groups, set);
    }

    static Group[] groups(Path root, BitSet allowed) throws IOException {
        var list = new ArrayList<Group>();
        BitSet left = (BitSet) allowed.clone();
        while (!left.isEmpty()) {
            int cpu = left.nextSetBit(0);
            Path cache = root.resolve("cpu" + cpu + "/cache/index3");
            if (!Files.readString(cache.resolve("level")).strip().equals("3")) throw new IOException("no L3 at index3");
            BitSet mask = parse(Files.readString(cache.resolve("shared_cpu_list")));
            mask.and(allowed);
            if (!mask.get(cpu) || !mask.stream().allMatch(left::get)) {
                throw new IOException("inconsistent cache groups");
            }
            list.add(new Group(list.size(), mask));
            left.andNot(mask);
        }
        return list.toArray(Group[]::new);
    }

    private static BitSet parse(String text) {
        var bits = new BitSet();
        for (String range : text.strip().split(",")) {
            int dash = range.indexOf('-');
            if (dash < 0) bits.set(Integer.parseInt(range));
            else bits.set(Integer.parseInt(range, 0, dash, 10), Integer.parseInt(range.substring(dash + 1)) + 1);
        }
        return bits;
    }

    WorkerCores(int size, Group[] groups, MethodHandle setAffinity) {
        this.groups = groups;
        this.setAffinity = setAffinity;
        this.assignment = new Group[size + 1];
        this.pending = new AtomicInteger(assignment.length);
        // Interleave first wakes; a restricted cpuset can expose unequal pieces of two caches.
        for (int i = 0; i < assignment.length; i++) {
            Group best = groups[0];
            for (Group g : groups) {
                if ((long) g.workers * best.cpus < (long) best.workers * g.cpus) best = g;
            }
            assignment[i] = best;
            if (i < size) best.workers++;
        }
    }

    boolean bind(Group group) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment mask = arena.allocateFrom(ValueLayout.JAVA_LONG, group.mask);
            if ((int) setAffinity.invokeExact(0, mask.byteSize(), mask) != 0) {
                outcome.complete("sched_setaffinity refused");
            }
        } catch (Throwable failure) {
            outcome.complete(failure.getClass().getSimpleName());
            if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
        }
        if (pending.decrementAndGet() == 0) outcome.complete(null);
        return outcome.join() == null;
    }
}

package com.axalotl.fabrolia.common.utils;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The always-on lock-free read of {@code ChunkMap.visibleChunkMap} (FIX10 task 1): one atomic
 * publication, and the same holder as vanilla's map for every key at every point.
 */
class VisibleChunkReadSnapshotTest {
    private static final String CHUNK_MAP = "net/minecraft/server/level/ChunkMap";
    private static final String FIELD = "visibleChunkMap";

    @Test
    void answersEveryKeyWithTheHolderOfTheMapItCopies() {
        var map = new Long2ObjectLinkedOpenHashMap<Object>();
        long[] keys = {0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0x7FFF_FFFF_0000_0001L};
        for (long key : keys) map.put(key, new Object());
        var read = VisibleChunkReadSnapshot.of(map);
        for (long key : keys) assertSame(map.get(key), read.get(key), Long.toString(key));
        assertNull(read.get(42L), "a missing key reads null, as vanilla's map");
        assertEquals(map.size(), read.size());
        var empty = VisibleChunkReadSnapshot.of(new Long2ObjectLinkedOpenHashMap<>());
        assertNull(empty.get(0L), "key 0 of an empty map");
    }

    @Test
    void coversOnlyTheExactMapItCopies() {
        var map = new Long2ObjectLinkedOpenHashMap<Object>();
        map.put(5L, new Object());
        var read = VisibleChunkReadSnapshot.of(map);
        assertTrue(read.covers(map));
        assertFalse(read.covers(map.clone()), "an equal map of another promotion");
        assertFalse(read.covers(null));
    }

    /**
     * A ChunkMap stand-in: the writer publishes like {@code promoteChunkMap} (fresh clone, field
     * write, holder write); readers look up like the wrapped {@code getVisibleChunkIfPresent}.
     * Every answer must be the holder the field's map holds for the key in that lookup. Each
     * promotion maps every key to a new holder, so a copy of another promotion would be caught.
     */
    @Test
    void concurrentReadersNeverMixTwoPromotions() throws Exception {
        final class Stand {
            volatile Long2ObjectLinkedOpenHashMap<Object> visible = new Long2ObjectLinkedOpenHashMap<>();
            volatile VisibleChunkReadSnapshot<Object> read = VisibleChunkReadSnapshot.of(visible);
        }
        var stand = new Stand();
        var stop = new AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var copies = new AtomicLong();
        var fallbacks = new AtomicLong();
        Thread writer = new Thread(() -> {
            var updating = new Long2ObjectLinkedOpenHashMap<Object>();
            long generation = 0;
            while (!stop.get()) {
                generation++;
                for (long key = 0; key < 64; key++) updating.put(key, new long[] {generation, key});
                if (generation % 3 == 0) updating.remove(generation % 64);
                var next = updating.clone();
                var copy = VisibleChunkReadSnapshot.of(next);
                stand.visible = next;
                stand.read = copy;
            }
        });
        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            readers.add(new Thread(() -> {
                try {
                    long key = 0;
                    while (!stop.get()) {
                        key = (key + 7) & 63;
                        var read = stand.read;
                        var visible = stand.visible;
                        Object answer;
                        if (read != null && read.covers(visible)) {
                            answer = read.get(key);
                            copies.incrementAndGet();
                        } else {
                            answer = visible.get(key);
                            fallbacks.incrementAndGet();
                        }
                        assertSame(visible.get(key), answer);
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }));
        }
        writer.start();
        readers.forEach(Thread::start);
        Thread.sleep(300);
        stop.set(true);
        writer.join();
        for (Thread reader : readers) reader.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
        assertTrue(copies.get() > 0, "the copy answered");
    }

    /**
     * Vanilla writes the field only in its constructor and in {@code promoteChunkMap}, and never
     * mutates a map it read from the field: every call on that map, and on the views and iterators
     * derived from it, is a read, and none of them leaves ChunkMap except as an unmodifiable view.
     */
    @Test
    void vanillaNeverMutatesAPublishedVisibleMap() throws Exception {
        ClassNode type = readClass(CHUNK_MAP);
        Set<String> writers = new TreeSet<>();
        Set<String> calls = new TreeSet<>();
        List<String> violations = new ArrayList<>();
        Set<String> reads = Set.of("get", "values", "size", "isEmpty", "containsKey", "long2ObjectEntrySet",
                "keySet", "clone", "getOrDefault", "entrySet", "iterator", "fastIterator", "hasNext", "next",
                "nextLong", "getLongKey", "getValue", "getKey", "forEach", "stream", "spliterator", "toArray",
                "longIterator", "copyOf", "unmodifiableIterable");
        for (MethodNode method : type.methods) {
            boolean uses = false;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof FieldInsnNode field && field.owner.equals(CHUNK_MAP) && field.name.equals(FIELD)) {
                    if (field.getOpcode() == Opcodes.PUTFIELD) writers.add(method.name);
                    else uses = true;
                }
            }
            if (uses) checkReads(type, method, reads, calls, violations);
        }
        assertEquals(Set.of("<init>", "promoteChunkMap"), writers);
        assertTrue(calls.contains("get"), calls.toString());
        assertEquals(List.of(), violations);
    }

    /** Follows the field's value and everything derived from it through the method's frames. */
    private static void checkReads(ClassNode owner, MethodNode method, Set<String> reads, Set<String> calls,
                                   List<String> violations) throws Exception {
        Frame<SourceValue>[] frames = new Analyzer<>(new SourceInterpreter()).analyze(owner.name, method);
        AbstractInsnNode[] insns = method.instructions.toArray();
        Set<AbstractInsnNode> derived = new HashSet<>();
        for (AbstractInsnNode insn : insns) {
            if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                    && field.owner.equals(CHUNK_MAP) && field.name.equals(FIELD)) {
                derived.add(insn);
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = 0; i < insns.length; i++) {
                AbstractInsnNode insn = insns[i];
                Frame<SourceValue> frame = frames[i];
                if (frame == null || derived.contains(insn)) continue;
                int op = insn.getOpcode();
                boolean from = switch (op) {
                    case Opcodes.ALOAD -> fromDerived(frame.getLocal(((org.objectweb.asm.tree.VarInsnNode) insn).var), derived);
                    case Opcodes.ASTORE, Opcodes.DUP, Opcodes.CHECKCAST ->
                            fromDerived(frame.getStack(frame.getStackSize() - 1), derived);
                    case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKEINTERFACE -> {
                        MethodInsnNode call = (MethodInsnNode) insn;
                        int args = org.objectweb.asm.Type.getArgumentTypes(call.desc).length;
                        String result = org.objectweb.asm.Type.getReturnType(call.desc).getDescriptor();
                        // A stream has no operation that changes its source: it is not followed.
                        yield fromDerived(frame.getStack(frame.getStackSize() - args - 1), derived)
                                && !result.startsWith("Ljava/util/stream/")
                                && (result.startsWith("Lit/unimi/dsi/fastutil/") || result.startsWith("Ljava/util/"));
                    }
                    default -> false;
                };
                if (from) changed |= derived.add(insn);
            }
        }
        for (int i = 0; i < insns.length; i++) {
            AbstractInsnNode insn = insns[i];
            Frame<SourceValue> frame = frames[i];
            if (frame == null) continue;
            if (insn instanceof MethodInsnNode call) {
                int args = org.objectweb.asm.Type.getArgumentTypes(call.desc).length;
                int base = frame.getStackSize() - args;
                boolean instance = call.getOpcode() != Opcodes.INVOKESTATIC;
                if (instance && fromDerived(frame.getStack(base - 1), derived)) {
                    calls.add(call.name);
                    if (!reads.contains(call.name)) violations.add(method.name + ": " + call.owner + "." + call.name);
                }
                for (int a = 0; a < args; a++) {
                    if (fromDerived(frame.getStack(base + a), derived) && !reads.contains(call.name)) {
                        violations.add(method.name + ": passed to " + call.owner + "." + call.name);
                    }
                }
            } else if (insn.getOpcode() == Opcodes.ARETURN || insn.getOpcode() == Opcodes.PUTFIELD
                    || insn.getOpcode() == Opcodes.PUTSTATIC || insn.getOpcode() == Opcodes.AASTORE) {
                if (fromDerived(frame.getStack(frame.getStackSize() - 1), derived)) {
                    violations.add(method.name + ": escapes by opcode " + insn.getOpcode());
                }
            }
        }
    }

    private static boolean fromDerived(SourceValue value, Set<AbstractInsnNode> derived) {
        if (value == null || value.insns.isEmpty()) return false;
        for (AbstractInsnNode source : value.insns) if (derived.contains(source)) return true;
        return false;
    }

    /** The mixin publishes one holder and reads the copy only while it covers the field's map. */
    @Test
    void theMixinPairsTheCopyWithTheFieldItCovers() throws Exception {
        Path root = Path.of("src/main");
        if (!Files.isDirectory(root)) root = Path.of("common").resolve(root);
        String mixin = Files.readString(root.resolve(
                "java/com/axalotl/fabrolia/common/mixin/server/ChunkMapMixin.java"));
        assertTrue(mixin.contains("private volatile VisibleChunkReadSnapshot<ChunkHolder> fabrolia$visibleRead;"));
        assertEquals(4, mixin.split("fabrolia\\$visibleRead\\b", -1).length - 1,
                "one field, one constructor write, one promotion write, one read");
        String publish = mixin.substring(mixin.indexOf("private void fabrolia$publishVisibleRead("),
                mixin.indexOf("@WrapMethod(method = \"getVisibleChunkIfPresent\")"));
        assertTrue(publish.indexOf("VisibleChunkReadSnapshot.of(nextVisible)") < publish.indexOf("original.call(instance, nextVisible)"));
        // A replaced holder lookup (C2ME's chunk system) keeps no copy: vanilla's map stays empty there.
        assertTrue(publish.contains("this.fabrolia$holderMapReplaced ? null : VisibleChunkReadSnapshot.of(nextVisible)"));
        assertTrue(mixin.contains("fabrolia$visibleRead = fabrolia$holderMapReplaced ? null : VisibleChunkReadSnapshot.of(this.visibleChunkMap);"));
        assertTrue(mixin.contains("\"com.ishland.c2me.rewrites.chunksystem.common.ducks.IChunkSystemAccess\""));
        assertTrue(publish.indexOf("original.call(instance, nextVisible)") < publish.indexOf("this.fabrolia$visibleRead = read;"));
        String lookup = mixin.substring(mixin.indexOf("private ChunkHolder fabrolia$lockFreeVisibleChunk("));
        lookup = lookup.substring(0, lookup.indexOf("\n    }\n"));
        assertTrue(lookup.contains("VisibleChunkReadSnapshot<ChunkHolder> read = this.fabrolia$visibleRead;"));
        assertTrue(lookup.contains("if (read != null && read.covers(this.visibleChunkMap)) {"));
        assertTrue(lookup.contains("return original.call(pos);"));
        // Always on: nothing of order IDs gates it.
        assertFalse(mixin.contains("OrderIds"));
        String plugin = Files.readString(root.resolve(
                "java/com/axalotl/fabrolia/common/mixin/utils/SynchronisePlugin.java"));
        assertFalse(plugin.contains("ChunkMapMixin"));
    }

    private static ClassNode readClass(String internalName) throws Exception {
        try (InputStream input = VisibleChunkReadSnapshotTest.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(input, "missing class " + internalName);
            ClassNode type = new ClassNode();
            new ClassReader(input).accept(type, 0);
            return type;
        }
    }
}

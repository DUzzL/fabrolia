package com.axalotl.fabrolia.common.mixin.utils;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fabric fastutil synchronization must not lock {@code equals} or {@code compareTo}:
 * both ask the other list's {@code size()}, so two islands comparing shared firework colour
 * lists in opposite orders would ABBA-deadlock.
 */
final class FastUtilSynchronizeExemptionTest {

    private static final String FASTUTIL_MIXIN =
            "com.axalotl.fabrolia.common.mixin.utils.FastUtilSynchronizeMixin";
    private static final String INT_ARRAY_LIST = "it.unimi.dsi.fastutil.ints.IntArrayList";
    private static final String REF_ARRAY_LIST = "it.unimi.dsi.fastutil.objects.ReferenceArrayList";

    private static ClassNode transform(String className) throws IOException {
        ClassNode node = new ClassNode();
        String resource = "/" + className.replace('.', '/') + ".class";
        try (InputStream in = FastUtilSynchronizeExemptionTest.class.getResourceAsStream(resource)) {
            assertNotNull(in, "fastutil bytecode must be on the test classpath: " + resource);
            new ClassReader(in).accept(node, 0);
        }
        SynchronisePlugin plugin = new SynchronisePlugin();
        plugin.onLoad("com.axalotl.fabrolia.common.mixin");
        plugin.postApply(className, node, FASTUTIL_MIXIN, null);
        return node;
    }

    private static boolean isSynchronized(MethodNode m) {
        return (m.access & Opcodes.ACC_SYNCHRONIZED) != 0;
    }

    @Test
    void equalsAndCompareToStayMonitorFreeWhileSizeStaysSynchronized() throws IOException {
        ClassNode intList = transform(INT_ARRAY_LIST);
        int equalsCount = 0;
        int compareCount = 0;
        int sizeCount = 0;
        for (MethodNode m : intList.methods) {
            if ((m.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE | Opcodes.ACC_STATIC)) != 0) continue;
            if (m.name.equals("equals")) {
                equalsCount++;
                assertFalse(isSynchronized(m), "IntArrayList." + m.name + m.desc + " must not be synchronized");
            } else if (m.name.equals("compareTo")) {
                compareCount++;
                assertFalse(isSynchronized(m), "IntArrayList." + m.name + m.desc + " must not be synchronized");
            } else if (m.name.equals("size")) {
                sizeCount++;
                assertTrue(isSynchronized(m), "IntArrayList.size must stay synchronized");
            }
        }
        assertTrue(equalsCount >= 2, "expected equals(Object) and equals(IntArrayList)");
        assertTrue(compareCount >= 1, "expected compareTo");
        assertTrue(sizeCount >= 1, "expected size()");

        ClassNode refList = transform(REF_ARRAY_LIST);
        int refEquals = 0;
        for (MethodNode m : refList.methods) {
            if ((m.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE | Opcodes.ACC_STATIC)) != 0) continue;
            if (m.name.equals("equals")) {
                refEquals++;
                assertFalse(isSynchronized(m), "ReferenceArrayList." + m.name + m.desc + " must not be synchronized");
            } else if (m.name.equals("size")) {
                assertTrue(isSynchronized(m), "ReferenceArrayList.size must stay synchronized");
            }
        }
        assertTrue(refEquals >= 2, "expected equals overloads on ReferenceArrayList");
    }

    @Test
    void oppositeOrderComparisonsOfTransformedIntArrayListsNeverDeadlock() throws Exception {
        ClassNode intList = transform(INT_ARRAY_LIST);
        ClassWriter writer = new ClassWriter(0);
        intList.accept(writer);
        byte[] bytes = writer.toByteArray();

        ClassLoader loader = new ClassLoader(FastUtilSynchronizeExemptionTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(INT_ARRAY_LIST)) {
                    Class<?> defined = defineClass(name, bytes, 0, bytes.length);
                    if (resolve) resolveClass(defined);
                    return defined;
                }
                return super.loadClass(name, resolve);
            }
        };

        Class<?> cls = loader.loadClass(INT_ARRAY_LIST);
        var ctor = cls.getConstructor(int[].class);
        Object x = ctor.newInstance((Object) new int[]{1, 2});
        Object y = ctor.newInstance((Object) new int[]{3, 4});
        var eq = cls.getMethod("equals", Object.class);

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Runnable a = () -> {
            try {
                start.await();
                for (int i = 0; i < 50_000; i++) {
                    if ((Boolean) eq.invoke(x, y)) throw new AssertionError("distinct lists matched");
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        };
        Runnable b = () -> {
            try {
                start.await();
                for (int i = 0; i < 50_000; i++) {
                    if ((Boolean) eq.invoke(y, x)) throw new AssertionError("distinct lists matched");
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        };
        Thread t1 = new Thread(a, "ial-cross-a");
        Thread t2 = new Thread(b, "ial-cross-b");
        t1.setDaemon(true);
        t2.setDaemon(true);
        t1.start();
        t2.start();
        start.countDown();
        assertTrue(done.await(3, TimeUnit.SECONDS),
                "crosswise IntArrayList.equals deadlocked: " + t1.getState() + " / " + t2.getState());
        assertNull(error.get());
    }
}

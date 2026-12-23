package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.core.component.PatchedDataComponentMap;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SuppressWarnings({"unchecked", "rawtypes"})
class PatchedDataComponentMapMixinTest {

    private static final class Probe extends PatchedDataComponentMapMixin {
        private Probe() {
            publish(new Reference2ObjectArrayMap());
        }

        private void publish(Reference2ObjectMap map) {
            TestUnsafe.setUnchecked(PatchedDataComponentMapMixin.class, this, "patch", map);
        }

        private Reference2ObjectMap patch() {
            return (Reference2ObjectMap) TestUnsafe.getUnchecked(PatchedDataComponentMapMixin.class, this, "patch");
        }

        private Object call(String handler, Object... arguments) throws ReflectiveOperationException {
            for (Method method : PatchedDataComponentMapMixin.class.getDeclaredMethods()) {
                if (!method.getName().equals(handler)) continue;
                method.setAccessible(true);
                return method.invoke(this, arguments);
            }
            throw new NoSuchMethodException(handler);
        }

        private Object put(Object type, Object value) throws ReflectiveOperationException {
            Operation<Object> vanilla = args -> ((Reference2ObjectMap) args[0]).put(args[1], args[2]);
            return call("fabrolia$putInNewMap", patch(), type, value, vanilla);
        }

        private Object remove(Object type) throws ReflectiveOperationException {
            Operation<Object> vanilla = args -> ((Reference2ObjectMap) args[0]).remove(args[1]);
            return call("fabrolia$removeInNewMap", patch(), type, vanilla);
        }
    }

    private final Object damage = "damage";
    private final Object name = "name";

    @Test
    void aChangeLeavesTheVisibleMapAlone() throws Exception {
        Probe item = new Probe();
        assertNull(item.put(damage, 1));
        Reference2ObjectMap first = item.patch();
        assertEquals(1, item.put(damage, 2));
        assertEquals(Map.of(damage, 1), first, "a reader of the old map must not see the change");
        Reference2ObjectMap second = item.patch();
        assertEquals(Map.of(damage, 2), second);

        assertNull(item.remove(name));
        assertSame(second, item.patch(), "nothing to remove, nothing to copy");
        assertEquals(2, item.remove(damage));
        assertEquals(Map.of(damage, 2), second);
        assertTrue(item.patch().isEmpty());

        item.publish(second);
        Operation<Void> forbidden = args -> {
            throw new AssertionError("the visible map must not be cleared");
        };
        item.call("fabrolia$clearInNewMap", second, forbidden);
        assertEquals(Map.of(damage, 2), second);
        Reference2ObjectMap empty = item.patch();
        assertTrue(empty.isEmpty());
        Operation<Void> putAll = args -> {
            ((Reference2ObjectMap) args[0]).putAll((Map) args[1]);
            return null;
        };
        item.call("fabrolia$putAllInNewMap", empty, Map.of(name, "x"), putAll);
        assertNotSame(empty, item.patch());
        assertTrue(empty.isEmpty());
        assertEquals(Map.of(name, "x"), item.patch());
    }

    /** A mob on another island asks for a component while the owner's tool takes its first damage and is repaired. */
    @Test
    void aReaderOnAnotherThreadMeetsCompleteMapsOnly() throws Exception {
        Probe item = new Probe();
        AtomicBoolean done = new AtomicBoolean();
        CompletableFuture<Void>[] readers = new CompletableFuture[3];
        for (int i = 0; i < readers.length; i++) {
            readers[i] = CompletableFuture.runAsync(() -> {
                while (!done.get()) {
                    Object seen = item.patch().get(damage);
                    assertTrue(seen == null || seen.equals(7), () -> "read " + seen);
                    assertNull(item.patch().get(name));
                }
            });
        }
        try {
            long end = System.nanoTime() + 300_000_000L;
            while (System.nanoTime() < end) {
                item.put(damage, 7);
                if (ThreadLocalRandom.current().nextInt(8) == 0) Thread.onSpinWait();
                item.remove(damage);
            }
        } finally {
            done.set(true);
        }
        CompletableFuture.allOf(readers).get();
    }

    /** Every place where vanilla changes a patch map in place has to be one the mixin wraps. */
    @Test
    void vanillaChangesThePatchOnlyWhereTheMixinWrapsIt() throws Exception {
        Set<String> changes = new TreeSet<>();
        for (MethodNode method : TestAsm.readClass(PatchedDataComponentMap.class).methods) {
            for (var instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call
                        && call.owner.equals("it/unimi/dsi/fastutil/objects/Reference2ObjectMap")
                        && Set.of("put", "remove", "clear", "putAll", "putIfAbsent", "compute",
                        "computeIfAbsent", "computeIfPresent", "merge", "replace", "replaceAll").contains(call.name)) {
                    changes.add(method.name + (method.name.equals("applyPatch") || method.name.equals("set")
                            ? method.desc.contains("Type;") : "") + " " + call.name + call.desc);
                }
            }
        }
        String put = " put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
        String remove = " remove(Ljava/lang/Object;)Ljava/lang/Object;";
        assertEquals(new TreeSet<>(Set.of("settrue" + put, "settrue" + remove, "remove" + put, "remove" + remove,
                "applyPatchtrue" + put, "applyPatchtrue" + remove, "restorePatch clear()V",
                "restorePatch putAll(Ljava/util/Map;)V", "clearPatch clear()V")), changes);
    }
}

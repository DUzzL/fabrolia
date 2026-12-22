package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/** Entity constructors on every island read this map while another island adds a class to it. */
class ClassTreeIdRegistryMixinTest {

    private final Object registry = new ClassTreeIdRegistryMixin() {};
    private final Object2IntOpenHashMap<Class<?>> live = new Object2IntOpenHashMap<>();

    @Test
    void aReadersMapNeverChanges() throws Exception {
        live.defaultReturnValue(-1);
        TestUnsafe.set(ClassTreeIdRegistryMixin.class, registry, "classToLastIdCache", live);
        define(Number.class, 4);
        Object2IntMap<Class<?>> first = read();
        assertNotSame(live, first);
        assertEquals(4, first.getInt(Number.class));

        define(Integer.class, 5);
        assertEquals(-1, first.getInt(Integer.class));
        assertEquals(5, read().getInt(Integer.class));
        assertEquals(4, read().getInt(Number.class));
        assertEquals(-1, read().getInt(String.class), "vanilla's answer for an unknown class");
    }

    private void define(Class<?> type, int id) throws Exception {
        Operation<Integer> vanilla = arguments -> {
            live.put((Class<?>) arguments[0], id);
            return id;
        };
        Method define = ClassTreeIdRegistryMixin.class.getDeclaredMethod(
                "fabrolia$publishDefinition", Class.class, Operation.class);
        define.setAccessible(true);
        assertEquals(id, define.invoke(registry, type, vanilla));
    }

    @SuppressWarnings("unchecked")
    private Object2IntMap<Class<?>> read() throws Exception {
        Method read = ClassTreeIdRegistryMixin.class.getDeclaredMethod("fabrolia$readPublished", Object2IntMap.class);
        read.setAccessible(true);
        return (Object2IntMap<Class<?>>) read.invoke(registry, live);
    }
}

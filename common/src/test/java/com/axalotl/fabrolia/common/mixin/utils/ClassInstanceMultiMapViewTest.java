package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.util.ClassInstanceMultiMap;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class ClassInstanceMultiMapViewTest {
    @Test
    void cachedFindCannotChangeMembershipButSeesSubsequentOwnerWrites() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        Collection<Integer> view = fixture.find(Integer.class);
        assertThrows(UnsupportedOperationException.class, view::clear);
        assertThrows(UnsupportedOperationException.class, view.iterator()::remove);

        fixture.vanilla.add(3);
        fixture.vanilla.add(1.5);
        fixture.vanilla.add(5);
        assertIterableEquals(List.of(3, 5), view);
        assertThrows(UnsupportedOperationException.class, () -> view.add(7));
        assertThrows(UnsupportedOperationException.class, () -> view.remove(3));
        Iterator<Integer> open = view.iterator();
        assertEquals(3, open.next());
        assertThrows(UnsupportedOperationException.class, open::remove);

        fixture.vanilla.remove(5);
        fixture.vanilla.add(7);
        assertEquals(5, open.next());
        assertIterableEquals(List.of(3, 7), view);
        assertIterableEquals(List.of(3, 1.5, 7), fixture.find(Number.class));
    }

    @Test
    void sectionIteratorCannotRemoveAnEntityFromOnlyTheBaseBucket() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        assertThrows(IllegalStateException.class, fixture.iterator()::remove);
        fixture.vanilla.add(1);
        fixture.vanilla.add(2.5);

        Iterator<Number> iterator = fixture.iterator();
        assertEquals(1, iterator.next());
        assertThrows(UnsupportedOperationException.class, iterator::remove);
        assertIterableEquals(List.of(1, 2.5), fixture.vanilla);
        assertIterableEquals(List.of(1), fixture.find(Integer.class));
    }

    @Test
    void unrelatedClassStillFailsVanillaValidation() throws ReflectiveOperationException {
        Fixture fixture = new Fixture();
        var thrown = assertThrows(InvocationTargetException.class, () -> fixture.find(String.class));
        assertInstanceOf(IllegalArgumentException.class, thrown.getCause());
    }

    // Unit tests do not transform Minecraft classes. Feed the real read hooks the
    // same warmed buckets that vanilla's add/remove mutate in the fixture.
    private static final class Fixture {
        final ClassInstanceMultiMap<Number> vanilla = new ClassInstanceMultiMap<>(Number.class);
        final ClassInstanceMultiMapMixin<Number> mixin = new ClassInstanceMultiMapMixin<>() {
            @Override public Iterator<Number> iterator() { return vanilla.iterator(); }
            @Override public int size() { return vanilla.size(); }
        };

        Fixture() throws ReflectiveOperationException {
            var all = new ConcurrentList<Number>();
            Map<Class<?>, List<Number>> buckets = new ConcurrentHashMap<>();
            buckets.put(Number.class, all);
            buckets.put(Integer.class, new ConcurrentList<>());
            setField(ClassInstanceMultiMap.class, vanilla, "allInstances", all);
            setField(ClassInstanceMultiMap.class, vanilla, "byClass", buckets);
            setField(ClassInstanceMultiMapMixin.class, mixin, "allInstances", all);
            setField(ClassInstanceMultiMapMixin.class, mixin, "byClass", buckets);
        }

        @SuppressWarnings("unchecked")
        <S> Collection<S> find(Class<S> type) throws ReflectiveOperationException {
            var hook = ClassInstanceMultiMapMixin.class.getDeclaredMethod("fabrolia$findFast",
                    Class.class, Operation.class);
            hook.setAccessible(true);
            Operation<Collection<S>> original = args -> vanilla.find(type);
            return (Collection<S>) hook.invoke(mixin, type, original);
        }

        @SuppressWarnings("unchecked")
        Iterator<Number> iterator() throws ReflectiveOperationException {
            var hook = ClassInstanceMultiMapMixin.class.getDeclaredMethod("fabrolia$directIterator", Operation.class);
            hook.setAccessible(true);
            Operation<Iterator<Number>> original = args -> vanilla.iterator();
            return (Iterator<Number>) hook.invoke(mixin, original);
        }

        private static void setField(Class<?> owner, Object target, String name, Object value)
                throws ReflectiveOperationException {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        }
    }
}

package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.mixin.entity.EntityLookupMixin;
import com.axalotl.fabrolia.common.regions.FunctionPassMark;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.utils.ProximityRosterTransform;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Spliterator;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @e} without a place goes from the oldest visible entity to the newest, whatever their ids are. */
@Timeout(60)
class VisibleEntityOrderTest {

    @Test
    void walksInTheOrderInWhichTheEntitiesCame() {
        VisibleEntityOrder<String> order = new VisibleEntityOrder<>();
        long first = order.enter(900, "a");
        long second = order.enter(3, "b");
        long third = order.enter(41, "c");
        assertTrue(first < second && second < third);
        assertEquals(List.of("a", "b", "c"), List.copyOf(order));

        // Out of sight and back: it is the newest now.
        order.leave(900);
        assertEquals(List.of("b", "c"), List.copyOf(order));
        assertTrue(order.enter(900, "a") > third);
        assertEquals(List.of("b", "c", "a"), List.copyOf(order));

        // The same id again, as when a player respawns: another object in the same place.
        assertEquals(second, order.enter(3, "b2"));
        assertEquals(List.of("b2", "c", "a"), List.copyOf(order));
        assertEquals(3, order.size());

        order.leave(77);
        assertEquals(3, order.size());
        assertThrows(UnsupportedOperationException.class, () -> {
            Iterator<String> walk = order.iterator();
            walk.next();
            walk.remove();
        });
    }

    @Test
    void replacingALaterIdCanIntroduceAMatchBeyondTheLastSelectedSlot() {
        VisibleEntityOrder<String> order = new VisibleEntityOrder<>();
        Object arrow = new Object(), pig = new Object();
        order.enter(7, "first", arrow);
        order.enter(3, "pig", pig);
        var exact = order.ofType(arrow);
        var tagged = order.ofTypes(List.of(Holder.direct(arrow)));
        for (var walk : List.of(exact, tagged)) assertEquals("first", walk.next());
        order.enter(3, "replacement", arrow);
        order.enter(9, "new arrival", arrow);
        for (var walk : List.of(exact, tagged)) {
            assertEquals("replacement", walk.next());
            assertFalse(walk.hasNext());
        }
    }

    @Test
    void tagUnionKeepsOrderAcrossReplacementCompactionAndReentry() {
        VisibleEntityOrder<Integer> order = new VisibleEntityOrder<>();
        Object arrow = new Object(), spectral = new Object(), other = new Object();
        for (int i = 0; i < 300; i++) order.enter(i, i, i % 2 == 0 ? other : arrow);
        order.enter(4, 400, spectral);
        var both = List.of(Holder.direct(spectral), Holder.direct(arrow));
        var walk = order.ofTypes(both);
        var exact = order.ofType(arrow);
        assertEquals(1, walk.next());
        for (int i = 5; i < 299; i++) order.leave(i);
        order.leave(1);
        order.enter(1, 100, arrow);
        List<Integer> seen = new ArrayList<>();
        walk.forEachRemaining(seen::add);
        assertEquals(List.of(3, 400, 299), seen);
        seen.clear();
        exact.forEachRemaining(seen::add);
        assertEquals(List.of(3, 299), seen);
        seen.clear();
        order.ofTypes(both).forEachRemaining(seen::add);
        assertEquals(List.of(3, 400, 299, 100), seen);
        seen.clear();
        order.ofType(arrow).forEachRemaining(seen::add);
        assertEquals(List.of(3, 299, 100), seen);
        order.enter(5, 500);
        seen.clear();
        order.ofType(spectral).forEachRemaining(seen::add);
        assertEquals(List.of(400, 500), seen);
    }

    /** The mixin beside vanilla's own lookup, through the same life of a level. */
    @Test
    void theLookupListsItsEntitiesAsVanillaDoes() throws Exception {
        EntityLookup<Thing> vanilla = new EntityLookup<>();
        Lookup fabrolia = new Lookup();
        Random random = new Random(42);
        TreeMap<Integer, Thing> there = new TreeMap<>();
        int most = 0;
        for (int step = 0; step < 60_000; step++) {
            // Grows to some thousand, shrinks to a few, grows again.
            boolean growing = step / 7_500 % 2 == 0;
            if (there.isEmpty() || random.nextInt(10) < (growing ? 8 : 2)) {
                Thing thing = new Thing(random.nextInt(1 << 20));
                if (there.putIfAbsent(thing.id, thing) != null) continue;
                vanilla.add(thing);
                fabrolia.add(thing);
            } else {
                Map.Entry<Integer, Thing> some = there.ceilingEntry(random.nextInt(1 << 20));
                Thing thing = (some == null ? there.firstEntry() : some).getValue();
                there.remove(thing.id);
                vanilla.remove(thing);
                fabrolia.remove(thing);
            }
            most = Math.max(most, there.size());
            if (step % 97 == 0) {
                List<Thing> expected = new ArrayList<>();
                vanilla.getAllEntities().forEach(expected::add);
                assertEquals(expected, List.copyOf(fabrolia.values()), "step " + step);
                assertEquals(expected.size(), fabrolia.values().size());
                for (int i = 1; i < expected.size(); i++) {
                    assertTrue(expected.get(i - 1).number < expected.get(i).number, "step " + step);
                }
            }
        }
        assertTrue(most > 3_000 && there.size() < 500, most + ", at the end " + there.size());
    }

    /** A walk costs what the level holds, not what it once held. */
    @Test
    void theArrayShrinksWithTheLevel() throws Exception {
        VisibleEntityOrder<Integer> order = new VisibleEntityOrder<>();
        var used = VisibleEntityOrder.class.getDeclaredField("used");
        used.setAccessible(true);
        for (int i = 0; i < 100_000; i++) order.enter(i, i);
        for (int i = 0; i < 99_990; i++) {
            order.leave(i);
            assertTrue(used.getInt(order) <= Math.max(64, 4 * order.size() + 4), "after " + i);
        }
        assertEquals(List.of(99_990, 99_991, 99_992), List.copyOf(order).subList(0, 3));
        // An item comes and goes, a million times.
        for (int i = 0; i < 1_000_000; i++) {
            order.enter(200_000 + i, i);
            order.leave(200_000 + i);
        }
        assertEquals(10, order.size());
        assertTrue(used.getInt(order) <= 64);
    }

    /** A mod that removes entities while it goes through them all meets none that is gone, and misses none. */
    @Test
    void aWalkSeesWhatLeavesAndNotWhatComes() {
        VisibleEntityOrder<Integer> order = new VisibleEntityOrder<>();
        for (int i = 0; i < 1_000; i++) order.enter(i, i);
        List<Integer> met = new ArrayList<>();
        for (int each : order) {
            met.add(each);
            // Its neighbour goes, and so many others that the places move together.
            order.leave(each + 1);
            if (each == 10) for (int i = 100; i < 990; i++) order.leave(i);
            order.enter(5_000 + each, 5_000 + each);
        }
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < 100; i += 2) expected.add(i);
        for (int i = 990; i < 1_000; i += 2) expected.add(i);
        assertEquals(expected, met);

        Iterator<Integer> walk = new VisibleEntityOrder<Integer>().iterator();
        assertFalse(walk.hasNext());
        assertThrows(NoSuchElementException.class, walk::next);
    }

    @Test
    void readersMeetEveryEntityThatStaysInOrderWhileOthersComeAndGo() throws Exception {
        VisibleEntityOrder<Integer> order = new VisibleEntityOrder<>();
        for (int i = 0; i < 500; i++) {
            order.enter(1_000_000 + 7 * i, i);
            order.enter(i, -1);
        }
        for (int i = 0; i < 500; i++) order.leave(i);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> islands = new ArrayList<>();
        for (int t = 0; t < 3; t++) {
            int base = 10_000 * (t + 1);
            islands.add(Thread.ofPlatform().start(() -> {
                try {
                    Random random = new Random(base);
                    while (!stop.get()) {
                        int n = 1 + random.nextInt(3_000);
                        for (int i = 0; i < n; i++) order.enter(base + i, -1);
                        for (int i = 0; i < n; i++) order.leave(base + i);
                    }
                } catch (Throwable e) {
                    failure.set(e);
                }
            }));
        }
        try {
            for (int round = 0; round < 3_000 && failure.get() == null; round++) {
                int expected = 0;
                for (int each : order) {
                    if (each < 0) continue;
                    assertEquals(expected, each, "round " + round);
                    expected++;
                }
                assertEquals(500, expected, "round " + round);
                // A stream that was promised a size stops the server when the size is wrong.
                assertFalse(order.spliterator().hasCharacteristics(Spliterator.SIZED));
                assertEquals(500, order.stream().filter(each -> each >= 0).toList().size());
                assertTrue(order.toArray().length >= 500);
            }
        } finally {
            stop.set(true);
            for (Thread island : islands) island.join();
        }
        assertNull(failure.get());
        assertEquals(500, order.size());
    }

    /** A reader that learns the new end before it can see the packed array misses the newest entities. */
    @Test
    void thePackedArrayIsPublishedBeforeItsEndAndReadAfterIt() throws Exception {
        ClassNode order = TestAsm.readClass(VisibleEntityOrder.class);
        MethodNode pack = TestAsm.method(order, "pack");
        assertTrue(access(pack, Opcodes.PUTFIELD, "places") < access(pack, Opcodes.PUTFIELD, "used"));
        MethodNode iterator = TestAsm.method(order, "iterator", "()Lit/unimi/dsi/fastutil/objects/ObjectIterator;");
        assertTrue(access(iterator, Opcodes.GETFIELD, "used") < access(iterator, Opcodes.GETFIELD, "places"));
        for (String field : List.of("places", "used")) {
            assertTrue((TestAsm.field(order, field).access & Opcodes.ACC_VOLATILE) != 0, field);
        }
    }

    private static int access(MethodNode method, int opcode, String field) {
        for (int i = 0; i < method.instructions.size(); i++) {
            if (method.instructions.get(i) instanceof FieldInsnNode f && f.getOpcode() == opcode && f.name.equals(field)) return i;
        }
        throw new AssertionError(method.name + " has no such access of " + field);
    }

    @Test
    void anExternalObserverBeforeTryCastMustSeeRejectedEntities() throws Exception {
        String plain = org.objectweb.asm.Type.getInternalName(SelectorTypeTag.PlainWalk.class);
        ClassNode clean = TestAsm.readClass(EntityLookup.class);
        ProximityRosterTransform.markPlainTypeWalk(clean);
        assertTrue(clean.interfaces.contains(plain));
        assertTrue(clean.signature != null && clean.signature.endsWith("L" + plain + ";"));

        ClassNode observed = TestAsm.readClass(EntityLookup.class);
        MethodNode walk = TestAsm.method(observed, "getEntities");
        var cast = TestAsm.calls(walk).stream().filter(call -> call.name.equals("tryCast")).findFirst().orElseThrow();
        walk.instructions.insertBefore(cast, new MethodInsnNode(Opcodes.INVOKESTATIC,
                "other/Observer", "visit", "()V", false));
        ProximityRosterTransform.markPlainTypeWalk(observed);
        assertFalse(observed.interfaces.contains(plain));
    }

    /** Vanilla walks its map in these two methods, and both on both loaders are led to the order. */
    @Test
    void everyWalkOfVanillasLookupIsWrapped() throws Exception {
        ClassNode vanilla = TestAsm.readClass(EntityLookup.class);
        Map<String, Integer> walks = new TreeMap<>();
        for (MethodNode method : vanilla.methods) {
            for (String view : List.of("values", "int2ObjectEntrySet", "keySet", "forEach")) {
                int n = TestAsm.callCount(method, Int2ObjectMap.class, view);
                if (n > 0) walks.merge(method.name + "." + view, n, Integer::sum);
            }
        }
        assertEquals(Map.of("getEntities.values", 1, "getAllEntities.values", 1), walks);
        assertTrue(TestAsm.hasCall(TestAsm.method(vanilla, "<init>"),
                "it/unimi/dsi/fastutil/ints/Int2ObjectLinkedOpenHashMap", "<init>"), "vanilla's order is the insertion order");
    }

    /** Fabrolia's lookup without the mixin processor: its handlers, called as vanilla's methods call them. */
    private static final class Lookup extends EntityLookupMixin<Thing> {
        Lookup() throws Exception {
            handler("replaceConVars", CallbackInfo.class).invoke(this, new CallbackInfo("<init>", false));
        }

        void add(Thing thing) throws Exception {
            handler("threadSafeAdd", EntityAccess.class, CallbackInfo.class).invoke(this, thing, new CallbackInfo("add", true));
        }

        void remove(Thing thing) throws Exception {
            handler("threadSafeRemove", EntityAccess.class, CallbackInfo.class)
                    .invoke(this, thing, new CallbackInfo("remove", true));
        }

        @SuppressWarnings("unchecked")
        ObjectCollection<Thing> values() throws Exception {
            return (ObjectCollection<Thing>) handler("fabrolia$oldestFirst", Int2ObjectMap.class, Operation.class)
                    .invoke(this, null, null);
        }

        private static Method handler(String name, Class<?>... parameters) throws Exception {
            Method method = EntityLookupMixin.class.getDeclaredMethod(name, parameters);
            method.setAccessible(true);
            return method;
        }
    }

    private static final class Thing implements EntityAccess, FunctionPassMark {
        final int id;
        final UUID uuid = UUID.randomUUID();
        long number;

        Thing(int id) { this.id = id; }

        @Override public int getId() { return id; }
        @Override public UUID getUUID() { return uuid; }
        @Override public BlockPos blockPosition() { return BlockPos.ZERO; }
        @Override public AABB getBoundingBox() { return null; }
        @Override public void setLevelCallback(EntityInLevelCallback callback) {}
        @Override public Stream<? extends EntityAccess> getSelfAndPassengers() { return Stream.of(this); }
        @Override public Stream<? extends EntityAccess> getPassengersAndSelf() { return Stream.of(this); }
        @Override public void setRemoved(Entity.RemovalReason reason) {}
        @Override public boolean shouldBeSaved() { return true; }
        @Override public boolean isAlwaysTicking() { return false; }
        @Override public boolean isRemoved() { return false; }

        @Override public long fabrolia$visibleOrder() { return number; }
        @Override public void fabrolia$visibleOrder(long number) { this.number = number; }
        @Override public Claim fabrolia$claimFunctionPass(long passId) { throw new UnsupportedOperationException(); }
        @Override public Claim fabrolia$claimRestingPass(long passId) { throw new UnsupportedOperationException(); }
        @Override public void fabrolia$restingEnds() {}
        @Override public void fabrolia$functionPassTick() {}
        @Override public boolean fabrolia$functionPassOwed() { return true; }
    }
}

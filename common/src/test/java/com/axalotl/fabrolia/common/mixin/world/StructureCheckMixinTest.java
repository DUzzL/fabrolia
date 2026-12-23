package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.longs.Long2BooleanFunction;
import it.unimi.dsi.fastutil.longs.Long2BooleanMap;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Phaser;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StructureCheckMixinTest {

    private static final class Probe extends StructureCheckMixin {
        private final StructureCheck vanilla;
        private final Long2ObjectOpenHashMap<Object2IntMap<Structure>> loaded = new Long2ObjectOpenHashMap<>();
        private final Operation<Void> store = vanillaCall("storeFullResults", long.class, Object2IntMap.class);
        private final Operation<Void> count = vanillaCall("incrementReference", ChunkPos.class, Structure.class);
        private final Method storeAlone = handler("fabrolia$storeAlone");
        private final Method countAlone = handler("fabrolia$countAlone");

        private Probe() throws Exception {
            vanilla = TestUnsafe.allocate(StructureCheck.class);
            TestUnsafe.set(StructureCheck.class, vanilla, "loadedChunks", loaded);
            TestUnsafe.set(StructureCheck.class, vanilla, "featureChecks", new HashMap<>());
            TestUnsafe.set(StructureCheck.class, vanilla, "chunksWithoutStartsInStorage", new LongOpenHashSet());
        }

        private Operation<Void> vanillaCall(String name, Class<?>... parameters) throws NoSuchMethodException {
            Method method = TestUnsafe.method(StructureCheck.class, name, parameters);
            return args -> {
                try {
                    method.invoke(vanilla, args);
                    return null;
                } catch (InvocationTargetException failure) {
                    throw new AssertionError(failure.getCause());
                } catch (IllegalAccessException failure) {
                    throw new AssertionError(failure);
                }
            };
        }
    }

    private static Method handler(String name) {
        for (Method method : StructureCheckMixin.class.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                method.setAccessible(true);
                return method;
            }
        }
        throw new AssertionError(name);
    }

    /**
     * The worker that asked for a chunk and the server thread wake up at the same time: one counts the new map, the
     * other stores the starts of the chunk. Both insert the same key.
     */
    @Test
    void aNewChunkIsCountedOnceWhenAnIslandAndTheServerThreadMeet() throws Exception {
        Probe check = new Probe();
        int rounds = 60_000;
        check.loaded.ensureCapacity(rounds * 2);
        Phaser start = new Phaser(2);
        CompletableFuture<Void> serverThread = CompletableFuture.runAsync(() -> {
            try {
                for (int i = 1; i <= rounds; i++) {
                    start.awaitAdvance(start.arrive());
                    check.storeAlone.invoke(check, new ChunkPos(i, 7).pack(), Object2IntMaps.emptyMap(), check.store);
                }
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                start.arriveAndDeregister();
            }
        });
        for (int i = 1; i <= rounds; i++) {
            start.awaitAdvance(start.arrive());
            check.countAlone.invoke(check, new ChunkPos(i, 7), null, check.count);
        }
        start.arriveAndDeregister();
        serverThread.get();
        assertEquals(rounds, check.loaded.keySet().longStream().distinct().count());
        assertEquals(rounds, check.loaded.size(), "a chunk was counted twice");
    }

    @Test
    void aStructureIsTriedOutWithoutTheMonitorAndOnlyOnce() throws Exception {
        Probe check = new Probe();
        Method tryOut = handler("fabrolia$tryOutsideTheMonitor");
        Long2BooleanMap checks = new Long2BooleanOpenHashMap();
        Operation<Boolean> vanilla =
                args -> ((Long2BooleanMap) args[0]).computeIfAbsent((long) args[1], (Long2BooleanFunction) args[2]);
        AtomicInteger tries = new AtomicInteger();
        Long2BooleanFunction structure = pos -> {
            tries.incrementAndGet();
            assertFalse(Thread.holdsLock(check), "every other search would wait for this one");
            // Another search fills the map meanwhile; vanilla would then write to a slot of the old table.
            for (long other = 100; other < 200; other++) checks.put(other, true);
            return pos == 5L;
        };
        assertTrue((boolean) tryOut.invoke(check, checks, 5L, structure, vanilla));
        assertFalse((boolean) tryOut.invoke(check, checks, 6L, structure, vanilla));
        assertTrue((boolean) tryOut.invoke(check, checks, 5L, structure, vanilla));
        assertFalse((boolean) tryOut.invoke(check, checks, 6L, structure, vanilla));
        assertEquals(2, tries.get());
        assertEquals(102, checks.size());
        assertEquals(102, checks.keySet().longStream().count());
    }

    @Test
    void twoSearchesNeverTakeTheSameStructure() throws Exception {
        Method takeOnce = null;
        for (Method method : ChunkGeneratorMixin.class.getDeclaredMethods()) {
            if (method.getName().equals("fabrolia$takeOnce")) takeOnce = method;
        }
        takeOnce.setAccessible(true);
        Method take = takeOnce;
        Operation<Boolean> vanilla = args -> {
            StructureStart start = (StructureStart) args[1];
            if (!start.canBeReferenced()) return false;
            start.addReference();
            return true;
        };
        int rounds = 30_000;
        StructureStart[] starts = new StructureStart[rounds];
        for (int i = 0; i < rounds; i++) {
            starts[i] = TestUnsafe.allocate(StructureStart.class);
        }
        Phaser round = new Phaser(2);
        IntSupplier search = () -> {
            int taken = 0;
            try {
                for (StructureStart start : starts) {
                    round.awaitAdvance(round.arrive());
                    if ((boolean) take.invoke(null, (StructureManager) null, start, vanilla)) taken++;
                }
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                round.arriveAndDeregister();
            }
            return taken;
        };
        CompletableFuture<Integer> other = CompletableFuture.supplyAsync(search::getAsInt);
        assertEquals(rounds, search.getAsInt() + other.get());
    }

    /** All that vanilla does with the shared collections and with the sampler happens where the mixin wraps it. */
    @Test
    void vanillaUsesTheSharedStateOnlyWhereTheMixinWrapsIt() throws Exception {
        Set<String> shared = Set.of("loadedChunks", "featureChecks", "chunksWithoutStartsInStorage", "climateSampler");
        Set<String> readers = new TreeSet<>();
        Set<String> searchCalls = new TreeSet<>();
        for (MethodNode method : TestAsm.readClass(StructureCheck.class).methods) {
            for (var instruction : method.instructions) {
                if (instruction instanceof FieldInsnNode field && shared.contains(field.name)
                        && !method.name.equals("<init>")) {
                    readers.add(method.name + " " + field.name);
                }
                if (method.name.equals("checkStart") && instruction instanceof MethodInsnNode call
                        && (call.owner.startsWith("it/unimi/dsi/fastutil") || call.owner.equals("java/util/Map"))) {
                    searchCalls.add(call.owner.substring(call.owner.lastIndexOf('/') + 1) + '.' + call.name);
                }
            }
        }
        assertEquals(new TreeSet<>(Set.of("checkStart loadedChunks", "checkStart chunksWithoutStartsInStorage",
                "checkStart featureChecks", "canCreateStructure climateSampler", "storeFullResults loadedChunks",
                "storeFullResults featureChecks", "storeFullResults chunksWithoutStartsInStorage",
                "incrementReference loadedChunks", "incrementReference chunksWithoutStartsInStorage")), readers);
        assertEquals(new TreeSet<>(Set.of("Long2ObjectMap.get", "LongSet.contains", "LongSet.size", "LongSet.clear",
                "LongSet.add", "Map.computeIfAbsent", "Long2BooleanMap.computeIfAbsent")), searchCalls);
    }
}

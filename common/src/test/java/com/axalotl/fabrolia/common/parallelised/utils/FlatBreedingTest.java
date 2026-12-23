package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.entity.breed.AnimalMakeLoveMixin;
import com.axalotl.fabrolia.common.mixin.entity.breed.BreedGoalMixin;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.world.entity.ai.behavior.AnimalMakeLove;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.feline.Cat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class FlatBreedingTest {

    private static Field active;
    private boolean wasActive;
    private boolean wasDisabled;

    @BeforeAll
    static void bootstrap() throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        active = TestUnsafe.field(RegionScheduler.class, "active");
    }

    @BeforeEach
    void remember() throws Exception {
        wasActive = active.getBoolean(null);
        wasDisabled = FabroliaConfig.disabled;
        FabroliaConfig.disabled = false;
    }

    @AfterEach
    void restore() throws Exception {
        active.setBoolean(null, wasActive);
        FabroliaConfig.disabled = wasDisabled;
    }

    /** A mod may call vanilla's birth methods for animals that are not in love. */
    @Test
    void regionsLeaveTheBirthToVanilla() throws Exception {
        AtomicInteger births = new AtomicInteger();
        Lover partner = lover(false);
        active.setBoolean(null, true);
        FlatBreeding.run(partner, births::incrementAndGet);
        assertEquals(1, births.get());
        active.setBoolean(null, false);
        FlatBreeding.run(partner, births::incrementAndGet);
        assertEquals(1, births.get(), "on pool threads the partner was faster");
        FabroliaConfig.disabled = true;
        FlatBreeding.run(partner, births::incrementAndGet);
        assertEquals(2, births.get());
    }

    @Test
    void aPairOnTwoPoolThreadsHasOneYoung() throws Exception {
        active.setBoolean(null, false);
        for (int round = 0; round < 200; round++) {
            Lover first = lover(true);
            Lover second = lover(true);
            AtomicInteger births = new AtomicInteger();
            CyclicBarrier start = new CyclicBarrier(2);
            List<Thread> threads = new ArrayList<>();
            for (Lover partner : List.of(first, second)) {
                Thread thread = new Thread(() -> {
                    try {
                        start.await();
                    } catch (Exception broken) {
                        throw new AssertionError(broken);
                    }
                    FlatBreeding.run(partner, () -> {
                        births.incrementAndGet();
                        first.inLove = false;
                        second.inLove = false;
                    });
                });
                threads.add(thread);
                thread.start();
            }
            for (Thread thread : threads) thread.join();
            assertEquals(1, births.get());
        }
    }

    @Test
    void theTwoCallsOfVanillaAreCovered() throws Exception {
        MethodNode goal = tick(BreedGoal.class);
        assertEquals(1, callCount(goal, "net/minecraft/world/entity/ai/goal/BreedGoal", "breed", "()V"));
        MethodNode behavior = tick(AnimalMakeLove.class);
        assertEquals(1, callCount(behavior, "net/minecraft/world/entity/animal/Animal", "spawnChildFromBreeding",
                "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/animal/Animal;)V"));
        for (Class<?> mixin : List.of(BreedGoalMixin.class, AnimalMakeLoveMixin.class)) {
            MethodNode handler = TestAsm.readClass(mixin).methods.stream()
                    .filter(method -> method.name.equals("fabrolia$oneBirthPerPair")).findFirst().orElseThrow();
            assertEquals(1, callCount(handler, "com/axalotl/fabrolia/common/parallelised/utils/FlatBreeding", "run",
                    "(Lnet/minecraft/world/entity/animal/Animal;Ljava/lang/Runnable;)V"), mixin.getName());
        }
    }

    /** The one that vanilla calls, not the bridge of the generic superclass. */
    private static MethodNode tick(Class<?> type) throws Exception {
        List<MethodNode> found = TestAsm.readClass(type).methods.stream()
                .filter(method -> method.name.equals("tick") && (method.access & org.objectweb.asm.Opcodes.ACC_BRIDGE) == 0)
                .toList();
        assertTrue(found.size() == 1, type.getName());
        return found.getFirst();
    }

    private static Lover lover(boolean inLove) throws Exception {
        Lover lover = TestUnsafe.allocate(Lover.class);
        lover.inLove = inLove;
        return lover;
    }

    private static final class Lover extends Cat {
        volatile boolean inLove;

        private Lover() {
            super(null, null);
        }

        @Override
        public boolean isInLove() {
            return inLove;
        }
    }
}

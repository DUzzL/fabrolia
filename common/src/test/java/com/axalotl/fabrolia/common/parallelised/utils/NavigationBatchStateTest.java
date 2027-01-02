package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.mixin.lithium.LithiumServerLevel;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelMixin;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ExplosionParticleInfo;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.server.Bootstrap;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the production navigation membership sidecar and immediate explosion notifications. */
public class NavigationBatchStateTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }
    /** Navigation overrides must not gain a callback edge beneath either leaf lock. */
    private static final class Navigation {
        @Override
        public boolean equals(Object other) {
            throw new AssertionError("navigation equality callback");
        }

        @Override
        public int hashCode() {
            throw new AssertionError("navigation hash callback");
        }
    }

    @Test
    void queriesObserveCompletedMembershipChangesAndKeepTheirOwnImmutableCut() {
        NavigationBatchState<Navigation> state = new NavigationBatchState<>();
        Navigation first = new Navigation();
        Navigation second = new Navigation();
        state.activate(first);
        List<Navigation> before = state.activeSnapshot();
        state.activate(second);
        List<Navigation> during = state.activeSnapshot();
        state.deactivateAll(List.of(first));
        List<Navigation> after = state.activeSnapshot();

        assertEquals(1, before.size());
        assertSame(first, before.getFirst());
        assertEquals(2, during.size());
        assertTrue(during.stream().anyMatch(nav -> nav == first));
        assertTrue(during.stream().anyMatch(nav -> nav == second));
        assertEquals(1, after.size());
        assertSame(second, after.getFirst());
        assertThrows(UnsupportedOperationException.class, () -> before.add(second));
    }

    @Test
    void competingWritersLeaveEveryCompletedMembershipChangePublished() throws Exception {
        NavigationBatchState<Navigation> state = new NavigationBatchState<>();
        Navigation retired = new Navigation();
        Navigation first = new Navigation();
        Navigation second = new Navigation();
        state.activate(retired);
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var writerA = workers.submit(() -> {
                await(start);
                state.activate(first);
                state.deactivate(retired);
            });
            var writerB = workers.submit(() -> {
                await(start);
                state.activate(second);
            });
            start.countDown();
            writerA.get(5, TimeUnit.SECONDS);
            writerB.get(5, TimeUnit.SECONDS);
        }
        List<Navigation> published = state.activeSnapshot();
        assertEquals(2, published.size());
        assertTrue(published.stream().anyMatch(nav -> nav == first));
        assertTrue(published.stream().anyMatch(nav -> nav == second));
    }

    public static Object forwardedLithiumLevel;

    public static void forwardBatchCall(String methodName) throws Exception {
        if ("fabrolia$drainNavigationBatch".equals(methodName)) return;
        Method m = LithiumServerLevel.class.getDeclaredMethod(methodName);
        m.setAccessible(true);
        m.invoke(forwardedLithiumLevel);
    }

    @Test
    void explosionNotifiesActiveLithiumNavigationsImmediately() throws Exception {
        NavigationBatchState<PathNavigation> navState = new NavigationBatchState<>();
        Object lithiumLevel = TestUnsafe.unsafe().allocateInstance(concreteSubclass(LithiumServerLevel.class, null));
        TestUnsafe.set(LithiumServerLevel.class, lithiumLevel, "fabrolia$navigationState", navState);

        Cow mob = TestUnsafe.allocate(Cow.class);
        SafeTestNavigation nav = TestUnsafe.allocate(SafeTestNavigation.class);
        nav.mob = mob;
        navState.activate(nav);

        String batchIface = null;
        try {
            Class.forName("com.axalotl.fabrolia.common.parallelised.utils.FabroliaNavigationBatch");
            batchIface = "com/axalotl/fabrolia/common/parallelised/utils/FabroliaNavigationBatch";
        } catch (ClassNotFoundException ignored) {
            // Absent after the explosion batch is removed.
        }
        Object explosionLevel = TestUnsafe.unsafe().allocateInstance(
                concreteSubclass(ServerLevelMixin.class, batchIface));
        TestUnsafe.set(ServerLevelMixin.class, explosionLevel, "fabrolia$explosionLock", new Object());

        Method updateActiveListeners = LithiumServerLevel.class.getDeclaredMethod(
                "updateActiveListeners", BlockPos.class, BlockState.class, BlockState.class,
                int.class, CallbackInfo.class, List.class);
        updateActiveListeners.setAccessible(true);

        Method createExplosion = ServerLevelMixin.class.getDeclaredMethod(
                "createExplosion", Entity.class, DamageSource.class, ExplosionDamageCalculator.class,
                double.class, double.class, double.class, float.class, boolean.class,
                Level.ExplosionInteraction.class, ParticleOptions.class, ParticleOptions.class,
                WeightedList.class, Holder.class, Operation.class);
        createExplosion.setAccessible(true);

        List<PathNavigation> notifiedDuringBlast = new ArrayList<>();
        Operation<Void> blastBody = args -> {
            try {
                updateActiveListeners.invoke(lithiumLevel, BlockPos.ZERO, null, null, 0, null, notifiedDuringBlast);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return null;
        };

        forwardedLithiumLevel = lithiumLevel;
        try {
            createExplosion.invoke(explosionLevel, null, null, null, 0.0, 64.0, 0.0, 4.0f, false,
                    Level.ExplosionInteraction.TNT, null, null, null, null, blastBody);
        } finally {
            forwardedLithiumLevel = null;
        }

        assertEquals(List.of(nav), notifiedDuringBlast,
                "active Lithium navigations must be added to vanilla's recompute list during the explosion");
    }

    private static Class<?> concreteSubclass(Class<?> mixin, String batchInterfaceInternalName) {
        String name = "test/Concrete_" + mixin.getSimpleName() + "_" + System.nanoTime();
        String parent = mixin.getName().replace('.', '/');
        String[] interfaces = batchInterfaceInternalName == null ? null : new String[]{batchInterfaceInternalName};
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, parent, interfaces);
        if (mixin == ServerLevelMixin.class) {
            MethodVisitor getLevel = writer.visitMethod(Opcodes.ACC_PUBLIC, "getLevel",
                    "()Lnet/minecraft/server/level/ServerLevel;", null, null);
            getLevel.visitCode();
            getLevel.visitInsn(Opcodes.ACONST_NULL);
            getLevel.visitInsn(Opcodes.ARETURN);
            getLevel.visitMaxs(1, 1);
            getLevel.visitEnd();
        }
        if (batchInterfaceInternalName != null) {
            String owner = NavigationBatchStateTest.class.getName().replace('.', '/');
            for (String m : List.of("fabrolia$beginNavigationBatch", "fabrolia$endNavigationBatch",
                    "fabrolia$drainNavigationBatch")) {
                MethodVisitor mv = writer.visitMethod(Opcodes.ACC_PUBLIC, m, "()V", null, null);
                mv.visitCode();
                mv.visitLdcInsn(m);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "forwardBatchCall",
                        "(Ljava/lang/String;)V", false);
                mv.visitInsn(Opcodes.RETURN);
                mv.visitMaxs(1, 1);
                mv.visitEnd();
            }
        }
        writer.visitEnd();
        String binaryName = name.replace('/', '.');
        return new ClassLoader(NavigationBatchStateTest.class.getClassLoader()) {
            Class<?> define(byte[] bytes) {
                return defineClass(binaryName, bytes, 0, bytes.length);
            }
        }.define(writer.toByteArray());
    }

    private static final class SafeTestNavigation extends PathNavigation implements FabroliaSafeNavigation {
        Mob mob;

        private SafeTestNavigation() {
            super(null, null);
        }

        @Override
        public boolean fabrolia$shouldRecomputePathSafe(BlockPos pos) {
            return true;
        }

        @Override
        public Mob fabrolia$navMob() {
            return mob;
        }

        @Override
        protected PathFinder createPathFinder(int maxVisitedNodes) {
            return null;
        }

        @Override
        protected Vec3 getTempMobPos() {
            return Vec3.ZERO;
        }

        @Override
        protected boolean canUpdatePath() {
            return true;
        }

        @Override
        public boolean canNavigateGround() {
            return true;
        }

        @Override
        public boolean isStableDestination(BlockPos pos) {
            return true;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "navigation test rendezvous timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}

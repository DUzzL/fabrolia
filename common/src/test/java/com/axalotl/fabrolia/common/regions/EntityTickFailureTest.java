package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelMixin;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import example.foreignmod.ForeignMod;
import net.minecraft.ReportedException;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.cow.Cow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An entity whose tick throws. The loader or a mod may take it out of the world inside vanilla's
 * {@code guardEntityTick}; only what gets past it stops the server.
 */
@Isolated
final class EntityTickFailureTest {

    private static Field orphan;
    private Object previousFailure;

    @BeforeAll
    static void bootstrapMinecraft() throws Exception {
        TickDomainsProductionPathTest.bootstrapMinecraft();
        orphan = TestUnsafe.field(RegionScheduler.class, "orphanFatalFailure");
    }

    @BeforeEach
    void healthy() throws Exception {
        previousFailure = orphan.get(null);
        orphan.set(null, null);
    }

    @AfterEach
    void restore() throws Exception {
        orphan.set(null, previousFailure);
    }

    @Test
    void theLeaseEndsAndTheFailureIsNotPublishedYet() throws Exception {
        Object level = TestUnsafe.unsafe().allocateInstance(concrete(ServerLevelMixin.class));
        Beast entity = beast();
        Beast vehicle = beast();
        RuntimeException broken = ForeignMod.exception("a broken entity");
        Operation<Void> body = args -> {
            assertFalse(entity.lease.tryBegin(), "the tick runs under the lease");
            throw broken;
        };
        assertSame(broken, thrownBy(ServerLevelMixin.class.getDeclaredMethod(
                "fabrolia$guardTickNonPassenger", Entity.class, Operation.class), level, entity, body));
        assertSame(broken, thrownBy(ServerLevelMixin.class.getDeclaredMethod(
                "fabrolia$guardTickPassenger", Entity.class, Entity.class, Operation.class),
                level, vehicle, entity, body));
        assertTrue(entity.lease.tryBegin(), "the lease is free again");
        assertNull(RegionScheduler.workerFailureOrNull());
    }

    @Test
    void loaderCanContainAFailureInAPostponedEffect() throws Exception {
        FailingLevel level = level(null);
        level.contains = true;
        Beast actor = beast();
        TestUnsafe.set(Entity.class, actor, "level", level);
        MobTurn turn = new MobTurn();
        var task = new java.util.concurrent.FutureTask<Void>(() -> {
            var worker = (RegionWorkerThread) Thread.currentThread();
            worker.islandDispatchInFlight = true;
            turn.enter(worker, null, reason -> { throw new AssertionError(reason); });
            try { MobTurn.record(() -> { throw ForeignMod.exception("broken pickup"); }); }
            finally { turn.leave(worker); }
            return null;
        });
        new RegionWorkerThread(task, "post-effect").start();
        task.get(3, java.util.concurrent.TimeUnit.SECONDS);
        turn.apply(actor);
        assertEquals(1, level.contained);
        assertNull(RegionScheduler.workerFailureOrNull());
    }

    @Test
    void aContainedFailureIsNoReasonToStop() throws Exception {
        FailingLevel level = level(ForeignMod.exception("a broken entity"));
        level.contains = true;
        Beast entity = beast();
        ParallelProcessor.tickEntityVanillaGuarded(level, entity, true);
        assertEquals(1, level.contained);
        assertNull(RegionScheduler.workerFailureOrNull());
        assertFalse(ParallelProcessor.IN_ENTITY_TICK.get());
    }

    @Test
    void anyOtherFailureStopsTheServerWithVanillasReport() throws Exception {
        RuntimeException broken = ForeignMod.exception("a broken entity");
        FailingLevel level = level(broken);
        Beast entity = beast();
        ReportedException thrown = assertThrows(ReportedException.class,
                () -> ParallelProcessor.tickEntityVanillaGuarded(level, entity, true));
        assertEquals("Ticking entity", thrown.getReport().getTitle());
        assertSame(broken, thrown.getCause());
        assertSame(thrown, RegionScheduler.workerFailureOrNull());
        assertFalse(ParallelProcessor.IN_ENTITY_TICK.get());
    }

    /** The wrapper of the player's own tick published first: the crash report did not name the player. */
    @Test
    void aPlayersFailureIsLeftToTheSameGuard() throws Exception {
        String wrapper = TestSources.section(
                TestSources.fabroliaSourceOrThrow("common/mixin/server/ServerPlayerMixin.java"),
                "private void fabrolia$accountPlayerTick(", "\n    }\n");
        assertTrue(wrapper.contains("original.call();"));
        assertFalse(wrapper.contains("catch"), wrapper);
    }

    /** NeoForge would discard the entity that happened to tick when another island failed. */
    @Test
    void theFailureOfAnotherIslandCostsNoEntity() throws Exception {
        RuntimeException elsewhere = ForeignMod.exception("another island");
        FailingLevel level = level(null);
        level.contains = true;
        level.during = () -> {
            RegionScheduler.publishFatalAndSelectWinner(elsewhere);
            RegionScheduler.throwWorkerFailureIfAny();
        };
        assertSame(elsewhere, assertThrows(RuntimeException.class,
                () -> ParallelProcessor.tickEntityVanillaGuarded(level, beast(), true)));
        assertEquals(0, level.contained);
    }

    /** A class that adds nothing to the abstract mixin class. */
    private static Class<?> concrete(Class<?> mixin) {
        String parent = mixin.getName().replace('.', '/');
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "test/Concrete", null, parent, null);
        writer.visitEnd();
        return new ClassLoader(EntityTickFailureTest.class.getClassLoader()) {
            Class<?> define(byte[] bytes) {
                return defineClass("test.Concrete", bytes, 0, bytes.length);
            }
        }.define(writer.toByteArray());
    }

    private static Throwable thrownBy(Method method, Object target, Object... arguments) {
        method.setAccessible(true);
        return assertThrows(InvocationTargetException.class, () -> method.invoke(target, arguments)).getCause();
    }

    private static Beast beast() throws Exception {
        Beast beast = TestUnsafe.allocate(Beast.class);
        beast.lease = new EntityTickLease();
        return beast;
    }

    private static FailingLevel level(RuntimeException failure) throws Exception {
        FailingLevel level = TestUnsafe.allocate(FailingLevel.class);
        level.during = () -> { throw failure; };
        return level;
    }

    private static final class Beast extends Cow implements ParallelProcessor.TickGuard {
        EntityTickLease lease;

        private Beast() {
            super(null, null);
        }

        @Override
        public EntityTickLease fabrolia$tickLease() {
            return lease;
        }

        @Override
        public byte fabrolia$getSyncCache() {
            return 0;
        }

        @Override
        public void fabrolia$setSyncCache(byte value) {
        }

        @Override
        public void fillCrashReportCategory(net.minecraft.CrashReportCategory category) {
            category.setDetail("Entity", "a test's cow");
        }
    }

    /** A level whose entities fail, with the containment of NeoForge or of a mod switched on or off. */
    private static final class FailingLevel extends TickDomainsProductionPathTest.TestLevel {
        Runnable during;
        boolean contains;
        int contained;

        @Override
        public void tickNonPassenger(Entity entity) {
            during.run();
        }

        @Override
        public <T extends Entity> void guardEntityTick(Consumer<T> tick, T entity) {
            if (!contains) {
                super.guardEntityTick(tick, entity);
                return;
            }
            try {
                tick.accept(entity);
            } catch (Throwable broken) {
                contained++;
            }
        }
    }
}

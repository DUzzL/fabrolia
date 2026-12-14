package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.SharedConstants;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Main's heal backstop visits only the dirty set — the dispatch members of a
 * global domain plus their same-domain neighbours — and rescues an orphan born
 * after the cut that holds a member's color gate without scanning distant cells.
 */
@Isolated
class HealDirtySetTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void scopedPassSealsAnOrphanNextToAMember() throws Exception {
        try (Fixture f = new Fixture()) {
            EpochDomain d = f.runtime.globalDomain;
            f.arm(d, 5L);
            Region member = f.region(0, 0, d, 5L, 5L, 4L);   // grouped, ran, never sealed
            Region orphan = f.region(1, 0, d, 4L, 4L, 4L);   // born after the cut, adjacent
            Region far = f.region(6, 6, d, 4L, 4L, 4L);      // not adjacent to any member
            d.healScope = List.of(member);

            assertTrue(f.heal(d), "an orphan seal is a real rescue");
            assertTrue(orphan.hasSealedDone(5L), "the post-cut orphan no longer holds the member's gate");
            assertTrue(member.hasSealedDone(5L));
            assertFalse(far.hasSealedDone(5L), "a region outside the dirty set is not scanned");
        }
    }

    private static final class TestLevel extends ServerLevel {
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }

    private static final class Fixture implements AutoCloseable {
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        final Object oldServer = field(ParallelProcessor.class, "server").get(null);
        final Object oldFailure = field(RegionScheduler.class, "orphanFatalFailure").get(null);
        final RegionizedServer runtime;

        Fixture() throws Exception {
            assertNull(field(RegionScheduler.class, "pool").get(null));
            MinecraftServer server = (MinecraftServer) unsafe.allocateInstance(TestDedicatedServer.class);
            field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
            field(ParallelProcessor.class, "server").set(null, server);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
            TestLevel level = (TestLevel) unsafe.allocateInstance(TestLevel.class);
            field(ServerLevel.class, "server").set(level, server);
            runtime = new RegionizedServer(level, new RegionGrid(3));
        }

        /** Dispatched queue-only global epoch. */
        void arm(EpochDomain d, long epoch) throws Exception {
            d.epoch = epoch;
            d.dispatchedEpoch = epoch;
            field(RegionizedServer.class, "queueOnlyEntityEpoch").setLong(runtime, epoch);
        }

        Region region(int rx, int rz, EpochDomain d, long grouped, long entity, long done) {
            long key = (rx & 0xFFFFFFFFL) | (((long) rz & 0xFFFFFFFFL) << 32);
            Region r = runtime.regionizer().regionForGridKey(key);
            r.domain = d;
            r.groupedEpoch = grouped;
            r.entityEpoch = entity;
            r.doneEpoch = done;
            return r;
        }

        boolean heal(EpochDomain d) throws Exception {
            Method heal = RegionScheduler.class.getDeclaredMethod("healDomainScope",
                    RegionizedServer.class, EpochDomain.class, long.class);
            heal.setAccessible(true);
            return (boolean) heal.invoke(null, runtime, d, System.nanoTime());
        }

        @Override public void close() throws Exception {
            field(ParallelProcessor.class, "server").set(null, oldServer);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, oldFailure);
        }
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}

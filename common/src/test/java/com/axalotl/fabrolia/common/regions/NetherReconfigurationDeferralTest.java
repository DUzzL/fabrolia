package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.google.common.collect.ImmutableList;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A player's {@code switchToConfig} inside an entered Nether transfer waits for the transfer's
 * metadata tail, like its disconnect: the reservation accepts both kinds of listener exit for
 * one listener, delivers them on Main in acceptance order, lets the delivered body run when it
 * re-enters, and fails loud on a second body of the same kind.
 */
@Isolated
class NetherReconfigurationDeferralTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void reconfigurationAndDisconnectWaitForTheTailAndRunInAcceptanceOrder() throws Exception {
        try (Fixture f = new Fixture()) {
            ServerGamePacketListenerImpl listener = f.listener();
            List<String> ran = new ArrayList<>();
            var reservation = f.reservation();

            assertFalse(accept(reservation, listener, () -> ran.add("early"), true),
                    "before the transfer entered, the body runs now");

            f.set(reservation, "entered", true);
            List<Boolean> reentry = new ArrayList<>();
            // Each delivered body re-enters its own entry point, which must then run it.
            assertTrue(accept(reservation, listener, () -> {
                reentry.add(acceptUnchecked(reservation, listener, true));
                ran.add("reconfiguration");
            }, true));
            assertTrue(accept(reservation, listener, () -> {
                reentry.add(acceptUnchecked(reservation, listener, false));
                ran.add("disconnect");
            }, false), "a disconnect after a deferred reconfiguration is accepted too");
            assertThrows(IllegalStateException.class,
                    () -> accept(reservation, listener, () -> ran.add("again"), true),
                    "a second reconfiguration of one listener fails loud");
            assertTrue(ran.isEmpty(), "nothing runs before the metadata tail");

            f.invoke(reservation, "deliverDisconnects");
            assertEquals(List.of("reconfiguration", "disconnect"), ran, "delivered in acceptance order");
            assertEquals(List.of(false, false), reentry, "a delivered body is not deferred again");

            f.set(reservation, "entered", false);
            f.clearDeferred(reservation);
            reservation.cancel(null);
            assertFalse(accept(reservation, listener, () -> ran.add("late"), true),
                    "a terminal reservation runs the body now");
        }
    }

    private static boolean accept(NetherPortalPlayerAccess.Reservation reservation,
                                  ServerGamePacketListenerImpl listener, Runnable body,
                                  boolean reconfiguration) {
        synchronized (reservation) {
            return reservation.acceptListenerExit(listener, body, reconfiguration);
        }
    }

    private static boolean acceptUnchecked(NetherPortalPlayerAccess.Reservation reservation,
                                           ServerGamePacketListenerImpl listener, boolean reconfiguration) {
        return accept(reservation, listener, () -> {
            throw new AssertionError("re-entry must not be deferred");
        }, reconfiguration);
    }

    private static class Frame extends ItemFrame implements ParallelProcessor.TickGuard {
        volatile boolean captured;
        private Frame() { super(null, null); }
        @Override public EntityTickLease fabrolia$tickLease() { throw new AssertionError("not ticking"); }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
        @Override public boolean fabrolia$mayBePortalCaptured() { return captured; }
        @Override public void fabrolia$setPortalCaptured(boolean value) { captured = value; }
    }

    private static final class Fixture implements AutoCloseable {
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        final Class<?> transferType = Class.forName(NetherPortalTransfers.class.getName() + "$Transfer");
        final Map<Entity, ?> captured;
        final Object priorPool = field(RegionScheduler.class, "pool").get(null);
        final Object priorActive = field(RegionScheduler.class, "active").get(null);
        final Object priorFailure = field(RegionScheduler.class, "orphanFatalFailure").get(null);

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            captured = (Map<Entity, ?>) field(NetherPortalPlayerAccess.class, "CAPTURED").get(null);
            assertTrue(captured.isEmpty());
            field(RegionScheduler.class, "pool").set(null, null);
            field(RegionScheduler.class, "active").set(null, false);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
        }

        NetherPortalPlayerAccess.Reservation reservation() throws Exception {
            Frame root = (Frame) unsafe.allocateInstance(Frame.class);
            field(Entity.class, "passengers").set(root, ImmutableList.of());
            Constructor<?> constructor = transferType.getDeclaredConstructor(
                    Entity.class, ServerLevel.class, EpochDomain.class, long.class);
            constructor.setAccessible(true);
            var reservation = NetherPortalPlayerAccess.reserve(root, constructor.newInstance(root, null, null, 0L));
            assertNotNull(reservation);
            return reservation;
        }

        ServerGamePacketListenerImpl listener() throws Exception {
            return (ServerGamePacketListenerImpl) unsafe.allocateInstance(ServerGamePacketListenerImpl.class);
        }

        void clearDeferred(NetherPortalPlayerAccess.Reservation reservation) throws Exception {
            for (String name : new String[]{"disconnects", "reconfigurations"}) {
                ((Map<?, ?>) field(NetherPortalPlayerAccess.Reservation.class, name).get(reservation)).clear();
            }
            ((Collection<?>) field(NetherPortalPlayerAccess.Reservation.class, "disconnectOrder")
                    .get(reservation)).clear();
        }

        void set(Object target, String name, Object value) throws Exception {
            field(NetherPortalPlayerAccess.Reservation.class, name).set(target, value);
        }

        void invoke(Object target, String name) throws Exception {
            Method method = NetherPortalPlayerAccess.Reservation.class.getDeclaredMethod(name);
            method.setAccessible(true);
            try {
                method.invoke(target);
            } catch (InvocationTargetException wrapper) {
                if (wrapper.getCause() instanceof Exception failure) throw failure;
                if (wrapper.getCause() instanceof Error failure) throw failure;
                throw wrapper;
            }
        }

        @Override public void close() throws Exception {
            try {
                assertTrue(captured.isEmpty());
            } finally {
                field(RegionScheduler.class, "pool").set(null, priorPool);
                field(RegionScheduler.class, "active").set(null, priorActive);
                field(RegionScheduler.class, "orphanFatalFailure").set(null, priorFailure);
            }
        }
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}

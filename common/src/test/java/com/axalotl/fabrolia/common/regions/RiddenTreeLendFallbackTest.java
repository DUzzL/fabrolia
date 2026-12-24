package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FIX11 item 4: the three fall-back branches of {@link IslandCommands}' {@code runLentRiddenBodies}.
 * Each test queues a lendable ridden-tree receipt, puts Main's state into one branch (a global fence
 * frame, an open lease, a routed batch, a held island claim), runs the real method, and checks that
 * the branch is taken and counted, that nothing is lent (the body does not run, the receipt stays
 * OPEN and queued for c3's fence path, the claim ledger is untouched).
 *
 * <p>The state lives in private statics of {@code IslandCommands}; the test sets it by reflection and
 * restores every field afterwards.
 */
class RiddenTreeLendFallbackTest {

    private Object savedFence;
    private Object savedLease;
    private boolean savedInBatch;
    private final ArrayList<Object> queuedByTest = new ArrayList<>();
    private final ArrayList<IslandRegistry.PIsland> heldByTest = new ArrayList<>();

    private static Field field(String name) throws ReflectiveOperationException {
        Field f = IslandCommands.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Class<?> nested(String simpleName) {
        for (Class<?> c : IslandCommands.class.getDeclaredClasses()) {
            if (c.getSimpleName().equals(simpleName)) return c;
        }
        throw new AssertionError("no nested class " + simpleName);
    }

    private static Object newNested(String simpleName, Class<?>[] types, Object... args)
            throws ReflectiveOperationException {
        Constructor<?> c = nested(simpleName).getDeclaredConstructor(types);
        c.setAccessible(true);
        return c.newInstance(args);
    }

    @SuppressWarnings("unchecked")
    private static Collection<Object> routed() throws ReflectiveOperationException {
        return (Collection<Object>) field("ROUTED").get(null);
    }

    @SuppressWarnings("unchecked")
    private static ArrayList<IslandRegistry.PIsland> mainHeld() throws ReflectiveOperationException {
        return (ArrayList<IslandRegistry.PIsland>) field("MAIN_HELD").get(null);
    }

    private static void runLentRiddenBodies() throws Throwable {
        Method m = IslandCommands.class.getDeclaredMethod("runLentRiddenBodies", long.class);
        m.setAccessible(true);
        try {
            m.invoke(null, Long.MAX_VALUE);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** A ridden-tree receipt as routeEntityOrdinal queues it: lendable, OPEN, a parked waiter named. */
    private IslandCommands.Invocation queueRidden(IslandRegistry.PIsland owner, AtomicBoolean ran, boolean lendable)
            throws ReflectiveOperationException {
        IslandCommands.Invocation inv = new IslandCommands.Invocation(
                "entity_ordinal", owner.id, "<ridden tree (test)>");
        inv.riddenLend = lendable;
        Object fut = newNested("RoutedResult", new Class<?>[0]);
        BooleanSupplier body = () -> {
            ran.set(true);
            return true;
        };
        Thread waiter = new Thread(() -> { }, "test-parked-coordinator-" + owner.id);
        Object cmd = newNested("RoutedCmd",
                new Class<?>[]{IslandCommands.Invocation.class, BooleanSupplier.class, nested("RoutedResult"),
                        Runnable.class, long.class, boolean.class, IslandRegistry.PIsland.class, Thread.class},
                inv, body, fut, null, 0L, false, owner, waiter);
        routed().add(cmd);
        queuedByTest.add(cmd);
        return inv;
    }

    private static Object frame() throws ReflectiveOperationException {
        return newNested("GlobalFenceFrame", new Class<?>[]{Thread.class, IslandRegistry.PIsland.class},
                Thread.currentThread(), null);
    }

    @BeforeEach
    void save() throws ReflectiveOperationException {
        savedFence = field("ACTIVE_FENCE").get(null);
        savedLease = field("LEASE").get(null);
        savedInBatch = field("inBatch").getBoolean(null);
        assertNull(savedFence, "no fence frame left by another test");
        assertNull(savedLease, "no lease left by another test");
        assertFalse(savedInBatch);
        assertTrue(mainHeld().isEmpty(), "no Main claim left by another test");
    }

    @AfterEach
    void restore() throws ReflectiveOperationException {
        field("ACTIVE_FENCE").set(null, savedFence);
        field("LEASE").set(null, savedLease);
        field("inBatch").setBoolean(null, savedInBatch);
        mainHeld().removeAll(heldByTest);
        routed().removeAll(queuedByTest);
    }

    private void assertNotLent(IslandCommands.Invocation inv, AtomicBoolean ran, IslandRegistry.PIsland owner)
            throws ReflectiveOperationException {
        assertFalse(ran.get(), "the body does not run on the lend path");
        assertEquals(IslandCommands.LEND_OPEN, inv.lend.get(), "the receipt stays open for the fence path");
        assertTrue(routed().containsAll(queuedByTest), "the receipt stays queued for the batch");
        assertNull(owner.claimHolder, "the claim ledger is untouched");
        assertNull(owner.riddenLend);
        assertFalse(IslandCommands.mainHolds(owner));
    }

    @Test
    void insideAGlobalFenceFrameMainDoesNotLend() throws Throwable {
        IslandRegistry.PIsland owner = new IslandRegistry.PIsland(4201L, 0L);
        AtomicBoolean ran = new AtomicBoolean();
        IslandCommands.Invocation inv = queueRidden(owner, ran, true);
        field("ACTIVE_FENCE").set(null, frame());
        long fenced = IslandCommands.RIDDEN_LEND_FENCED.sum();
        long leased = IslandCommands.RIDDEN_LEND_LEASED.sum();
        long held = IslandCommands.RIDDEN_LEND_HELD.sum();
        runLentRiddenBodies();
        assertEquals(fenced + 1, IslandCommands.RIDDEN_LEND_FENCED.sum());
        assertEquals(leased, IslandCommands.RIDDEN_LEND_LEASED.sum());
        assertEquals(held, IslandCommands.RIDDEN_LEND_HELD.sum());
        assertNotLent(inv, ran, owner);
    }

    @Test
    void insideALeaseMainDoesNotLend() throws Throwable {
        IslandRegistry.PIsland owner = new IslandRegistry.PIsland(4202L, 0L);
        IslandRegistry.PIsland lessee = new IslandRegistry.PIsland(4203L, 0L);
        AtomicBoolean ran = new AtomicBoolean();
        IslandCommands.Invocation inv = queueRidden(owner, ran, true);
        // Production publishes a lease only inside its held frame, so the fence branch answers first
        // there (see the next test); the lease branch alone is reached with the frame already gone.
        field("LEASE").set(null, newNested("Lease",
                new Class<?>[]{IslandRegistry.PIsland.class, nested("GlobalFenceFrame"), Thread.class, long.class,
                        long.class},
                lessee, frame(), Thread.currentThread(), 0L, 0L));
        long fenced = IslandCommands.RIDDEN_LEND_FENCED.sum();
        long leased = IslandCommands.RIDDEN_LEND_LEASED.sum();
        runLentRiddenBodies();
        assertEquals(leased + 1, IslandCommands.RIDDEN_LEND_LEASED.sum());
        assertEquals(fenced, IslandCommands.RIDDEN_LEND_FENCED.sum());
        assertNotLent(inv, ran, owner);
    }

    @Test
    void aLeaseInsideItsFrameCountsAsTheFence() throws Throwable {
        IslandRegistry.PIsland owner = new IslandRegistry.PIsland(4204L, 0L);
        AtomicBoolean ran = new AtomicBoolean();
        IslandCommands.Invocation inv = queueRidden(owner, ran, true);
        Object frame = frame();
        field("ACTIVE_FENCE").set(null, frame);
        field("LEASE").set(null, newNested("Lease",
                new Class<?>[]{IslandRegistry.PIsland.class, nested("GlobalFenceFrame"), Thread.class, long.class,
                        long.class},
                owner, frame, Thread.currentThread(), 0L, 0L));
        long fenced = IslandCommands.RIDDEN_LEND_FENCED.sum();
        long leased = IslandCommands.RIDDEN_LEND_LEASED.sum();
        runLentRiddenBodies();
        assertEquals(fenced + 1, IslandCommands.RIDDEN_LEND_FENCED.sum());
        assertEquals(leased, IslandCommands.RIDDEN_LEND_LEASED.sum());
        assertNotLent(inv, ran, owner);
    }

    @Test
    void insideARoutedBatchMainDoesNotLend() throws Throwable {
        IslandRegistry.PIsland owner = new IslandRegistry.PIsland(4205L, 0L);
        AtomicBoolean ran = new AtomicBoolean();
        IslandCommands.Invocation inv = queueRidden(owner, ran, true);
        field("inBatch").setBoolean(null, true);
        long held = IslandCommands.RIDDEN_LEND_HELD.sum();
        runLentRiddenBodies();
        assertEquals(held + 1, IslandCommands.RIDDEN_LEND_HELD.sum());
        assertNotLent(inv, ran, owner);
    }

    @Test
    void whileMainHoldsAnIslandClaimItDoesNotLend() throws Throwable {
        IslandRegistry.PIsland owner = new IslandRegistry.PIsland(4206L, 0L);
        IslandRegistry.PIsland other = new IslandRegistry.PIsland(4207L, 0L);
        AtomicBoolean ran = new AtomicBoolean();
        IslandCommands.Invocation inv = queueRidden(owner, ran, true);
        mainHeld().add(other);
        heldByTest.add(other);
        long held = IslandCommands.RIDDEN_LEND_HELD.sum();
        runLentRiddenBodies();
        assertEquals(held + 1, IslandCommands.RIDDEN_LEND_HELD.sum());
        assertNotLent(inv, ran, owner);
        assertEquals(1, mainHeld().size(), "Main's own claim is left as it was");
    }

    @Test
    void withoutALendableReceiptNoBranchIsCounted() throws Throwable {
        IslandRegistry.PIsland owner = new IslandRegistry.PIsland(4208L, 0L);
        AtomicBoolean ran = new AtomicBoolean();
        // A receipt that is not a ridden tree, and a ridden one whose coordinator already left.
        IslandCommands.Invocation plain = queueRidden(owner, ran, false);
        IslandCommands.Invocation left = queueRidden(owner, ran, true);
        IslandCommands.closeLend(left.lend);
        field("ACTIVE_FENCE").set(null, frame());
        field("inBatch").setBoolean(null, true);
        long fenced = IslandCommands.RIDDEN_LEND_FENCED.sum();
        long leased = IslandCommands.RIDDEN_LEND_LEASED.sum();
        long held = IslandCommands.RIDDEN_LEND_HELD.sum();
        runLentRiddenBodies();
        assertEquals(fenced, IslandCommands.RIDDEN_LEND_FENCED.sum());
        assertEquals(leased, IslandCommands.RIDDEN_LEND_LEASED.sum());
        assertEquals(held, IslandCommands.RIDDEN_LEND_HELD.sum());
        assertFalse(ran.get());
        assertEquals(IslandCommands.LEND_OPEN, plain.lend.get());
        assertEquals(IslandCommands.LEND_CLOSED, left.lend.get());
        assertTrue(routed().containsAll(queuedByTest));
    }
}

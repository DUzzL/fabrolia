package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.compat.mobs.MobAdmission;
import com.axalotl.fabrolia.common.compat.mobs.MobAdmission.Way;
import com.axalotl.fabrolia.common.compat.mobs.MobAdmission.Work;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/** All opaque callers can reach each other through scripts and commands, so they have a single turn. */
public final class ModMobTurn {
    private static final AtomicReference<RegionWorkerThread> HOLDER = new AtomicReference<>();
    private static final ThreadLocal<Work> CONTINUATION = new ThreadLocal<>();
    private static final LongAdder LOANS = new LongAdder();
    private static final long STALL = 2_000_000_000L;
    private static volatile long progress;

    private ModMobTurn() {}

    static Work work(Entity entity) {
        Work result = null;
        if (entity instanceof Mob) {
            var id = EntityType.getKey(entity.getType());
            if (!id.getNamespace().equals("minecraft") || MobAdmission.current().patched(entity.getClass())) {
                var work = MobAdmission.current().work(entity.getClass(), id);
                if (work.way() == Way.COOPERATIVE) return work;
                if (work.way() != Way.MAIN) result = work;
            }
        }
        for (var rider : entity.getPassengers()) {
            Work nested = work(rider);
            if (nested == null) continue;
            if (nested.way() == Way.COOPERATIVE) return nested;
            if (result == null) result = nested;
        }
        return result;
    }

    static void run(RegionizedServer runtime, IslandRegistry.PIsland owner, Work work, Runnable body) {
        var worker = (RegionWorkerThread) Thread.currentThread();
        Work previous = worker.modMob;
        boolean locked = work.way() == Way.COOPERATIVE && HOLDER.get() != worker;
        if (locked) acquire(runtime, owner, worker);
        worker.modMob = work;
        try {
            body.run();
        } finally {
            worker.modMob = previous;
            if (locked) {
                progress = System.nanoTime();
                HOLDER.set(null);
            }
        }
    }

    private static void acquire(RegionizedServer runtime, IslandRegistry.PIsland owner, RegionWorkerThread worker) {
        if (!HOLDER.compareAndSet(null, worker)) {
            IslandCommands.endLeaseAtUnitEnd(runtime, owner);
            while (true) {
                var result = IslandCommands.parkUnitUntil(runtime, owner, () -> HOLDER.compareAndSet(null, worker),
                        System.nanoTime() + 25_000_000L, LOANS, null, false, null, null);
                if (result == IslandCommands.UnitPark.DONE) break;
                RegionScheduler.throwWorkerFailureIfAny();
                if (!RegionScheduler.poolRunning()) throw new IllegalStateException("Stopped while waiting for a mod turn");
                checkStall();
            }
        }
        progress = System.nanoTime();
    }

    static void checkStall() {
        var owner = HOLDER.get();
        if (owner == null || System.nanoTime() - progress < STALL) return;
        Work work = owner.modMob;
        if (work == null || owner != HOLDER.get() || System.nanoTime() - progress < STALL
                || !MobAdmission.current().quarantine(work.id())) return;
        var waiting = Thread.currentThread();
        LoggerFactory.getLogger(ModMobTurn.class).error("Mod turn stalled for {}. Main until restart. Holder {}: {} Waiter {}: {}",
                work.id(), owner.getName(), Arrays.toString(owner.getStackTrace()), waiting.getName(), Arrays.toString(waiting.getStackTrace()));
    }

    static void request() {
        if (Thread.currentThread() instanceof RegionWorkerThread worker && worker.modMob != null) {
            worker.modMob.requests().increment();
            if (worker == HOLDER.get()) progress = System.nanoTime();
        }
    }

    static Work borrow(Thread waiter) {
        Work previous = CONTINUATION.get();
        if (waiter instanceof RegionWorkerThread worker && worker.modMob != null) {
            CONTINUATION.set(worker.modMob);
            if (worker == HOLDER.get()) progress = System.nanoTime();
        } else CONTINUATION.remove();
        return previous;
    }

    static void restore(Work previous) {
        if (previous == null) CONTINUATION.remove();
        else CONTINUATION.set(previous);
    }

    static Work current() {
        return Thread.currentThread() instanceof RegionWorkerThread worker ? worker.modMob : CONTINUATION.get();
    }

    public static boolean route(Object target) {
        return Thread.currentThread() instanceof RegionWorkerThread worker && worker.modMob != null
                && (target == null || target instanceof Entity entity && ForeignEntityEffects.isForeign(entity));
    }

    public static Object invoke(MethodHandle method, Object[] args) {
        return IslandMainCall.exact("mob state", () -> {
            try {
                return method.invokeWithArguments(args);
            } catch (Throwable failure) {
                FailStops.<RuntimeException>rethrow(failure);
                throw new AssertionError(failure);
            }
        });
    }
}

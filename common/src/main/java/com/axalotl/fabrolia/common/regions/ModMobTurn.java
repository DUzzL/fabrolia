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
            var admission = MobAdmission.current();
            if ((!id.getNamespace().equals("minecraft") || admission.patched(entity.getClass())) && !admission.quarantined(id)) {
                var work = admission.work(entity.getClass(), id);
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
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) {
            Work outer = CONTINUATION.get();
            if (outer == null || !IslandCommands.fenceWindowHeld()) throw new IllegalStateException("No borrowed mod turn");
            CONTINUATION.set(work);
            try {
                body.run();
            } finally {
                restore(outer);
            }
            return;
        }
        Work previous = worker.modMob;
        boolean locked = work.way() == Way.COOPERATIVE && HOLDER.get() != worker;
        if (locked && !acquire(runtime, owner, worker, work)) {
            // No mob method has started. The venue check in the body now hands this tick to Main.
            body.run();
            return;
        }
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

    private static boolean acquire(RegionizedServer runtime, IslandRegistry.PIsland owner, RegionWorkerThread worker, Work work) {
        if (!HOLDER.compareAndSet(null, worker)) {
            IslandCommands.endLeaseAtUnitEnd(runtime, owner);
            while (true) {
                var result = IslandCommands.parkUnitUntil(runtime, owner, () -> HOLDER.compareAndSet(null, worker),
                        System.nanoTime() + 25_000_000L, LOANS, null, false, null, null);
                if (result == IslandCommands.UnitPark.DONE) break;
                RegionScheduler.throwWorkerFailureIfAny();
                if (!RegionScheduler.poolRunning()) throw new IllegalStateException("Stopped while waiting for a mod turn");
                checkStall();
                if (MobAdmission.current().quarantined(work.id())) return false;
            }
        }
        progress = System.nanoTime();
        return true;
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

    /** Main obtains the turn by quiescing the holders. The fence pump serves a holder's requests first. */
    public static boolean mainAccess(String source) {
        if (!MobAdmission.current().guards(source) || !RegionScheduler.asyncLive()
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(RegionScheduler.getServer())
                || IslandCommands.globalFenceTransitionInProgress() || IslandCommands.fenceWindowHeld()
                || CommandState.mainWindowHeld()) return false;
        return IslandCommands.quiesceAllExcept(null);
    }

    public static boolean cooperative() {
        return Thread.currentThread() instanceof RegionWorkerThread worker && worker == HOLDER.get();
    }

    public static boolean route(Object target) {
        return Thread.currentThread() instanceof RegionWorkerThread worker && worker.modMob != null
                && (target == null || target instanceof Entity entity && ForeignEntityEffects.isForeign(entity));
    }

    /** Events such as a player's interaction can enter the same method outside a mob tick. */
    public static boolean operation(Object target) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return false;
        if (worker.modMob != null) return route(target);
        if (worker.mobTurn != null) MobTurn.gate("mod state");
        var island = IslandMainCall.runningIsland();
        return island != null && IslandCommands.exclusiveCoordinatorIsland(island.domainLevel()) == island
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

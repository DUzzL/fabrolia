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
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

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
            var park = worker.turnPark;
            park.open.set(owner);
            boolean acquired = false;
            try {
                while (!acquired) {
                    var result = IslandCommands.parkUnitUntil(runtime, owner, () -> park.take(owner, worker),
                            System.nanoTime() + 25_000_000L, LOANS, null, false, null, null);
                    acquired = result == IslandCommands.UnitPark.DONE;
                    if (acquired) break;
                    RegionScheduler.throwWorkerFailureIfAny();
                    if (!RegionScheduler.poolRunning()) throw new IllegalStateException("Stopped while waiting for a mod turn");
                    checkStall();
                    if (MobAdmission.current().quarantined(work.id())) return false;
                }
            } finally {
                if (!acquired) {
                    while (!park.open.compareAndSet(owner, null)) LockSupport.parkNanos(20_000L);
                }
            }
        }
        progress = System.nanoTime();
        return true;
    }

    /** Before the first write either the coordinator closes the offer to try the turn, or Main borrows it. */
    static final class Park {
        private final AtomicReference<IslandRegistry.PIsland> open = new AtomicReference<>();
        private IslandRegistry.PIsland borrowed;
        private Thread borrower;
        private int depth;

        private boolean take(IslandRegistry.PIsland owner, RegionWorkerThread worker) {
            if (HOLDER.get() != null || !open.compareAndSet(owner, null)) return false;
            if (HOLDER.compareAndSet(null, worker)) return true;
            open.set(owner);
            return false;
        }
    }

    private static IslandRegistry.PIsland source(IslandRegistry.PIsland island) {
        var source = island.containerClaimSource;
        return source == null ? island : source;
    }

    static boolean waiting(IslandRegistry.PIsland island) {
        return island.claimHolder instanceof RegionWorkerThread worker && worker.turnPark.open.get() == source(island);
    }

    /** A loan stops the coordinator of the whole copper window, not just the requested cell. */
    static boolean lentToMain(IslandRegistry.PIsland island) {
        Thread holder = island.turnLender == null ? island.claimHolder : island.turnLender;
        if (!(holder instanceof RegionWorkerThread worker) || worker.turnPark.borrower != Thread.currentThread()) return false;
        var source = source(island);
        return worker.turnPark.borrowed == source && worker.currentDomain == source.domain
                && (source.claimHolder == worker || source.turnLender == worker)
                && source.unitClaim.get() && island.unitClaim.get();
    }

    static boolean borrowClaim(IslandRegistry.PIsland island) {
        if (!(island.claimHolder instanceof RegionWorkerThread worker)) return false;
        var park = worker.turnPark;
        var source = source(island);
        if (park.borrowed != source) {
            if (!park.open.compareAndSet(source, null)) return false;
            if (island.claimHolder != worker || source(island) != source) {
                park.open.set(source);
                return false;
            }
            park.borrowed = source;
            park.borrower = Thread.currentThread();
        }
        park.depth++;
        island.turnLender = worker;
        island.claimHolder = Thread.currentThread();
        return true;
    }

    static void returnClaim(IslandRegistry.PIsland island) {
        var worker = island.turnLender;
        island.turnLender = null;
        island.claimHolder = worker;
        var park = worker.turnPark;
        if (--park.depth == 0) {
            var source = park.borrowed;
            park.borrowed = null;
            park.borrower = null;
            park.open.set(source);
        }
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
        IslandCommands.wakeTurnRequest(owner);
    }

    /** A lock of the mod itself closed a circle through Main. On Main the mob cannot do that again. */
    static void holdsLock() {
        var work = current();
        if (work != null) MobAdmission.current().quarantine(work.id());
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
        Supplier<Object> body = () -> {
            try {
                return method.invokeWithArguments(args);
            } catch (Throwable failure) {
                FailStops.<RuntimeException>rethrow(failure);
                throw new AssertionError(failure);
            }
        };
        return IslandMainCall.exact("mob state", body, body);
    }
}

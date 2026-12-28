package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Island tick-rate overrides and sprints. A session is attached to a set of cells, not to an island object: {@link
 * #remap} expands it after every rebuild to the whole island that covers one of its cells, and a later split leaves it
 * on every part. Two rates that meet in one island: the lower one applies, both sessions stay. Two sprints: every tick
 * counts for both. Rates change only the pacing of units, never clocks or delays. During a global sprint every island
 * runs one unit per Main tick and local sprints pause.
 */
public final class TemporalControl {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Temporal");
    private static final AtomicLong SESSION_IDS = new AtomicLong();

    /** Nanos per island tick; vanilla's /tick rate sets it. */
    public static volatile long globalIslandTargetNanos = 50_000_000L;

    /** Added to vanilla's tick rate manager: true while Main starts every island tick itself. */
    public interface ManualTickMode {
        boolean fabrolia$manuallyDriven();
    }

    static boolean manuallyDriven(MinecraftServer server) {
        if (server == null) return false;
        var manager = server.tickRateManager();
        if (manager instanceof ManualTickMode mode) return mode.fabrolia$manuallyDriven();
        return manager.isFrozen() || manager.isSprinting(); // untransformed vanilla manager
    }

    public static final class Session {
        public final long id = SESSION_IDS.incrementAndGet();
        /**
         * Never modified once published; {@link #remap} swaps in a new set, because the pacer reads it concurrently.
         */
        public volatile LongOpenHashSet cells = new LongOpenHashSet();
        /** 0 = no rate override; else nanos per logical tick. */
        public volatile long rateNanos;
        /** Remaining sprint ticks; 0 = not sprinting. */
        public final AtomicLong sprintRemaining = new AtomicLong();
        /**
         * The island follows the wall clock 1:1 (never ahead, catches up when behind); rates and sprints are ignored.
         */
        public volatile boolean coherent;
        public volatile String label;

        Session(String label) {
            this.label = label;
        }
    }

    private TemporalControl() {}

    /** The target outlives a server, and vanilla's constructor sets its own rate without {@code setTickRate}. */
    static void adoptServerRate(MinecraftServer server) {
        globalIslandTargetNanos = server.tickRateManager().nanosecondsPerTick();
    }

    /** Drops queued fires and unanswered commands of the closing session and joins the daemon. */
    public static void drainPacer() {
        Pacer p = PACER;
        if (p != null) p.shutdownNormally();
        synchronized (PENDING_ACKS) {
            PENDING_ACKS.clear();
        }
    }

    /**
     * The one thread that starts ordinary island units. Main only seeds an island; from then on each completed or
     * refused attempt arms the next ticket. The daemon parks until the earliest ticket is due (at most {@link
     * #CONTROL_RETRY_NANOS}) and is woken by a new ticket, its acceptance or cancellation, and the end of an attempt it
     * watches.
     */
    public static final Pacer PACER = new Pacer();

    public static final class Pacer implements Runnable {
        static final long CLAIM_RETRY_NANOS = 2_000_000L;
        private static final long READINESS_RETRY_NANOS = 50_000_000L;
        private static final long CONTROL_RETRY_NANOS = 25_000_000L;
        private final DelayQueue<Entry> queue = new DelayQueue<>();
        private final ConcurrentHashMap<IslandRegistry.PIsland, TicketState> states =
                new ConcurrentHashMap<>();
        private volatile Thread thread;
        /** The one thread that may treat an interrupt as a normal stop. */
        private Thread normalStopOwner;
        /** Set before every unpark: a park inside the queue lock or a monitor can absorb the unpark itself. */
        private final AtomicBoolean signalled =
                new AtomicBoolean();
        /**
         * Islands refused because Main held their claim, with their retry ticket; {@link #claimReleased} pulls it
         * forward.
         */
        private final ConcurrentHashMap<IslandRegistry.PIsland, ClaimWaiter>
                claimRetryWaiters = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<ClaimWaiter> releasedClaims =
                new ConcurrentLinkedQueue<>();
        /** Islands whose next unit waits for Main's tick, with their retry ticket. */
        private final ConcurrentHashMap<IslandRegistry.PIsland, ClaimWaiter>
                mainClockWaiters = new ConcurrentHashMap<>();
        /**
         * Islands that wait for Main's topology rebuild, with their retry ticket; {@link #rebuildCommitted} pulls it
         * forward.
         */
        private final ConcurrentHashMap<IslandRegistry.PIsland, ClaimWaiter>
                rebuildWaiters = new ConcurrentHashMap<>();

        private record ClaimWaiter(RegionizedServer rs, IslandRegistry.PIsland island, long ticketId) {}

        /** Makes the daemon re-read its deadlines. Runs no callback, so it is safe inside a success cut. */
        void wake() {
            signalled.set(true);
            Thread owner = thread;
            if (owner != null && owner != Thread.currentThread()) {
                LockSupport.unpark(owner);
            }
        }

        /** Main, after releasing an island claim: retry now if the pacer was refused on that claim. */
        void claimReleased(IslandRegistry.PIsland island) {
            ClaimWaiter waiter = claimRetryWaiters.remove(island);
            if (waiter == null) return;
            releasedClaims.add(waiter);
            wake();
        }

        /** Main, after publishing its tick: every island that waits for it re-checks now. */
        void mainTickPublished() {
            if (mainClockWaiters.isEmpty()) return;
            int n = 0;
            for (var each : mainClockWaiters.entrySet()) {
                if (mainClockWaiters.remove(each.getKey(), each.getValue())) {
                    releasedClaims.add(each.getValue());
                    n++;
                }
            }
            MainClock.noteWake(n);
            if (n > 0) wake();
        }

        /** Main, after a topology rebuild: every island of that level that waits for it re-checks now. */
        void rebuildCommitted(RegionizedServer rs) {
            if (rebuildWaiters.isEmpty()) return;
            int n = 0;
            for (var each : rebuildWaiters.entrySet()) {
                if (each.getValue().rs() == rs && rebuildWaiters.remove(each.getKey(), each.getValue())) {
                    releasedClaims.add(each.getValue());
                    n++;
                }
            }
            MainClock.noteRebuildPulls(n);
            if (n > 0) wake();
        }

        static long retryDelayNanos(IslandTickUnit.AttemptOutcome outcome) {
            return outcome == IslandTickUnit.AttemptOutcome.HOLD
                    ? READINESS_RETRY_NANOS : CLAIM_RETRY_NANOS;
        }

        /**
         * At most one valid ticket per island. A new ticket invalidates the queued one; a started attempt stays valid
         * until the unit completes or is refused.
         */
        static final class TicketState {
            record Ticket(long id, long pacingGen, long deadlineNanos, long fireAtNanos) {}

            private long nextId;
            private Ticket current;
            private boolean queued;
            private boolean inFlight;
            /**
             * Daemon only. Allows one pull per retry period, so that short claims of Main do not cause one attempt per
             * release.
             */
            long lastPullNanos = Long.MIN_VALUE;

            synchronized Ticket arm(long pacingGen, long deadlineNanos,
                                    long fireAtNanos, boolean replaceInFlight) {
                Ticket fresh = prepareArm(pacingGen, deadlineNanos, fireAtNanos,
                        replaceInFlight);
                if (fresh != null) acceptArm(fresh);
                return fresh;
            }

            /** Caller holds this monitor until acceptArm or discard. */
            private Ticket prepareArm(long pacingGen, long deadlineNanos,
                                      long fireAtNanos, boolean replaceInFlight) {
                Ticket old = current;
                if (inFlight && !replaceInFlight
                        && old != null && old.pacingGen == pacingGen) {
                    return null;
                }
                if (queued && old != null
                        && old.pacingGen == pacingGen
                        && old.deadlineNanos == deadlineNanos) {
                    // Already queued for this deadline: Main's seed must not duplicate it, even when it is due.
                    return null;
                }
                return new Ticket(++nextId, pacingGen, deadlineNanos, fireAtNanos);
            }

            /**
             * The queued ticket {@code expectedId} moved forward, but not before its deadline. Null if it is no longer
             * queued or already fires as early.
             */
            synchronized Ticket prepareEarlier(long expectedId, long pacingGen, long nowNanos) {
                Ticket old = current;
                if (!queued || old == null || old.id != expectedId
                        || old.pacingGen != pacingGen) return null;
                long fireAt = old.deadlineNanos == 0
                        ? nowNanos : Math.max(nowNanos, old.deadlineNanos);
                if (fireAt >= old.fireAtNanos) return null;
                return new Ticket(++nextId, pacingGen, old.deadlineNanos, fireAt);
            }

            /**
             * Write landing: the queued ticket of a unit below {@code boundary} fires before its deadline. Null if none
             * waits.
             */
            synchronized Ticket prepareLandingPull(long pacingGen, long nowNanos, long boundary) {
                Ticket old = current;
                if (!queued || old == null || old.pacingGen != pacingGen) return null;
                if (old.deadlineNanos == 0 || old.deadlineNanos >= boundary) return null;
                if (old.fireAtNanos <= nowNanos) return null;
                return new Ticket(++nextId, pacingGen, old.deadlineNanos, nowNanos);
            }

            /** Caller holds this monitor. */
            private void acceptArm(Ticket fresh) {
                current = fresh;
                queued = true;
                inFlight = false;
            }

            /** Undoes an accepted ticket after a fatal failure. */
            private void cancelAcceptedArm(Ticket ticket) {
                if (current != ticket) return;
                nextId++;
                current = null;
                queued = false;
                inFlight = false;
            }

            synchronized boolean begin(Ticket ticket) {
                if (!queued || current != ticket) return false;
                queued = false;
                inFlight = true;
                return true;
            }

            synchronized boolean finish(long ticketId) {
                if (!inFlight || current == null || current.id != ticketId) return false;
                inFlight = false;
                return true;
            }

            synchronized void cancel() {
                nextId++;
                current = null;
                queued = false;
                inFlight = false;
            }
        }

        static final class Entry implements Delayed {
            private static final int OFFERING = 0;
            private static final int ACCEPTED = 1;
            private static final int CANCELLED = 2;
            private static final long OFFERING_PARK_NANOS = 1_000_000L;

            final Pacer pacer;
            final RegionizedServer rs;
            final IslandRegistry.PIsland island;
            final TicketState state;
            final TicketState.Ticket ticket;
            final long islandGen;
            /** Written once, by {@link #fire}. */
            IslandTickUnit.AttemptReceipt firedAttempt;
            private final AtomicInteger publication =
                    new AtomicInteger(OFFERING);

            Entry(Pacer pacer, RegionizedServer rs, IslandRegistry.PIsland island,
                  TicketState state, TicketState.Ticket ticket) {
                this.pacer = pacer;
                this.rs = rs;
                this.island = island;
                this.state = state;
                this.ticket = ticket;
                this.islandGen = island.gen;
            }

            void acceptPublication() {
                if (!publication.compareAndSet(OFFERING, ACCEPTED)) {
                    throw new IllegalStateException("pacer ticket publication was already decided");
                }
                pacer.wake();
            }

            void cancelPublication() {
                if (publication.compareAndSet(OFFERING, CANCELLED)) pacer.wake();
            }

            /**
             * The entry is visible in the queue before its publisher has decided about it. A stop interrupt or a fatal
             * failure ends the wait.
             */
            boolean awaitAcceptedPublication() throws InterruptedException {
                int state;
                while ((state = publication.get()) == OFFERING) {
                    if (Thread.interrupted()) throw new InterruptedException();
                    RegionScheduler.throwWorkerFailureIfAny();
                    LockSupport.parkNanos(this, OFFERING_PARK_NANOS);
                }
                return state == ACCEPTED;
            }

            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(ticket.fireAtNanos - System.nanoTime(),
                        TimeUnit.NANOSECONDS);
            }

            @Override
            public int compareTo(Delayed o) {
                return Long.compare(ticket.fireAtNanos, ((Entry) o).ticket.fireAtNanos);
            }
        }

        /** An attempt the daemon watches; workers only finish the receipt and unpark the daemon. */
        private record ActiveAttempt(Entry entry,
                                     IslandTickUnit.AttemptReceipt receipt) {}

        /**
         * A successor that is queued but cannot start yet. Unit completion commits it in the same cut as the island's
         * new tick; a fatal failure cancels it.
         */
        static final class PreparedArm {
            private static final PreparedArm NONE = new PreparedArm(null, null, null, null, null);

            private final TicketState state;
            private final TicketState.Ticket ticket;
            private final Entry entry;
            private final TicketState.Ticket expectedInFlight;
            /** The queued ticket that this one replaces. */
            private final TicketState.Ticket expectedQueued;

            private PreparedArm(TicketState state, TicketState.Ticket ticket, Entry entry,
                                TicketState.Ticket expectedInFlight,
                                TicketState.Ticket expectedQueued) {
                this.state = state;
                this.ticket = ticket;
                this.entry = entry;
                this.expectedInFlight = expectedInFlight;
                this.expectedQueued = expectedQueued;
            }

            void commit() {
                if (entry == null) return;
                synchronized (state) {
                    TicketState.Ticket current = state.current;
                    if (expectedInFlight != null
                            && (current != expectedInFlight || !state.inFlight)) {
                        // The attempt was replaced between prepare and commit.
                        entry.cancelPublication();
                        return;
                    }
                    if (expectedQueued != null
                            && (current != expectedQueued || !state.queued)) {
                        // The pulled retry was already used, replaced or cancelled.
                        entry.cancelPublication();
                        return;
                    }
                    // Never bring back an older deadline.
                    if (current != null && current.id() > ticket.id()) {
                        entry.cancelPublication();
                        return;
                    }
                    state.acceptArm(ticket);
                    entry.acceptPublication();
                }
            }

            Throwable cancel(Throwable primary) {
                if (entry == null) return primary;
                entry.cancelPublication();
                synchronized (state) {
                    // Also undoes acceptArm if commit failed after it.
                    state.cancelAcceptedArm(ticket);
                }
                return primary;
            }
        }

        private PreparedArm prepareArm(RegionizedServer rs, IslandRegistry.PIsland island,
                                       long deadlineNanos, long fireAtNanos,
                                       boolean replaceInFlight,
                                       TicketState.Ticket expectedInFlight) {
            if (!eligible(rs, island) || !ensureStarted() || !eligible(rs, island)) {
                cancel(island);
                return PreparedArm.NONE;
            }
            TicketState state = states.computeIfAbsent(island, ignored -> new TicketState());
            TicketState.Ticket ticket;
            synchronized (state) {
                if (expectedInFlight != null
                        && (state.current != expectedInFlight || !state.inFlight)) {
                    return PreparedArm.NONE;
                }
                ticket = state.prepareArm(island.pacingGen,
                        deadlineNanos, fireAtNanos, replaceInFlight);
                if (ticket == null) return PreparedArm.NONE;
            }
            Entry entry = new Entry(this, rs, island, state, ticket);
            try {
                // The daemon may see the entry at once, but it cannot begin before the caller commits.
                queue.add(entry);
                return new PreparedArm(state, ticket, entry, expectedInFlight, null);
            } catch (Throwable publicationFailure) {
                Throwable failure = RegionScheduler.publishFatalAndSelectWinner(rs,
                        publicationFailure);
                entry.cancelPublication();
                FailStops.<RuntimeException>rethrow(failure);
                return PreparedArm.NONE;
            }
        }

        private void arm(RegionizedServer rs, IslandRegistry.PIsland island,
                         long deadlineNanos, long fireAtNanos, boolean replaceInFlight) {
            PreparedArm prepared = null;
            try {
                prepared = prepareArm(rs, island, deadlineNanos, fireAtNanos, replaceInFlight, null);
                PreparedArm commit = prepared;
                if (!RegionScheduler.commitUnitSuccessIfCurrent(rs, commit::commit)) {
                    commit.cancel(null);
                    cancel(island);
                }
            } catch (Throwable armFailure) {
                Throwable failure = RegionScheduler.publishFatalAndSelectWinner(
                        rs, armFailure);
                if (prepared != null) failure = prepared.cancel(failure);
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        /** Main's seed; does nothing while a ticket or attempt already covers the current deadline. */
        void ensure(RegionizedServer rs, IslandRegistry.PIsland island) {
            if (!eligible(rs, island) || isCoherent(rs, island)) { // Main drives a pinned island
                cancel(island);
                return;
            }
            long now = System.nanoTime();
            long deadline = island.nextDeadlineNanos;
            long fireAt = deadline == 0 ? now : Math.max(now, deadline);
            arm(rs, island, deadline, fireAt, false);
        }

        PreparedArm prepareAfterUnit(RegionizedServer rs, IslandRegistry.PIsland island,
                                     long deadlineNanos) {
            if (!eligible(rs, island) || isCoherent(rs, island)) {
                cancel(island);
                return PreparedArm.NONE;
            }
            var server = RegionScheduler.getServer();
            if (manuallyDriven(server) || server != null && !server.tickRateManager().runsNormally()) {
                return prepareArm(rs, island, deadlineNanos, System.nanoTime() + CONTROL_RETRY_NANOS, true, null);
            }
            long fireAt = deadlineNanos == 0
                    ? System.nanoTime() : Math.max(System.nanoTime(), deadlineNanos);
            return prepareArm(rs, island, deadlineNanos, fireAt, true, null);
        }

        /** After a rate or sprint change: tickets of the older pacing generation become invalid at once. */
        void reseed(RegionizedServer rs, IslandRegistry.PIsland island) {
            if (!eligible(rs, island) || isCoherent(rs, island)) {
                cancel(island);
                return;
            }
            long now = System.nanoTime();
            long deadline = island.nextDeadlineNanos;
            arm(rs, island, deadline, deadline == 0 ? now : Math.max(now, deadline), true);
        }

        /** After a rebuild: drop dead islands, then seed the live ones. */
        void reconcile(RegionizedServer rs) {
            if (rs == null || !rs.asyncActive) {
                cancelLevel(rs);
                return;
            }
            Set<IslandRegistry.PIsland> live =
                    Collections.newSetFromMap(new IdentityHashMap<>());
            live.addAll(rs.islandRegistry.islands());
            states.forEach((island, state) -> {
                if (island.level == rs.level && !live.contains(island)) {
                    state.cancel();
                    states.remove(island, state);
                }
            });
            queue.removeIf(entry -> entry.rs == rs && !live.contains(entry.island));
            claimRetryWaiters.keySet().removeIf(
                    island -> island.level == rs.level && !live.contains(island));
            rebuildWaiters.keySet().removeIf(
                    island -> island.level == rs.level && !live.contains(island));
            for (IslandRegistry.PIsland island : live) ensure(rs, island);
        }

        private void cancelLevel(RegionizedServer rs) {
            if (rs == null) return;
            states.forEach((island, state) -> {
                if (island.level == rs.level) {
                    state.cancel();
                    states.remove(island, state);
                }
            });
            queue.removeIf(entry -> entry.rs == rs);
            claimRetryWaiters.values().removeIf(waiter -> waiter.rs() == rs);
            mainClockWaiters.values().removeIf(waiter -> waiter.rs() == rs);
            rebuildWaiters.values().removeIf(waiter -> waiter.rs() == rs);
        }

        private void cancel(IslandRegistry.PIsland island) {
            claimRetryWaiters.remove(island);
            mainClockWaiters.remove(island);
            rebuildWaiters.remove(island);
            TicketState state = states.remove(island);
            if (state != null) state.cancel();
        }

        private void cancelAll() {
            states.forEach((island, state) -> state.cancel());
            states.clear();
            queue.clear();
            claimRetryWaiters.clear();
            mainClockWaiters.clear();
            rebuildWaiters.clear();
            releasedClaims.clear();
        }

        private static boolean eligible(RegionizedServer rs, IslandRegistry.PIsland island) {
            return rs != null && island != null && rs.asyncActive && !island.retired
                    && RegionScheduler.acceptsUnitFor(rs)
                    && !FabroliaConfig.asyncFailClosedTripped
                    && island.level != null
                    && RegionScheduler.forLevel(island.level) == rs;
        }

        boolean ensureStarted() {
            boolean interrupted = false;
            try {
                synchronized (this) {
                    // Wait until shutdownNormally has joined the old daemon.
                    while (normalStopOwner != null) {
                        // The daemon cannot wait for its own join; the run loop handles the stop interrupt.
                        if (normalStopOwner == Thread.currentThread()) {
                            RegionScheduler.throwWorkerFailureIfAny();
                            return false;
                        }
                        try {
                            wait();
                        } catch (InterruptedException waitInterrupt) {
                            interrupted = true;
                        }
                    }
                    RegionScheduler.throwWorkerFailureIfAny();
                    if (thread == null) {
                        Thread t = new Thread(this, "Fabrolia-Rate-Pacer");
                        t.setDaemon(true);
                        t.setPriority(Thread.NORM_PRIORITY + 1);
                        // Main logs the selected failure itself.
                        t.setUncaughtExceptionHandler((owner, thrown) -> {
                            if (thrown == RegionScheduler.workerFailureOrNull()) return;
                            LOGGER.error("Uncaught in {}", owner.getName(), thrown);
                        });
                        thread = t;
                        try {
                            t.start();
                        } catch (Throwable startFailure) {
                            if (thread == t) thread = null;
                            notifyAll();
                            FailStops.<RuntimeException>rethrow(startFailure);
                        }
                    }
                    return true;
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        /** The marker is set before the interrupt, so that the loop can tell a normal stop from a foreign interrupt. */
        void shutdownNormally() {
            Thread owner;
            synchronized (this) {
                owner = thread;
                normalStopOwner = owner;
            }
            Throwable failure = null;
            try {
                cancelAll();
            } catch (Throwable cleanupFailure) {
                failure = cleanupFailure;
            }
            if (owner != null) {
                try {
                    owner.interrupt();
                } catch (Throwable interruptFailure) {
                    failure = FailStops.mergeFailure(failure, interruptFailure);
                }
            }
            boolean interrupted = false;
            if (owner == Thread.currentThread()) {
                failure = FailStops.mergeFailure(failure, new IllegalStateException(
                        "rate pacer cannot join itself during normal shutdown"));
            } else if (owner != null) {
                while (owner.isAlive()) {
                    try {
                        owner.join();
                    } catch (InterruptedException waitInterrupt) {
                        // Keep waiting for the daemon; Main's interrupt flag is restored below.
                        interrupted = true;
                    } catch (Throwable waitFailure) {
                        failure = FailStops.mergeFailure(failure, waitFailure);
                        LockSupport.parkNanos(20_000L);
                    }
                }
            }
            try {
                synchronized (this) {
                    if (thread == owner && (owner == null || !owner.isAlive())) {
                        thread = null;
                    }
                    if (normalStopOwner == owner) normalStopOwner = null;
                    notifyAll();
                }
            } catch (Throwable cleanupFailure) {
                failure = FailStops.mergeFailure(failure, cleanupFailure);
            }
            if (interrupted) Thread.currentThread().interrupt();
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        synchronized Thread ownerThreadForTest() {
            return thread;
        }

        @Override
        public void run() {
            Throwable failure = null;
            try {
                ArrayList<ActiveAttempt> activeAttempts =
                        new ArrayList<>();
                pacerLoop:
                while (true) {
                    RegionScheduler.throwWorkerFailureIfAny();
                    for (int i = 0; i < activeAttempts.size();) {
                        ActiveAttempt active = activeAttempts.get(i);
                        IslandTickUnit.AttemptReceipt completed = active.receipt();
                        if (!completed.isDone()) {
                            i++;
                            continue;
                        }
                        activeAttempts.remove(i);
                        try {
                            Entry entry = active.entry();
                            if (!RegionScheduler.runPacerBodyIfCurrent(entry.rs,
                                    () -> finishAttempt(entry, completed))) {
                                cancel(entry.island);
                            }
                        } catch (InterruptedException interrupted) {
                            throw interrupted;
                        } catch (Throwable entryFailure) {
                            failure = terminalizeEntryFailure(
                                    active.entry(), entryFailure);
                            break pacerLoop;
                        }
                    }

                    if (Thread.interrupted()) throw new InterruptedException();
                    pullReleasedClaimRetries();
                    Entry e = queue.poll();
                    if (e == null) {
                        // Anything that makes work due earlier unparks this thread; the cap keeps the failure check
                        // above running.
                        parkUntilDue();
                        continue;
                    }
                    try {
                        RegionScheduler.throwWorkerFailureIfAny();
                        if (!e.awaitAcceptedPublication()) continue;
                        if (!e.state.begin(e.ticket)) continue; // superseded queue entry
                        if (!RegionScheduler.runPacerBodyIfCurrent(
                                e.rs, () -> e.firedAttempt = fire(e))) {
                            cancel(e.island);
                            continue;
                        }
                        if (e.firedAttempt != null) {
                            activeAttempts.add(new ActiveAttempt(e, e.firedAttempt));
                            // Registered before the next isDone sweep, so a finish is either seen there or wakes us.
                            e.firedAttempt.wakeOnTerminal(this);
                        }
                    } catch (InterruptedException interrupted) {
                        throw interrupted;
                    } catch (Throwable entryFailure) {
                        failure = terminalizeEntryFailure(e, entryFailure);
                        break pacerLoop;
                    }
                }
            } catch (InterruptedException interrupted) {
                boolean expectedStop;
                synchronized (this) {
                    expectedStop = normalStopOwner == Thread.currentThread();
                }
                Throwable selected = RegionScheduler.workerFailureOrNull();
                if (selected != null) {
                    // stopPacerAfterFatal interrupts only to wake us; the failure is already selected.
                    failure = selected;
                } else if (!expectedStop) {
                    // A foreign interrupt is itself the fatal failure.
                    failure = RegionScheduler.publishFatalAndSelectWinner(interrupted);
                }
            } catch (Throwable escaped) {
                failure = RegionScheduler.publishFatalAndSelectWinner(escaped);
            } finally {
                if (failure != null) {
                    try {
                        cancelAll();
                    } catch (Throwable cleanupFailure) {
                        failure = RegionScheduler.publishFatalAndSelectWinner(
                                FailStops.mergeFailure(failure, cleanupFailure));
                    }
                }
                try {
                    synchronized (this) {
                        if (thread == Thread.currentThread()) thread = null;
                        // Wakes shutdownNormally and ensureStarted; the stop marker stays until the join returns.
                        notifyAll();
                    }
                } catch (Throwable cleanupFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailure(failure, cleanupFailure));
                }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        /**
         * Parks until the first ticket is due. Consumes a wake first, whose unpark may have been absorbed; a later one
         * leaves its permit for parkNanos.
         */
        void parkUntilDue() {
            Entry head = queue.peek();
            long waitNanos = CONTROL_RETRY_NANOS;
            if (head != null) {
                waitNanos = Math.min(waitNanos,
                        head.getDelay(TimeUnit.NANOSECONDS));
            }
            if (waitNanos <= 0L || signalled.getAndSet(false)) return;
            LockSupport.parkNanos(this, waitNanos);
        }

        private Throwable terminalizeEntryFailure(Entry entry, Throwable thrown) {
            // Select the failure before retiring the ticket, and never seed another tick after it.
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(
                    entry.rs, thrown);
            try {
                entry.state.finish(entry.ticket.id);
            } catch (Throwable cleanupFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(entry.rs,
                        FailStops.mergeFailure(failure, cleanupFailure));
            }
            return failure;
        }

        private IslandTickUnit.AttemptReceipt fire(Entry e) {
            if (!eligible(e.rs, e.island) || e.island.gen != e.islandGen) {
                cancel(e.island);
                return null;
            }
            if (e.ticket.pacingGen != e.island.pacingGen) {
                finishAndReseed(e, 0L);
                return null;
            }
            if (isCoherent(e.rs, e.island)) {
                finishTerminal(e); // coherent wall cadence is intentionally unchanged
                return null;
            }

            var server = RegionScheduler.getServer();
            if (manuallyDriven(server) || server != null && !server.tickRateManager().runsNormally()) {
                finishAndReseed(e, CONTROL_RETRY_NANOS);
                return null;
            }
            if (e.island.mainInterest()
                    || e.rs.mainClaimsFenceActive()
                    || e.island.unitInFlight()) {
                // The island is idle but wants Main: nobody else wakes an idle Main.
                if (e.island.mainServiceWanted() && !e.island.unitClaim.get()) {
                    RegionScheduler.requestMainSyncService();
                }
                TicketState.Ticket retry = finishAndReseed(e, CLAIM_RETRY_NANOS);
                long now = System.nanoTime();
                long lastPull = e.state.lastPullNanos;
                if (retry != null && e.island.unitClaim.get()
                        && (lastPull == Long.MIN_VALUE || now - lastPull >= CLAIM_RETRY_NANOS)) {
                    // Register, then re-read: Main clears the claim before it looks for waiters, so no release is
                    // missed.
                    ClaimWaiter waiter = new ClaimWaiter(e.rs, e.island, retry.id());
                    claimRetryWaiters.put(e.island, waiter);
                    if (!e.island.unitClaim.get()
                            && claimRetryWaiters.remove(e.island, waiter)) {
                        pullForward(waiter);
                    }
                }
                return null;
            }

            // A sprint chains its own units; this only starts it if none is queued.
            if (isSprinting(e.rs, e.island)) {
                return IslandTickUnit.submitUnit(e.rs, e.island);
            }
            long now = System.nanoTime();
            // Only before admission; accepted units are never delayed.
            long delay = RideConnectionWindow.remaining(e.island, now);
            if (delay > 0) {
                finishAndReseed(e, delay);
                return null;
            }
            long deadline = e.island.nextDeadlineNanos;
            if (deadline != 0 && deadline > now) {
                finishAndReseed(e, deadline - now);
                return null;
            }
            return IslandTickUnit.submitDeadlineUnit(e.rs, e.island, now, 0L);
        }

        private void finishAttempt(Entry e, IslandTickUnit.AttemptReceipt attempt) {
            Throwable failure = attempt.failureOrNull();
            if (failure != null) {
                // The failure was already selected as the fatal one when the attempt finished.
                Throwable primary = failure;
                try {
                    // A failed unit must never seed another attempt.
                    e.state.finish(e.ticket.id);
                } catch (Throwable cleanup) {
                    primary = RegionScheduler.publishFatalAndSelectWinner(e.rs,
                            FailStops.mergeFailure(primary, cleanup));
                }
                if (RegionScheduler.ownsRuntimeGeneration(e.rs)) {
                    stopPacerAfterFatal(e.rs, primary);
                    FailStops.<RuntimeException>rethrow(primary);
                } else {
                    cancel(e.island);
                }
                return;
            }
            if (!eligible(e.rs, e.island) || e.island.gen != e.islandGen) {
                // The island's generation was retired meanwhile; never touch the current one.
                cancel(e.island);
                return;
            }
            // A refused attempt still owns its ticket: its replacement and its end share one cut.
            if (attempt.outcome() == IslandTickUnit.AttemptOutcome.ADVANCED) {
                // The completed unit has already armed its successor.
                finishTerminal(e);
                return;
            }
            PreparedArm retry = null;
            try {
                long retryDelay = retryDelayNanos(attempt.outcome());
                retry = prepareRetryAfterAttempt(e, retryDelay);
                PreparedArm retryCommit = retry;
                boolean committed = RegionScheduler.commitUnitSuccessIfCurrent(e.rs, () -> {
                    retryCommit.commit();
                    // Does nothing if a successor has replaced this ticket.
                    e.state.finish(e.ticket.id);
                    e.island.chainedUnits++;
                });
                if (!committed) {
                    retry.cancel(null);
                    cancel(e.island);
                } else if (attempt.outcome() == IslandTickUnit.AttemptOutcome.HOLD
                        && retry.ticket != null && attempt.frontierHoldRebuild()
                                != IslandTickUnit.AttemptReceipt.NO_FRONTIER_HOLD) {
                    // Register, then compare: the rebuild raises its count before it looks for waiters, so none is
                    // missed.
                    ClaimWaiter waiter = new ClaimWaiter(e.rs, e.island, retry.ticket.id());
                    rebuildWaiters.put(e.island, waiter);
                    if (e.rs.topologyRebuilds != attempt.frontierHoldRebuild()
                            && rebuildWaiters.remove(e.island, waiter)) {
                        pullForward(waiter);
                    }
                }
            } catch (Throwable completionFailure) {
                Throwable primary = RegionScheduler.publishFatalAndSelectWinner(
                        e.rs, completionFailure);
                if (retry != null) primary = retry.cancel(primary);
                if (RegionScheduler.ownsRuntimeGeneration(e.rs)) {
                    stopPacerAfterFatal(e.rs, primary);
                    FailStops.<RuntimeException>rethrow(primary);
                } else {
                    cancel(e.island);
                }
            }
        }

        /** Drops every ticket after a fatal failure and wakes the daemon, so that it starts nothing more. */
        private void stopPacerAfterFatal(RegionizedServer expected, Throwable primary) {
            Throwable failure = primary;
            try {
                cancelAll();
            } catch (Throwable cleanupFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(expected,
                        FailStops.mergeFailure(failure, cleanupFailure));
            }
            Thread owner = thread;
            if (owner != null) {
                try {
                    owner.interrupt();
                } catch (Throwable cleanupFailure) {
                    RegionScheduler.publishFatalAndSelectWinner(expected,
                            FailStops.mergeFailure(failure, cleanupFailure));
                }
            }
        }

        /** @return the committed retry ticket, or null when none was armed. */
        private TicketState.Ticket finishAndReseed(Entry e, long delayNanos) {
            PreparedArm retry = null;
            try {
                retry = prepareRetryAfterAttempt(e, delayNanos);
                PreparedArm retryCommit = retry;
                boolean committed = RegionScheduler.commitUnitSuccessIfCurrent(e.rs, () -> {
                    retryCommit.commit();
                    e.state.finish(e.ticket.id);
                });
                if (!committed) {
                    retry.cancel(null);
                    cancel(e.island);
                    return null;
                }
                return retry.ticket;
            } catch (Throwable completionFailure) {
                Throwable primary = RegionScheduler.publishFatalAndSelectWinner(
                        e.rs, completionFailure);
                if (retry != null) primary = retry.cancel(primary);
                FailStops.<RuntimeException>rethrow(primary);
                return null;
            }
        }

        /** Pulls the retry of every released island forward, unless it was already used or replaced. */
        private void pullReleasedClaimRetries() throws InterruptedException {
            ClaimWaiter released;
            while ((released = releasedClaims.poll()) != null) {
                ClaimWaiter waiter = released;
                RegionScheduler.runPacerBodyIfCurrent(waiter.rs(), () -> pullForward(waiter));
            }
        }

        private void pullForward(ClaimWaiter waiter) {
            RegionizedServer rs = waiter.rs();
            IslandRegistry.PIsland island = waiter.island();
            if (!eligible(rs, island) || isCoherent(rs, island)) return;
            TicketState state = states.get(island);
            if (state == null) return;
            long now = System.nanoTime();
            TicketState.Ticket superseded;
            TicketState.Ticket ticket;
            synchronized (state) {
                superseded = state.current;
                ticket = state.prepareEarlier(waiter.ticketId(), island.pacingGen, now);
            }
            if (ticket == null) return;
            state.lastPullNanos = now;
            replaceQueued(rs, island, state, superseded, ticket);
        }

        private void replaceQueued(RegionizedServer rs, IslandRegistry.PIsland island, TicketState state,
                                   TicketState.Ticket superseded, TicketState.Ticket ticket) {
            Entry entry = new Entry(this, rs, island, state, ticket);
            PreparedArm prepared = null;
            try {
                queue.add(entry);
                prepared = new PreparedArm(state, ticket, entry, null, superseded);
                PreparedArm commit = prepared;
                if (!RegionScheduler.commitUnitSuccessIfCurrent(rs, commit::commit)) {
                    commit.cancel(null);
                    cancel(island);
                }
            } catch (Throwable armFailure) {
                Throwable failure = RegionScheduler.publishFatalAndSelectWinner(rs, armFailure);
                failure = prepared != null ? prepared.cancel(failure) : failure;
                if (prepared == null) entry.cancelPublication();
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        private PreparedArm prepareRetryAfterAttempt(Entry e, long delayNanos) {
            if (!eligible(e.rs, e.island) || isCoherent(e.rs, e.island)) return PreparedArm.NONE;
            long deadline = e.island.nextDeadlineNanos;
            long fireAt = delayNanos > 0
                    ? System.nanoTime() + delayNanos
                    : (deadline == 0 ? System.nanoTime()
                            : Math.max(System.nanoTime(), deadline));
            return prepareArm(e.rs, e.island, deadline, fireAt, true, e.ticket);
        }

        private void finishTerminal(Entry e) {
            if (!RegionScheduler.commitUnitSuccessIfCurrent(
                    e.rs, () -> e.state.finish(e.ticket.id))) {
                cancel(e.island);
            }
        }

        // ---- Write landing: called only by the order-ID pacer mixin.

        public static boolean landingActive() {
            return LandingGate.active() != null;
        }

        /**
         * The last part of {@link #fire} with the landing gate: a unit at or beyond the ceiling waits for Main's write,
         * a unit below a landing boundary starts now and keeps its deadline.
         */
        public static IslandTickUnit.AttemptReceipt landingFire(Object entry) {
            Entry e = (Entry) entry;
            return e.pacer.fireLanding(e);
        }

        private IslandTickUnit.AttemptReceipt fireLanding(Entry e) {
            LandingGate gate = LandingGate.active();
            long now = System.nanoTime();
            // No unit may run a tick that Main has not published. Register, then re-check: no publish is missed.
            boolean ordinary = pacedNormally(e.rs, e.island);
            if (MainClock.ENABLED && ordinary) {
                if (MainClock.restarts(e.rs, e.island, now)) {
                    finishAndReseed(e, MainClock.RETRY_NANOS);
                    return null;
                }
                long wait = MainClock.gate(e.island, now);
                if (wait > 0) {
                    TicketState.Ticket retry = finishAndReseed(e, wait);
                    if (retry != null) {
                        ClaimWaiter waiter = new ClaimWaiter(e.rs, e.island, retry.id());
                        mainClockWaiters.put(e.island, waiter);
                        if (MainClock.open(e.island) && mainClockWaiters.remove(e.island, waiter)) {
                            pullForward(waiter);
                        }
                    }
                    return null;
                }
            }
            long deadline = e.island.nextDeadlineNanos;
            long decision = gate == null ? (deadline != 0 && deadline > now ? LandingGate.NOT_DUE : 0L)
                    : gate.admit(OrderIds.landing(e.island), MainClock.paces(e.rs, e.island)
                                    ? e.island.logicalTick + 1 : LandingGate.OWN_PACE,
                            deadline, now, OrderIds.detectorTick(e.island.level));
            if (decision > 0) {
                finishAndReseed(e, decision);
                return null;
            }
            if (decision == LandingGate.NOT_DUE) {
                finishAndReseed(e, deadline - now);
                return null;
            }
            return IslandTickUnit.submitDeadlineUnit(e.rs, e.island, now, -decision);
        }

        /** Once per daemon pass: while a landing pulls, every ticket below its boundary fires now. */
        public void landingPass() throws InterruptedException {
            LandingGate gate = LandingGate.active();
            long boundary = gate == null ? 0L : gate.pullBoundary();
            if (boundary == 0) return;
            for (var each : states.entrySet()) {
                IslandRegistry.PIsland island = each.getKey();
                TicketState state = each.getValue();
                RegionizedServer rs = island.level == null ? null : RegionScheduler.forLevel(island.level);
                if (rs == null) continue;
                RegionScheduler.runPacerBodyIfCurrent(rs, () -> pullQueued(rs, island, state, boundary));
            }
        }

        private void pullQueued(RegionizedServer rs, IslandRegistry.PIsland island, TicketState state,
                                long boundary) {
            if (!eligible(rs, island) || isCoherent(rs, island)) return;
            TicketState.Ticket superseded;
            TicketState.Ticket ticket;
            synchronized (state) {
                superseded = state.current;
                ticket = state.prepareLandingPull(island.pacingGen, System.nanoTime(), boundary);
            }
            if (ticket == null) return;
            replaceQueued(rs, island, state, superseded, ticket);
        }
    }

    /** True if the island runs at its own deadlines (not coherent, not sprinting). */
    static boolean pacedNormally(RegionizedServer rs, IslandRegistry.PIsland island) {
        return Pacer.eligible(rs, island) && !isCoherent(rs, island) && !isSprinting(rs, island);
    }

    public static void ensurePaced(RegionizedServer rs, IslandRegistry.PIsland island) {
        PACER.ensure(rs, island);
    }

    /** Prepares, but does not yet accept, the ticket after this unit. */
    static Pacer.PreparedArm prepareArmAfterUnit(RegionizedServer rs,
                                                 IslandRegistry.PIsland island,
                                                 long deadlineNanos) {
        return PACER.prepareAfterUnit(rs, island, deadlineNanos);
    }

    /** After a rebuild or toggle, once its claims are released. */
    static void onTopologyCommitted(RegionizedServer rs) {
        PACER.reconcile(rs);
        PACER.rebuildCommitted(rs);
    }


    /**
     * A rate command replaces every rate session that touches the island. The rule "lower rate wins" is only for
     * sessions that meet through a merge. @return the replaced session ids
     */
    public static long[] replaceRateSessions(RegionizedServer rs, IslandRegistry.PIsland island) {
        ArrayList<Long> removed = new ArrayList<>(2);
        rs.temporalSessions.removeIf(s -> {
            if (s.rateNanos > 0 && s.sprintRemaining.get() == 0 && intersects(s.cells, island.cells)) {
                removed.add(s.id);
                return true;
            }
            return false;
        });
        long[] out = new long[removed.size()];
        for (int i = 0; i < out.length; i++) out[i] = removed.get(i);
        return out;
    }

    public static Session addCoherentSession(RegionizedServer rs, IslandRegistry.PIsland island,
                                             String label) {
        Session s = new Session(label);
        s.coherent = true;
        s.cells.addAll(island.cells);
        rs.temporalSessions.add(s);
        island.pacingGen++;
        PACER.reseed(rs, island);
        return s;
    }

    public static boolean isCoherent(RegionizedServer rs, IslandRegistry.PIsland island) {
        List<Session> sessions = rs.temporalSessions;
        if (sessions.isEmpty()) return false;
        LongOpenHashSet cells = island.cells;
        for (Session s : sessions) {
            if (s.coherent && intersects(s.cells, cells)) return true;
        }
        return false;
    }

    public static Session addRateSession(RegionizedServer rs, IslandRegistry.PIsland island,
                                         double tps, String label) {
        Session s = new Session(label);
        s.rateNanos = (long) (1_000_000_000.0 / Math.max(0.01, tps));
        s.cells.addAll(island.cells);
        rs.temporalSessions.add(s);
        island.pacingGen++;
        PACER.reseed(rs, island);
        return s;
    }

    public static Session addSprintSession(RegionizedServer rs, IslandRegistry.PIsland island,
                                           long ticks, String label) {
        // A new sprint replaces the island's earlier one; finished sprints of the whole level go too.
        rs.temporalSessions.removeIf(s2 -> finishedSprint(s2)
                || s2.sprintRemaining.get() > 0 && s2.rateNanos == 0
                && intersects(s2.cells, island.cells));
        Session s = new Session(label);
        s.sprintRemaining.set(Math.max(0, ticks));
        s.cells.addAll(island.cells);
        rs.temporalSessions.add(s);
        island.pacingGen++;
        PACER.reseed(rs, island);
        return s;
    }

    /** A used-up sprint without rate or pin; it no longer affects any island. */
    private static boolean finishedSprint(Session s) {
        return !s.coherent && s.rateNanos == 0 && s.sprintRemaining.get() <= 0;
    }

    /** Rate and sprint commands answer once a unit of the island has seen the new pacing generation. */
    private static final ArrayList<Object[]> PENDING_ACKS = new ArrayList<>();

    public static void awaitCommit(RegionizedServer rs, IslandRegistry.PIsland island,
                                   CommandSourceStack src, String what) {
        // Only a player still reads it. Over RCON the text would land in the answer to another command.
        var reader = src.getPlayer() != null ? src : src.withSource(src.getServer());
        synchronized (PENDING_ACKS) {
            PENDING_ACKS.add(new Object[]{rs, island, island.pacingGen, 0L, reader, what});
        }
    }

    /** Called once per main tick (overworld drive). */
    public static void tickAcks() {
        synchronized (PENDING_ACKS) {
            if (PENDING_ACKS.isEmpty()) return;
            var it = PENDING_ACKS.iterator();
            while (it.hasNext()) {
                Object[] a = it.next();
                var island = (IslandRegistry.PIsland) a[1];
                long gen = (Long) a[2];
                long age = (Long) a[3] + 1;
                a[3] = age;
                var src = (CommandSourceStack) a[4];
                if (island.retired) {
                    // The island object was replaced; remap has re-attached the session.
                    src.sendSystemMessage(Component.literal(
                            a[5] + ": island identity changed (merge/split) — session remapped by lineage"));
                    it.remove();
                } else if (island.appliedPacingGen >= gen) {
                    src.sendSystemMessage(Component.literal(
                            a[5] + " committed at unit boundary (pacingGen " + gen
                            + ", L=" + island.logicalTick + ")"));
                    it.remove();
                } else if (age > 100) {
                    src.sendSystemMessage(Component.literal(
                            "WARN " + a[5] + " NOT committed after 100 main ticks — island #"
                            + island.id + " units are not completing (pacingGen " + island.pacingGen
                            + " applied " + island.appliedPacingGen + "); check /fabrolia regions list"));
                    it.remove();
                }
            }
        }
    }

    /** Vanilla's /tick rate applies to every island and clears rate overrides. Sprints and pins stay. */
    public static void setGlobalRate(float tps) {
        globalIslandTargetNanos = (long) (1_000_000_000.0 / Math.max(0.01, tps));
        for (RegionizedServer rs : RegionScheduler.allLevels()) {
            rs.temporalSessions.removeIf(s -> !s.coherent && s.sprintRemaining.get() <= 0);
            for (IslandRegistry.PIsland p : rs.islandRegistry.islands()) {
                p.pacingGen++;
                PACER.reseed(rs, p);
            }
        }
        LOGGER.info("[temporal] global island target rate set to {} tps", tps);
    }

    /** Nanos per tick of this island: its lowest rate override, else the global rate. */
    public static long effectiveTargetNanos(RegionizedServer rs, IslandRegistry.PIsland island) {
        long best = 0;
        List<Session> sessions = rs.temporalSessions;
        if (!sessions.isEmpty()) {
            LongOpenHashSet cells = island.cells;
            for (Session s : sessions) {
                // A pinned island always runs at the wall rate.
                if (s.coherent && intersects(s.cells, cells)) {
                    return 50_000_000L;
                }
                if (s.rateNanos > best && intersects(s.cells, cells)) best = s.rateNanos;
            }
        }
        return best != 0 ? best : globalIslandTargetNanos;
    }

    public static boolean isSprinting(RegionizedServer rs, IslandRegistry.PIsland island) {
        List<Session> sessions = rs.temporalSessions;
        if (sessions.isEmpty()) return false;
        LongOpenHashSet cells = island.cells;
        boolean sprinting = false;
        for (Session s : sessions) {
            if (s.coherent && intersects(s.cells, cells)) return false;
            if (!sprinting && s.sprintRemaining.get() > 0 && intersects(s.cells, cells)) sprinting = true;
        }
        return sprinting;
    }

    /** The part of a unit's completion that can fail, done before the unit publishes anything. */
    static UnitCompletionDecision prepareUnitCompletion(RegionizedServer rs,
                                                        IslandRegistry.PIsland island,
                                                        long completingLogicalTick) {
        List<Session> sessions = rs.temporalSessions;
        if (sessions.isEmpty()) {
            return UnitCompletionDecision.NONE;
        }
        ArrayList<Session> decrements = null;
        boolean chain = false;
        for (Session s : sessions) {
            if (s.coherent && intersects(s.cells, island.cells)) {
                // A pinned island behind the wall clock runs on until it has caught up.
                if (completingLogicalTick < IslandClock.wallTime(island.level)) chain = true;
                continue;
            }
            long rem = s.sprintRemaining.get();
            if (rem > 0 && intersects(s.cells, island.cells)) {
                if (decrements == null) decrements = new ArrayList<>(2);
                decrements.add(s);
                if (rem > 1) chain = true;
            }
        }
        // While Main starts every tick itself, islands never chain.
        if (chain && manuallyDriven(RegionScheduler.getServer())) chain = false;
        Session[] decrementArray = decrements == null
                ? UnitCompletionDecision.NO_SESSIONS
                : decrements.toArray(Session[]::new);
        return new UnitCompletionDecision(decrementArray, chain);
    }

    /**
     * Counts the sprints down. Used-up sessions are removed later on Main, so that nothing here can fail a completed
     * unit.
     */
    record UnitCompletionDecision(Session[] decrements, boolean chain) {
        private static final Session[] NO_SESSIONS = new Session[0];
        private static final UnitCompletionDecision NONE = new UnitCompletionDecision(NO_SESSIONS, false);

        void commit() {
            for (Session session : decrements) {
                long remaining;
                do {
                    remaining = session.sprintRemaining.get();
                    if (remaining <= 0) break;
                } while (!session.sprintRemaining.compareAndSet(remaining, remaining - 1));
            }
        }
    }

    /** After a rebuild: expands every session to the whole island it touches and drops finished sprints. */
    public static void remap(RegionizedServer rs) {
        List<Session> sessions = rs.temporalSessions;
        if (sessions.isEmpty()) {
            return;
        }
        sessions.removeIf(TemporalControl::finishedSprint);
        for (Session s : sessions) {
            LongOpenHashSet expanded = null;
            for (IslandRegistry.PIsland p : rs.islandRegistry.islands()) {
                if (intersects(s.cells, p.cells)) {
                    if (expanded == null) {
                        expanded = new LongOpenHashSet(s.cells);
                    }
                    expanded.addAll(p.cells);
                }
            }
            if (expanded != null) {
                s.cells = expanded; // copy-and-swap: readers see old OR new, never mid-rehash
            }
        }
    }

    public static boolean intersects(LongOpenHashSet a, LongOpenHashSet b) {
        LongOpenHashSet small = a.size() <= b.size() ? a : b;
        LongOpenHashSet big = small == a ? b : a;
        var it = small.iterator();
        while (it.hasNext()) {
            if (big.contains(it.nextLong())) {
                return true;
            }
        }
        return false;
    }
}

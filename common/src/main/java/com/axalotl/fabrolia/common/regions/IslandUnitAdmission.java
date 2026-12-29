package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/** Admission policy for queued island-unit work and bounded entity-unload retry fairness. */
public final class IslandUnitAdmission {

    private static final long ENTITY_UNLOAD_STARVATION_NANOS = 1_000_000_000L;
    private static final long ENTITY_UNLOAD_RETRY_COOLDOWN_NANOS = 1_000_000_000L;
    private static final int ENTITY_UNLOAD_FORCED_PER_PASS = 8;

    /** Active {@code processChunkUnload} call; scoped per thread so the lease cannot leak across managers or chunks. */
    private static final ThreadLocal<EntityUnloadAttempt> ENTITY_UNLOAD_ATTEMPT =
            new ThreadLocal<>();
    private static final ThreadLocal<Object> ENTITY_FULL_SAVE = new ThreadLocal<>();

    private IslandUnitAdmission() {}

    static boolean isFresh(long submittedAtLogicalTick, long currentLogicalTick) {
        return submittedAtLogicalTick == currentLogicalTick;
    }

    static boolean isDeadlineDue(long deadlineNanos, long nowNanos, long slackNanos) {
        return deadlineNanos == 0 || deadlineNanos <= nowNanos + slackNanos;
    }

    static boolean isSameDeadline(long submittedDeadlineNanos, long currentDeadlineNanos) {
        return submittedDeadlineNanos == currentDeadlineNanos;
    }

    /** Opportunistic main-side saves yield to an already queued unit. */
    public static boolean opportunisticSaveMayClaim(boolean unitQueued) {
        return !unitQueued;
    }

    /** Starts a scoped entity-unload attempt; caller must close it in {@code finally}. */
    public static EntityUnloadAttempt beginEntityUnloadAttempt(
            Object manager, long chunkPos, boolean forceQueuedClaim) {
        EntityUnloadAttempt attempt = new EntityUnloadAttempt(
                manager, chunkPos, forceQueuedClaim, ENTITY_UNLOAD_ATTEMPT.get());
        ENTITY_UNLOAD_ATTEMPT.set(attempt);
        return attempt;
    }

    /** Allows only the selected aged unload retry to contend with a queued unit for {@code unitClaim}. */
    public static boolean entityUnloadSaveMayClaim(
            Object manager, long chunkPos, boolean unitQueued) {
        if (!unitQueued) return true;
        EntityUnloadAttempt attempt = ENTITY_UNLOAD_ATTEMPT.get();
        return attempt != null
                && attempt.manager == manager
                && attempt.chunkPos == chunkPos
                && attempt.forceQueuedClaim;
    }

    /**
     * Runs {@code save} under {@code owner}'s claim, or yields. The claim is registered as Main's own: unload
     * listeners run inside, and a fence or claim that one of them takes must not wait for Main.
     */
    public static boolean saveUnderMainClaim(Object manager, long chunkPos, IslandRegistry.PIsland owner,
                                             BooleanSupplier save) {
        // Queued units are checked on both sides of the claim.
        if (!entityUnloadSaveMayClaim(manager, chunkPos, owner.submitQueued.get())
                || !IslandCommands.tryMainClaim(owner, "entitySave")) {
            noteEntityUnloadOwnershipYield(manager, chunkPos);
            return false;
        }
        boolean saved = false;
        Throwable failure = null;
        try {
            // Unlike an ordinary Main claim, an optional save must still yield to an incoming transfer.
            boolean transferPending;
            synchronized (owner.unitAdmissionLock) {
                transferPending = NetherPortalTransfers.blocksAutonomousUnit(owner);
            }
            if (!transferPending && entityUnloadSaveMayClaim(manager, chunkPos, owner.submitQueued.get())) {
                saved = save.getAsBoolean();
            } else {
                noteEntityUnloadOwnershipYield(manager, chunkPos);
            }
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        try {
            IslandCommands.mainRelease(owner);
        } catch (Throwable cleanup) {
            failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        if (failure != null) IslandCommands.publishAndPropagate(failure);
        return saved;
    }

    static boolean isEntityUnloadAttempt(Object manager, long chunkPos) {
        EntityUnloadAttempt attempt = ENTITY_UNLOAD_ATTEMPT.get();
        return attempt != null && attempt.manager == manager && attempt.chunkPos == chunkPos;
    }

    public static void runFullEntitySave(Object manager, Runnable body) {
        Object previous = ENTITY_FULL_SAVE.get();
        ENTITY_FULL_SAVE.set(manager);
        try {
            body.run();
        } finally {
            if (previous == null) ENTITY_FULL_SAVE.remove();
            else ENTITY_FULL_SAVE.set(previous);
        }
    }

    static boolean isFullEntitySave(Object manager) {
        return ENTITY_FULL_SAVE.get() == manager;
    }

    public static void noteEntityUnloadOwnershipYield(Object manager, long chunkPos) {
        EntityUnloadAttempt attempt = ENTITY_UNLOAD_ATTEMPT.get();
        if (attempt != null
                && attempt.manager == manager
                && attempt.chunkPos == chunkPos) {
            attempt.ownershipYielded = true;
        }
    }

    public static boolean entityUnloadOwnershipYielded(EntityUnloadAttempt attempt) {
        return attempt.ownershipYielded;
    }

    public static void endEntityUnloadAttempt(EntityUnloadAttempt attempt) {
        if (attempt.previous == null) {
            ENTITY_UNLOAD_ATTEMPT.remove();
        } else {
            ENTITY_UNLOAD_ATTEMPT.set(attempt.previous);
        }
    }

    public static final class EntityUnloadAttempt {
        private final Object manager;
        private final long chunkPos;
        private final boolean forceQueuedClaim;
        private final EntityUnloadAttempt previous;
        private boolean ownershipYielded;

        private EntityUnloadAttempt(Object manager, long chunkPos,
                                    boolean forceQueuedClaim,
                                    EntityUnloadAttempt previous) {
            this.manager = manager;
            this.chunkPos = chunkPos;
            this.forceQueuedClaim = forceQueuedClaim;
            this.previous = previous;
        }
    }

    /** Per-manager bounded fairness for deferred entity-unload retries; only ownership yields age. A forced attempt
     *  cools down even when it loses the claim, so busy chunks cannot use up every pass's quota. */
    public static final class EntityUnloadRetryFairness {
        private final Long2LongOpenHashMap eligibleAtNanos =
                new Long2LongOpenHashMap();
        private final long starvationNanos;
        private final long retryCooldownNanos;
        private final int forcedPerPass;
        private int forcedThisPass;

        public EntityUnloadRetryFairness() {
            this(ENTITY_UNLOAD_STARVATION_NANOS,
                    ENTITY_UNLOAD_RETRY_COOLDOWN_NANOS,
                    ENTITY_UNLOAD_FORCED_PER_PASS);
        }

        EntityUnloadRetryFairness(long starvationNanos,
                                  long retryCooldownNanos,
                                  int forcedPerPass) {
            if (starvationNanos < 0 || retryCooldownNanos < 0 || forcedPerPass <= 0) {
                throw new IllegalArgumentException("invalid entity-unload fairness policy");
            }
            this.starvationNanos = starvationNanos;
            this.retryCooldownNanos = retryCooldownNanos;
            this.forcedPerPass = forcedPerPass;
        }

        public synchronized void beginPass() {
            forcedThisPass = 0;
        }

        /** Reserves one queued-claim contention slot and cools the chunk down. */
        public synchronized boolean tryGrant(long chunkPos, long nowNanos) {
            if (forcedThisPass >= forcedPerPass
                    || !eligibleAtNanos.containsKey(chunkPos)) {
                return false;
            }
            long eligibleAt = eligibleAtNanos.get(chunkPos);
            if (nowNanos - eligibleAt < 0) {
                return false;
            }
            forcedThisPass++;
            eligibleAtNanos.put(chunkPos, nowNanos + retryCooldownNanos);
            return true;
        }

        /** Any result of the vanilla body, true or false, clears the starvation state. */
        public synchronized void recordResult(
                long chunkPos, boolean ownershipYielded, long nowNanos) {
            if (!ownershipYielded) {
                eligibleAtNanos.remove(chunkPos);
                return;
            }
            if (!eligibleAtNanos.containsKey(chunkPos)) {
                eligibleAtNanos.put(chunkPos, nowNanos + starvationNanos);
            }
        }

        public synchronized void forget(long chunkPos) {
            eligibleAtNanos.remove(chunkPos);
        }

        synchronized int trackedCount() {
            return eligibleAtNanos.size();
        }
    }

    /** Diagnostic age tracker for pending entity-unload retries; caller serializes passes. A key that a pass did not
     *  reach (C2ME's pop loop is bounded) keeps its age while it is still queued. */
    public static final class EntityUnloadRetryAges {
        private Long2LongOpenHashMap since = new Long2LongOpenHashMap();
        private Long2LongOpenHashMap next = new Long2LongOpenHashMap();
        private long oldestChunk;
        private long oldestSinceNanos;
        private boolean any;

        public void beginPass() {
            next.clear();
        }

        public void retried(long chunkPos, long nowNanos) {
            next.put(chunkPos, since.containsKey(chunkPos) ? since.get(chunkPos) : nowNanos);
        }

        public void endPass(LongPredicate stillQueued) {
            var carried = since.long2LongEntrySet().fastIterator();
            while (carried.hasNext()) {
                var entry = carried.next();
                long chunkPos = entry.getLongKey();
                if (!next.containsKey(chunkPos) && stillQueued.test(chunkPos)) {
                    next.put(chunkPos, entry.getLongValue());
                }
            }
            any = false;
            var pending = next.long2LongEntrySet().fastIterator();
            while (pending.hasNext()) {
                var entry = pending.next();
                if (!any || entry.getLongValue() - oldestSinceNanos < 0) {
                    oldestSinceNanos = entry.getLongValue();
                    oldestChunk = entry.getLongKey();
                    any = true;
                }
            }
            Long2LongOpenHashMap previous = since;
            since = next;
            next = previous;
            next.clear();
        }

        /** Nanoseconds the oldest pending retry has been failing; 0 when none. */
        public long oldestAgeNanos(long nowNanos) {
            return any ? nowNanos - oldestSinceNanos : 0L;
        }

        public long oldestChunk() {
            return oldestChunk;
        }

        public int pending() {
            return since.size();
        }
    }
}

package com.axalotl.fabrolia.common.regions;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Full-chunk delivery state machine per (player, chunk):
 * {@code TRACKED -> REQUESTED -> READY -> RESERVED -> ADMITTED -> ENQUEUED -> ACKNOWLEDGED}
 * (terminal: {@code CANCELLED} / {@code REPLACED}).
 * Vanilla/VMP decide desired visibility; mutable chunk data is captured only by its owner
 * (island unit seal at unit end, or Main inline for global-domain chunks). The sender never
 * waits for an island claim: after {@link #ESCALATE_AFTER} fence failures (or under {@code /tick freeze})
 * Main builds only if {@code tryMainClaim} succeeds immediately, else re-leases.
 * Batches are transactional (reserve -> offer closed receipt -> generation-fenced admit -> EventLoop
 * Start/full/Finished -> Main commit); ACKs consume an explicit FIFO batch queue with no auto-reset.
 */
public final class ChunkDelivery {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Delivery");

    /** Fence failures before escalating to a fenced main build. */
    static final int ESCALATE_AFTER = 3;
    /** Lease age before escalating past an idle/retired owner mailbox (~20 unit completions). */
    static final long REQUESTED_TIMEOUT_NANOS = 1_000_000_000L;
    /** Max chunks sealed per island unit (claim-tail bound; FIFO gives fairness). */
    static final int SEALS_PER_UNIT = 32;
    /** Snapshot cache byte budget (payload estimate) — evict-at-zero-refs. */
    static final long CACHE_BYTE_BUDGET = 96L * 1024 * 1024;

    public enum St {
        TRACKED,            // desired; no build lease yet
        REQUESTED,          // leased to an owner mailbox (or main inline)
        READY,              // sealed packet available (shared cache entry)
        RESERVED,           // selected into an in-flight batch transaction
        ADMITTED,           // ordered receipt committed; real send still pending
        ENQUEUED,           // full listener send returned
        ACKNOWLEDGED,       // client acked the containing batch (terminal)
        CANCELLED,          // untracked / disconnected (terminal)
        REPLACED            // superseded by a newer record (terminal)
    }

    public static final class Rec {
        final long chunkKey;
        final long connGen;
        final long trackingGen;
        final PlayerState owner;
        volatile St st = St.TRACKED;
        volatile Entry entry;          // sealed shared snapshot (READY..ENQUEUED)
        volatile int fenceFails;
        volatile long stateNanos = System.nanoTime();
        /** Sampled before leasing; only a newer entry can answer this request. */
        volatile long leaseNanos;
        /**
         * Leaf lifecycle/publication gate serializing full-packet admission and terminal retirement.
         * May nest only the chunk fence's zero-time generation try-reservation; never held across
         * world work, Connection.send, mod callbacks, or network backpressure.
         */
        final Object transportRetireGate = new Object();
        /** Guarded by {@link #transportRetireGate}. */
        boolean clientMayHaveChunk;

        private static final VarHandle ST;
        static {
            try {
                ST = MethodHandles.lookup().findVarHandle(Rec.class, "st", St.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        Rec(PlayerState ps, long chunkKey, long trackingGen) {
            this.owner = ps;
            this.chunkKey = chunkKey;
            this.connGen = ps.connGen;
            this.trackingGen = trackingGen;
            // Count before publication, including before retiring a replaced record.
            ps.awaitingAdmission.incrementAndGet();
        }

        /**
         * CAS state edge; the winning thread owns that edge's ref cleanup.
         * Strong Entry refs per state: TRACKED/REQUESTED 0; READY 1; RESERVED/ADMITTED/ENQUEUED 2
         * until EventLoop batch succeeds, then 1 until ACK; terminal 0.
         * Publishers to READY write {@code entry} before CAS and undo on failure.
         */
        boolean cas(St from, St next) {
            if (ST.compareAndSet(this, from, next)) {
                // No edge crosses back over ADMITTED (RESERVED -> READY stays below it).
                if (from.ordinal() < St.ADMITTED.ordinal() && next.ordinal() >= St.ADMITTED.ordinal()) {
                    owner.awaitingAdmission.decrementAndGet();
                }
                stateNanos = System.nanoTime();
                return true;
            }
            return false;
        }

        boolean isTerminal() {
            St s = st;
            return s == St.CANCELLED || s == St.REPLACED || s == St.ACKNOWLEDGED;
        }

        /** Atomic READY->RESERVED capturing the payload with its own strong cache ref. */
        Reservation tryReserve() {
            if (!cas(St.READY, St.RESERVED)) {
                return null;
            }
            Entry e = entry;
            if (e == null) {
                IllegalStateException failure = new IllegalStateException(
                        "RESERVED chunk-delivery record has no payload: player="
                                + owner.player.getUUID() + " chunk=["
                                + ChunkPos.getX(chunkKey) + "," + ChunkPos.getZ(chunkKey)
                                + "] connGen=" + connGen + " trackingGen=" + trackingGen);
                Throwable winner = publishFatalPreserving(failure);
                cas(St.RESERVED, St.CANCELLED);
                FailStops.<RuntimeException>rethrow(winner);
                return null;
            }
            e.refs.incrementAndGet();
            return new Reservation(this, e);
        }

        /** Vanilla builds and sends this chunk next on Main under the owner's claim ({@link VanillaChunkSends}). */
        boolean beginVanillaSend() {
            synchronized (transportRetireGate) {
                if (!cas(St.TRACKED, St.ENQUEUED)) return false;
                clientMayHaveChunk = true;
                return true;
            }
        }
    }

    /**
     * Thread-safe retirement: CAS to terminal state and release the prior state's ref (for RESERVED,
     * the in-flight sender owns cleanup via {@link Reservation#abandonCancelled}).
     * Returns whether a full-packet send was already admitted (the drop/Forget decision).
     */
    static boolean retire(Rec r, St terminal) {
        synchronized (r.transportRetireGate) {
            boolean clientMayHaveChunk = r.clientMayHaveChunk;
            for (;;) {
                St s = r.st;
                if (s == St.CANCELLED || s == St.REPLACED || s == St.ACKNOWLEDGED) {
                    return clientMayHaveChunk;
                }
                if (r.cas(s, terminal)) {
                    if (s == St.READY || s == St.ADMITTED || s == St.ENQUEUED) {
                        Entry e = r.entry;
                        r.entry = null;
                        if (e != null) e.refs.decrementAndGet();
                    }
                    return clientMayHaveChunk;
                }
            }
        }
    }

    /** Immutable reservation holding its own non-null Entry reference for the sender. */
    public static final class Reservation {
        final Rec rec;
        final Entry entry;
        /** Retained until the real EventLoop batch body succeeds or fails. */
        boolean reservationReferenceHeld = true;

        Reservation(Rec rec, Entry entry) {
            this.rec = rec;
            this.entry = entry;
        }

        /** Release the temporary reservation ref once; success keeps the record ref until ACK. */
        void releaseReservationReference() {
            if (reservationReferenceHeld) {
                reservationReferenceHeld = false;
                entry.refs.decrementAndGet();
            }
        }

        /** Not sent, record still live: back to READY keeping its payload. */
        void rollback() {
            synchronized (rec.transportRetireGate) {
                releaseReservationReference();
                if (rec.cas(St.RESERVED, St.READY)) {
                    return;
                }
                // Retirement while RESERVED deferred the record ref to this reservation.
                Entry recordEntry = rec.entry;
                rec.entry = null;
                if (recordEntry != null) recordEntry.refs.decrementAndGet();
            }
        }

        /** Record retired while reserved: release both reservation and deferred record refs. */
        void abandonCancelled() {
            synchronized (rec.transportRetireGate) {
                releaseReservationReference();
                Entry recordEntry = rec.entry;
                rec.entry = null;
                if (recordEntry != null) recordEntry.refs.decrementAndGet();
            }
        }

        /** Fatal batch cleanup: terminalize with no READY successor or replay. */
        void terminalizeFailure() {
            synchronized (rec.transportRetireGate) {
                for (;;) {
                    St state = rec.st;
                    if (state == St.CANCELLED || state == St.REPLACED || state == St.ACKNOWLEDGED) {
                        break;
                    }
                    if (rec.cas(state, St.CANCELLED)) {
                        break;
                    }
                }
                Entry recordEntry = rec.entry;
                rec.entry = null;
                if (recordEntry != null) recordEntry.refs.decrementAndGet();
                releaseReservationReference();
            }
        }

        /**
         * Final generation commit after the receipt-gated EventLoop task is offered but before
         * it runs. The zero-time write reservation proves the snapshot is still current at that edge.
         */
        EnqueueResult admitAfterBatchOffer() {
            synchronized (rec.transportRetireGate) {
                if (rec.st != St.RESERVED) {
                    return EnqueueResult.CANCELLED;
                }
                FabroliaWriteGen writes = (FabroliaWriteGen) entry.chunk;
                if (!writes.fabrolia$tryReserveFullChunkEnqueue(entry.writeGenAtSeal)) {
                    return EnqueueResult.STALE;
                }
                Throwable failure = null;
                try {
                    if (!rec.cas(St.RESERVED, St.ADMITTED)) {
                        throw new IllegalStateException(
                                "chunk publication gate lost RESERVED after batch offer: "
                                        + "player=" + rec.owner.player.getUUID() + " chunk=["
                                        + ChunkPos.getX(rec.chunkKey) + ","
                                        + ChunkPos.getZ(rec.chunkKey) + "] state=" + rec.st);
                    }
                    // Any concurrent retirement now queues Forget after this already-offered batch.
                    rec.clientMayHaveChunk = true;
                } catch (Throwable bodyFailure) {
                    failure = publishFatalPreserving(bodyFailure);
                }
                try {
                    writes.fabrolia$releaseFullChunkEnqueue(entry.writeGenAtSeal);
                } catch (Throwable cleanupFailure) {
                    failure = publishFatalPreserving(mergeFailure(failure, cleanupFailure));
                }
                if (failure != null) {
                    FailStops.<RuntimeException>rethrow(publishFatalPreserving(failure));
                }
                return EnqueueResult.SENT;
            }
        }

        /** Real listener send returned; a concurrent retirement may already have won ADMITTED. */
        void markRealSendSucceeded() {
            synchronized (rec.transportRetireGate) {
                if (rec.cas(St.ADMITTED, St.ENQUEUED)) {
                    return;
                }
                St state = rec.st;
                if (state != St.CANCELLED && state != St.REPLACED && state != St.ACKNOWLEDGED) {
                    IllegalStateException failure = new IllegalStateException(
                            "real full send lost ADMITTED record state: player="
                                    + rec.owner.player.getUUID() + " chunk=["
                                    + ChunkPos.getX(rec.chunkKey) + ","
                                    + ChunkPos.getZ(rec.chunkKey) + "] state=" + state);
                    FailStops.<RuntimeException>rethrow(publishFatalPreserving(failure));
                }
            }
        }
    }

    enum EnqueueResult { SENT, STALE, CANCELLED }

    /** Shared sealed snapshot, refcounted and coalesced across players. */
    public static final class Entry {
        final LevelChunk chunk;                 // identity = lifecycle witness
        /** Loader's chunk packet (NeoForge bundles aux light data). */
        final Packet<?> packet;
        final ClientboundLevelChunkWithLightPacket chunkPacket;
        /** Sampled before copying payload; concurrent light updates must not bless an older copy. */
        final long writeGenAtSeal;
        final AtomicInteger refs = new AtomicInteger();
        final long bytes;
        final long builtNanos = System.nanoTime();

        Entry(LevelChunk chunk, long writeGenBeforeCopy, ClientboundLevelChunkWithLightPacket packet) {
            this.chunk = chunk;
            this.chunkPacket = packet;
            this.packet = com.axalotl.fabrolia.common.platform.PlatformUtils.chunkPacket(chunk, packet);
            this.writeGenAtSeal = writeGenBeforeCopy;
            this.bytes = 40_000; // section-payload estimate for budget math
        }
    }

    public static final class PlayerState {
        /** Current player on this listener (respawn replaces ServerPlayer, keeps listener and state). */
        volatile ServerPlayer player;
        final long connGen;
        final AtomicLong trackingGen = new AtomicLong();
        /** Conservative upper bound; concurrent clear may overcount, so never reset or infer presence. */
        private final AtomicLong awaitingAdmission = new AtomicLong();
        final ChunkDeliveryRecords<Rec> records = new ChunkDeliveryRecords<>();
        final ChunkDeliveryCandidates<Rec> candidates = new ChunkDeliveryCandidates<>(
                records.values(), r -> r.chunkKey, Rec::isTerminal);
        /** Main-owned ACK obligations; ingress records only bounded ACK intent drained on Main. */
        final ArrayDeque<Batch> outstanding = new ArrayDeque<>();
        /** Main-only: admitted chunks awaiting mod/loader chunk-sent callbacks ({@link VanillaChunkSends}). */
        final ArrayList<VanillaChunkSends.SentChunk> pendingChunkSent = new ArrayList<>();
        /** Main-only vanilla send pass state. */
        boolean inVanillaSend;
        long owedSinceNanos;
        RegionScheduler.MainTrackingPublication owed;
        /** At most one offered batch awaits EventLoop completion/Main commit. */
        volatile BatchPublication activePublication;
        volatile boolean closed;
        volatile ServerLevel level;
        // Main-owned metrics:
        long enqueued, acked, retriesFence, staleAcks, batches, requestedTimeouts;
        volatile long lastFullSendNanos;
        long lastAckNanos, lastLivenessReportNanos;

        PlayerState(ServerPlayer p, long gen) {
            this.player = p;
            this.connGen = gen;
            // Born in the player's level so two first marks never race into changeLevel.
            this.level = p.level();
        }

        boolean hasUnsent() {
            return awaitingAdmission.get() != 0;
        }

        /** Main: record a vanilla chunk batch so the client's ACK consumes it normally. */
        void vanillaSends(Rec[] sent) {
            Batch batch = new Batch(BATCH_IDS.incrementAndGet(), sent, sent.length);
            batch.acceptPublication();
            outstanding.addLast(batch);
            enqueued += sent.length;
            batches++;
            lastFullSendNanos = System.nanoTime();
        }
    }

    public static final class Batch {
        private static final int OFFERING = 0;
        private static final int ACCEPTED = 1;
        private static final int CANCELLED = 2;

        final long id;
        final long createdNanos = System.nanoTime();
        /** Exact Rec identities enqueued by this batch (keys can be reused before ACK). */
        final Rec[] records;
        final int count;
        /** Visible in deque before commit, but ACK consumes only after ACCEPTED. */
        final AtomicInteger publication = new AtomicInteger(OFFERING);

        Batch(long id, Rec[] records, int count) {
            this.id = id;
            this.records = records;
            this.count = count;
        }

        void acceptPublication() {
            if (!publication.compareAndSet(OFFERING, ACCEPTED)) {
                throw new IllegalStateException(
                        "chunk ACK batch accepted from publication state " + publication.get());
            }
        }

        void cancelPublication() {
            for (;;) {
                int observed = publication.get();
                if (observed == CANCELLED) return;
                if (publication.compareAndSet(observed, CANCELLED)) return;
            }
        }

        boolean publicationAccepted() {
            return publication.get() == ACCEPTED;
        }
    }

    /**
     * One receipt-gated EventLoop transaction: Main offers once, admits under this monitor, and
     * returns; EventLoop sends Start/full/Finished; a later Main drain applies SUCCEEDED.
     */
    private static final class BatchPublication
            implements FabroliaFullChunkPublisher.FullChunkBatchPublication {
        private static final int PREPARED = 0;
        private static final int OFFERING = 1;
        private static final int ADMITTED = 2;
        private static final int RUNNING = 3;
        private static final int SUCCEEDED = 4;
        private static final int EMPTY = 5;
        private static final int APPLIED = 6;
        private static final int FAILED = 7;
        private static final int DISCARDED = 8;

        final PlayerState owner;
        final ServerPlayer recipient;
        final Reservation[] reservations;
        final Reservation[] admitted;
        final Rec[] admittedRecords;
        int admittedCount;
        int state = PREPARED;
        Throwable failure;

        BatchPublication(PlayerState owner, ServerPlayer recipient, Reservation[] reservations) {
            this.owner = owner;
            this.recipient = recipient;
            this.reservations = reservations;
            this.admitted = new Reservation[reservations.length];
            this.admittedRecords = new Rec[reservations.length];
        }

        void publish(ServerPlayer player) {
            finishPublicationOnMain(admitPublication(player));
            if (admittedCount == 0 || !ChunkSendHooks.followChunks(recipient.level())) return;
            for (int i = 0; i < admittedCount; i++) {
                Entry sent = admitted[i].entry;
                owner.pendingChunkSent.add(new VanillaChunkSends.SentChunk(
                        admittedRecords[i], sent.chunk, sent.chunkPacket, recipient));
            }
        }

        private Throwable admitPublication(ServerPlayer player) {
            Throwable publicationFailure = null;
            synchronized (this) {
                if (state != PREPARED) {
                    publicationFailure = publishFatalPreserving(
                            new IllegalStateException("full-chunk batch publication entered twice"));
                } else {
                    try {
                        RegionScheduler.commitSuccessIfHealthy(() -> state = OFFERING);
                        RegionScheduler.runSuccessBodyIfHealthy(() ->
                                ((FabroliaFullChunkPublisher) player.connection)
                                        .fabrolia$enqueueFullChunkBatch(this));
                    } catch (Throwable offerFailure) {
                        // Queued Runnable may already exist; publish W before cancelling receipt.
                        publicationFailure = publishFatalPreserving(offerFailure);
                    }
                }

                if (publicationFailure == null) {
                    for (int i = 0; i < reservations.length; i++) {
                        Reservation reservation = reservations[i];
                        EnqueueResult[] result = new EnqueueResult[1];
                        try {
                            // Separate admission from result accounting so peer W stops further accounting.
                            RegionScheduler.runSuccessBodyIfHealthy(() ->
                                    result[0] = reservation.admitAfterBatchOffer());
                        } catch (Throwable admissionFailure) {
                            publicationFailure = publishFatalPreserving(admissionFailure);
                            break;
                        }
                        try {
                            if (result[0] == EnqueueResult.SENT) {
                                RegionScheduler.commitSuccessIfHealthy(() -> {
                                    admitted[admittedCount] = reservation;
                                    admittedRecords[admittedCount] = reservation.rec;
                                    admittedCount++;
                                });
                            } else if (result[0] == EnqueueResult.STALE) {
                                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                                    reservation.rollback();
                                    if (demoteReady(reservation.rec)) {
                                        reservation.rec.fenceFails++;
                                        owner.retriesFence++;
                                    }
                                });
                            } else {
                                RegionScheduler.runSuccessBodyIfHealthy(reservation::abandonCancelled);
                            }
                        } catch (Throwable resultFailure) {
                            publicationFailure = publishFatalPreserving(resultFailure);
                            break;
                        }
                    }
                }

                if (publicationFailure == null) {
                    try {
                        RegionScheduler.commitSuccessIfHealthy(() -> {
                            state = admittedCount == 0 ? EMPTY : ADMITTED;
                            // EMPTY has no packet/ACK obligation; detach before EventLoop marks APPLIED.
                            if (state == EMPTY && owner.activePublication == this) {
                                owner.activePublication = null;
                            }
                        });
                    } catch (Throwable successFailure) {
                        publicationFailure = publishFatalPreserving(successFailure);
                    }
                }
                if (publicationFailure != null) {
                    publicationFailure = terminalizeReservations(reservations, publicationFailure);
                    failure = publishFatalPreserving(publicationFailure);
                    state = FAILED;
                } else {
                    failure = null;
                }
            }
            return publicationFailure;
        }

        private void finishPublicationOnMain(Throwable publicationFailure) {
            if (publicationFailure != null) {
                FailStops.<RuntimeException>rethrow(publishFatalPreserving(publicationFailure));
            }
        }

        @Override
        public void runPublished(FabroliaFullChunkPublisher.PacketSender sender) {
            Throwable terminalFailure = null;
            boolean invariantCleanup = false;
            boolean emptyPublication = false;
            synchronized (this) {
                if (state == ADMITTED) {
                    if (owner.closed) {
                        state = DISCARDED;
                    } else {
                        try {
                            RegionScheduler.commitSuccessIfHealthy(() -> state = RUNNING);
                        } catch (Throwable startFailure) {
                            terminalFailure = publishFatalPreserving(startFailure);
                            failure = terminalFailure;
                            state = FAILED;
                            invariantCleanup = true;
                        }
                    }
                } else if (state == FAILED) {
                    terminalFailure = failure;
                } else if (state == EMPTY) {
                    emptyPublication = true;
                } else if (state != DISCARDED) {
                    terminalFailure = publishFatalPreserving(
                            new IllegalStateException("full-chunk receipt entered illegal state " + state));
                    failure = terminalFailure;
                    state = FAILED;
                    invariantCleanup = true;
                }
            }
            if (terminalFailure != null) {
                if (invariantCleanup) {
                    terminalFailure = terminalizeReservations(reservations, terminalFailure);
                    failure = publishFatalPreserving(terminalFailure);
                }
                FailStops.<RuntimeException>rethrow(terminalFailure);
            }
            if (emptyPublication) {
                try {
                    synchronized (this) {
                        RegionScheduler.commitSuccessIfHealthy(() -> state = APPLIED);
                    }
                    return;
                } catch (Throwable successFailure) {
                    terminalFailure = publishFatalPreserving(successFailure);
                }
                terminalFailure = terminalizeReservations(reservations, terminalFailure);
                synchronized (this) {
                    failure = publishFatalPreserving(terminalFailure);
                    state = FAILED;
                }
                FailStops.<RuntimeException>rethrow(failure);
            }
            if (state == DISCARDED) {
                terminalizeReservationsWithoutFailure(reservations);
                return;
            }

            try {
                RegionScheduler.runSuccessBodyIfHealthy(() ->
                        sender.send(ClientboundChunkBatchStartPacket.INSTANCE));
                for (int i = 0; i < admittedCount; i++) {
                    int entry = i;
                    RegionScheduler.runSuccessBodyIfHealthy(() -> {
                        sender.send(admitted[entry].entry.packet);
                        admitted[entry].markRealSendSucceeded();
                    });
                }
                RegionScheduler.runSuccessBodyIfHealthy(() ->
                        sender.send(new ClientboundChunkBatchFinishedPacket(admittedCount)));
            } catch (Throwable bodyFailure) {
                terminalFailure = publishFatalPreserving(bodyFailure);
            }

            if (terminalFailure == null) {
                try {
                    // Lock order: publication -> lifecycle.
                    synchronized (this) {
                        RegionScheduler.commitSuccessIfHealthy(() -> {
                            if (owner.closed) {
                                for (int i = 0; i < admittedCount; i++) {
                                    admitted[i].releaseReservationReference();
                                }
                                state = DISCARDED;
                            } else {
                                state = SUCCEEDED;
                            }
                        });
                    }
                } catch (Throwable successFailure) {
                    terminalFailure = publishFatalPreserving(successFailure);
                }
            }

            if (terminalFailure != null) {
                terminalFailure = terminalizeReservations(reservations, terminalFailure);
                synchronized (this) {
                    failure = publishFatalPreserving(terminalFailure);
                    state = FAILED;
                }
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        int applySuccessOnMain() {
            synchronized (this) {
                if (state == FAILED) {
                    FailStops.<RuntimeException>rethrow(publishFatalPreserving(failure));
                }
                if (state != SUCCEEDED) {
                    return 0;
                }

                Throwable applyFailure = null;
                Batch completedBatch = null;
                Batch[] completedSlot = new Batch[1];
                long[] completedNanos = new long[1];
                try {
                    RegionScheduler.runSuccessBodyIfHealthy(() -> {
                        Batch prepared = new Batch(BATCH_IDS.incrementAndGet(),
                                admittedRecords, admittedCount);
                        // Deque growth occurs while Batch is OFFERING so ACK cannot consume it yet.
                        owner.outstanding.addLast(prepared);
                        completedSlot[0] = prepared;
                        completedNanos[0] = System.nanoTime();
                    });
                    completedBatch = completedSlot[0];
                    final Batch batchCommit = completedBatch;
                    final long nanosCommit = completedNanos[0];
                    RegionScheduler.commitSuccessIfHealthy(() -> {
                        batchCommit.acceptPublication();
                        for (int i = 0; i < admittedCount; i++) {
                            Reservation reservation = admitted[i];
                            reservation.releaseReservationReference();
                        }
                        owner.enqueued += admittedCount;
                        owner.lastFullSendNanos = nanosCommit;
                        owner.batches++;
                        state = APPLIED;
                        owner.activePublication = null;
                    });
                } catch (Throwable bodyFailure) {
                    applyFailure = publishFatalPreserving(bodyFailure);
                }
                if (applyFailure != null) {
                    if (completedBatch != null) {
                        try {
                            completedBatch.cancelPublication();
                        } catch (Throwable cleanupFailure) {
                            applyFailure = publishFatalPreserving(mergeFailure(applyFailure, cleanupFailure));
                        }
                        try {
                            owner.outstanding.removeLastOccurrence(completedBatch);
                        } catch (Throwable cleanupFailure) {
                            applyFailure = publishFatalPreserving(mergeFailure(applyFailure, cleanupFailure));
                        }
                    }
                    applyFailure = terminalizeReservations(
                            reservations, applyFailure);
                    failure = publishFatalPreserving(applyFailure);
                    state = FAILED;
                    FailStops.<RuntimeException>rethrow(failure);
                }
                return admittedCount;
            }
        }

        void discard() {
            synchronized (this) {
                if (state == ADMITTED || state == SUCCEEDED) {
                    terminalizeReservationsWithoutFailure(reservations);
                    state = DISCARDED;
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // global state
    // ------------------------------------------------------------------
    /**
     * Keyed by play listener, not UUID: overlapping sessions of one profile (reconfig, shadow) own separate senders.
     */
    private static final ConcurrentHashMap<ServerGamePacketListenerImpl, PlayerState> PLAYERS =
            new ConcurrentHashMap<>();
    private static final AtomicLong CONN_GENS = new AtomicLong();
    private static final AtomicLong BATCH_IDS = new AtomicLong();
    /** Shared sealed snapshots per level (chunkKey -> Entry), coalesced across players. */
    private static final ConcurrentHashMap<ServerLevel, ConcurrentHashMap<Long, Entry>> CACHE =
            new ConcurrentHashMap<>();
    private static final AtomicLong CACHE_BYTES = new AtomicLong();

    private ChunkDelivery() {}

    static PlayerState session(ServerPlayer p) {
        return PLAYERS.get(p.connection);
    }

    private static boolean retired(ServerGamePacketListenerImpl listener) {
        return ((FabroliaDeliveryListener) listener).fabrolia$deliveryRetired();
    }

    /** Retire session on switchToConfig (vanilla removes player without onDisconnect). */
    public static void leaveForConfiguration(ServerPlayer p) {
        requirePhysicalMain(p.level().getServer(),
                "chunk-delivery reconfiguration retirement entered off physical Main");
        quit(p);
    }

    /** Session lifecycle edges are Main-only; publish fatal before rethrowing so futures cannot swallow it. */
    private static void requirePhysicalMain(MinecraftServer server, String what) {
        if (RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) return;
        FailStops.<RuntimeException>rethrow(publishFatalPreserving(new IllegalStateException(what)));
    }

    /** Retires {@code p.connection}'s session regardless of which player it is bound to (listener-owned). */
    public static void quit(ServerPlayer p) {
        retireListener(p.connection);
    }

    /** Tombstone first so any concurrent observer of removal sees retirement (physical Main). */
    private static void retireListener(ServerGamePacketListenerImpl listener) {
        ((FabroliaDeliveryListener) listener).fabrolia$markDeliveryRetired();
        PlayerState ps = PLAYERS.remove(listener);
        if (ps == null) return;
        retireSession(ps);
    }

    private static void retireSession(PlayerState ps) {
        ps.closed = true;
        BatchPublication publication = ps.activePublication;
        if (publication != null) {
            publication.discard();
        }
        // CAS retirement arbitrates against concurrent reservation/enqueue; track() re-checks closed.
        for (Rec r : ps.records.values()) {
            retire(r, St.CANCELLED);
        }
        ps.records.clear();
        ps.candidates.changed();
        ps.outstanding.clear();
        ps.pendingChunkSent.clear();
    }

    /**
     * Server stop: retire all sessions (Carpet fake players and failed stops skip onDisconnect).
     * Drop the snapshot cache only once worker pools have terminated so live sealers cannot re-pin
     * levels or corrupt CACHE_BYTES.
     */
    public static void retireAllForServerStop() {
        for (ServerGamePacketListenerImpl listener : PLAYERS.keySet()) {
            retireListener(listener);
        }
        if (RegionScheduler.workerPoolsTerminated()) {
            CACHE.clear();
            CACHE_BYTES.set(0);
        }
    }

    /**
     * Physical-Main ChunkMap membership entry: opens the listener's session, switches level if needed,
     * and rebinds respawned players to the kept listener session.
     */
    public static void beginTrackingLevel(ServerPlayer player, ServerLevel level) {
        requirePhysicalMain(level.getServer(), "chunk-delivery membership entered off physical Main");
        ServerGamePacketListenerImpl listener = player.connection;
        if (listener == null) return;
        if (player.hasDisconnected()) {
            // Disconnected without our teardown (e.g. mod disconnect()): tombstone before vanilla marks.
            retireListener(listener);
            return;
        }
        PlayerState ps = PLAYERS.get(listener);
        if (ps == null) {
            ps = openSession(listener, player, level.getServer());
            if (ps == null) return;
        }
        if (player.level() != level) return;
        if (ps.level != level) changeLevel(ps, level);
        ps.player = player;
        if ((Object) listener.chunkSender instanceof FabroliaSenderPlayer sender) {
            sender.fabrolia$setPlayer(player);
        }
    }

    /** Sole session creator. Guard order: tombstone, disconnected player, physical Main. */
    private static PlayerState openSession(ServerGamePacketListenerImpl listener, ServerPlayer player,
                                           MinecraftServer server) {
        if (retired(listener)) return null;
        if (player.hasDisconnected()) {
            retireListener(listener);
            return null;
        }
        requirePhysicalMain(server, "chunk-delivery session created off physical Main");
        return PLAYERS.computeIfAbsent(listener,
                ignored -> new PlayerState(player, CONN_GENS.incrementAndGet()));
    }

    private static void changeLevel(PlayerState ps, ServerLevel lvl) {
        if (ps.level != null) {
            requirePhysicalMain(lvl.getServer(), "chunk-delivery level transition entered off physical Main");
            ps.trackingGen.incrementAndGet();
            for (Rec r0 : ps.records.values()) {
                retire(r0, St.CANCELLED);
            }
            ps.records.clear();
            ps.candidates.changed();
            // Keep old batch skeletons: PlayerChunkSender survives respawn and late ACKs must consume them.
            ps.lastFullSendNanos = System.nanoTime();
        }
        ps.level = lvl;
    }

    /** Same-level marks are thread-safe per-key transactions; only physical Main may open/switch levels. */
    public static void track(ServerPlayer p, LevelChunk chunk) {
        ServerGamePacketListenerImpl listener = p.connection;
        if (listener == null) {
            FailStops.<RuntimeException>rethrow(publishFatalPreserving(new IllegalStateException(
                    "chunk-delivery mark for a player without a play listener: player "
                            + p.getUUID() + " at " + chunk.getPos())));
            return;
        }
        PlayerState found = PLAYERS.get(listener);
        if (found == null) {
            if (retired(listener)) return;
            MinecraftServer server = ((ServerLevel) chunk.getLevel()).getServer();
            if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
                // Fail-stop: vanilla reaches this from future callbacks (onChunkReadyToSend) that swallow throws.
                FailStops.<RuntimeException>rethrow(publishFatalPreserving(new IllegalStateException(
                        "chunk-delivery mark off physical Main for a listener whose ChunkMap membership never"
                                + " began a session: player " + p.getUUID() + " at " + chunk.getPos())));
                return;
            }
            // Main mark before first membership (e.g. Carpet /player shadow moves inside placeNewPlayer).
            found = openSession(listener, p, server);
            if (found == null) return;
        }
        PlayerState ps = found;
        if (ps.closed || ps.player != p) return;
        ServerLevel lvl = (ServerLevel) chunk.getLevel();
        if (ps.level != lvl) {
            if (p.level() != lvl) return;
            changeLevel(ps, lvl);
        }
        long key = chunk.getPos().pack();
        long trackingGen = ps.trackingGen.get();
        Rec r = ps.records.compute(key, (ignored, old) -> {
            Rec next = new Rec(ps, key, trackingGen);
            if (old != null) {
                // Transfer exposure inside the CHM bin so a later drop still sends Forget if old was admitted.
                next.clientMayHaveChunk = retire(old, St.REPLACED);
            }
            return next;
        });
        ps.candidates.changed();
        if (ps.closed) {
            // Re-check in case quit()'s sweep passed this key before compute() inserted it.
            retire(r, St.CANCELLED);
        }
    }

    /**
     * dropChunk replacement: retires record and offers Forget inside the CHM key transaction so
     * concurrent re-track orders old-full -> Forget -> new-full.
     */
    public static boolean untrack(ServerPlayer p, ChunkPos pos) {
        return untrack(p, pos.pack(), pos);
    }

    /** {@link #untrack(ServerPlayer, ChunkPos)} inside vanilla's dropChunk (which sends Forget itself). */
    public static boolean untrackInVanillaDrop(ServerPlayer p, long chunkKey) {
        return untrack(p, chunkKey, null);
    }

    private static boolean untrack(ServerPlayer p, long chunkKey, ChunkPos forgetPos) {
        PlayerState ps = PLAYERS.get(p.connection);
        if (ps == null) return false;
        if (ps.player != p) {
            // Vanilla drops the old player before respawn rebinds; a predecessor drop would cancel the new player.
            FailStops.<RuntimeException>rethrow(publishFatalPreserving(new IllegalStateException(
                    "chunk-delivery drop for a respawned player's predecessor: player " + p.getUUID()
                            + " at " + (forgetPos != null ? forgetPos : ChunkPos.unpack(chunkKey)))));
            return false;
        }
        ClientboundForgetLevelChunkPacket forget = forgetPos != null && p.isAlive()
                ? new ClientboundForgetLevelChunkPacket(forgetPos) : null;
        boolean[] removed = new boolean[1];
        boolean[] clientMayHaveChunk = new boolean[1];
        Throwable[] offerFailure = new Throwable[1];
        ps.records.compute(chunkKey, (ignored, r) -> {
            if (r == null) {
                return null;
            }
            removed[0] = true;
            clientMayHaveChunk[0] = retire(r, St.CANCELLED);
            if (clientMayHaveChunk[0] && forget != null) {
                try {
                    ((FabroliaChunkForgetPublisher) p.connection)
                            .fabrolia$enqueueChunkForget(forget);
                } catch (Throwable failure) {
                    // Select W before CHM retirement cleanup, rethrow after releasing the bin lock.
                    offerFailure[0] = publishFatalPreserving(failure);
                }
            }
            return null;
        });
        if (removed[0]) ps.candidates.changed();
        if (offerFailure[0] != null) {
            FailStops.<RuntimeException>rethrow(
                    publishFatalPreserving(offerFailure[0]));
        }
        return clientMayHaveChunk[0];
    }

    /** Listener-scoped like vanilla's {@code PlayerChunkSender.isPending(long)}; excludes chunks until ADMITTED. */
    public static boolean isPending(ServerPlayer p, long chunkKey) {
        PlayerState ps = PLAYERS.get(p.connection);
        if (ps == null || ps.awaitingAdmission.get() == 0) return false;
        Rec r = ps.records.get(chunkKey);
        return r != null && r.st.ordinal() < St.ADMITTED.ordinal();
    }

    /** Batcher-side READY->TRACKED demotion; CAS win releases the READY ref once. */
    private static boolean demoteReady(Rec r) {
        Entry e = r.entry;
        if (!r.cas(St.READY, St.TRACKED)) return false;
        r.entry = null;
        if (e != null) e.refs.decrementAndGet();
        return true;
    }

    /** Main batcher: reuse fresh cached seal, build inline/escalated, or lease to owner mailbox. */
    private static void lease(ServerLevel level, RegionizedServer rs, Rec r) {
        long key = r.chunkKey;
        Entry cached = cache(level).get(key);
        LevelChunk live = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
        if (live == null) {
            return; // not server-ready anymore; tracking will re-fire
        }
        if (cached != null && cached.chunk == live
                && ((FabroliaWriteGen) live).fabrolia$writeGen() == cached.writeGenAtSeal) {
            cached.refs.incrementAndGet();
            r.entry = cached;
            if (!r.cas(St.TRACKED, St.READY)) {
                r.entry = null;
                cached.refs.decrementAndGet();
            }
            return;
        }
        IslandRegistry.PIsland island = rs == null ? null : rs.islandOwnerOfChunk(key);
        if (island == null || !rs.asyncActive) {
            // Ownerless / sync: main is the executor of the global domain (vanilla path).
            Entry e = new Entry(live, ((FabroliaWriteGen) live).fabrolia$sealWriteGen(),
                    new ClientboundLevelChunkWithLightPacket(live, level.getLightEngine(), null, null));
            publish(level, key, e);
            e.refs.incrementAndGet();
            r.entry = e;
            if (!r.cas(St.TRACKED, St.READY)) {
                r.entry = null;
                e.refs.decrementAndGet();
            }
            return;
        }
        boolean mainBuilds = r.fenceFails >= ESCALATE_AFTER || unitsSealNothing(level);
        boolean heldByMain = mainBuilds
                && (rs.currentThreadHoldsAllClaims() || IslandCommands.mainHolds(island));
        if (mainBuilds
                && (heldByMain || IslandCommands.tryMainClaim(island, "chunk-send escalation"))) {
            // Escalation: build on Main only without waiting; a busy island falls through to a normal lease.
            boolean took = !heldByMain;
            Throwable failure = null;
            try {
                Entry e = new Entry(live, ((FabroliaWriteGen) live).fabrolia$sealWriteGen(),
                        new ClientboundLevelChunkWithLightPacket(live, level.getLightEngine(), null, null));
                publish(level, key, e);
                e.refs.incrementAndGet();
                r.entry = e;
                r.fenceFails = 0;
                if (!r.cas(St.TRACKED, St.READY)) {
                    r.entry = null;
                    e.refs.decrementAndGet();
                }
            } catch (Throwable bodyFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
            }
            if (took) {
                try {
                    IslandCommands.mainRelease(island);
                } catch (Throwable cleanupFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            mergeFailure(failure, cleanupFailure));
                }
            }
            if (failure != null) {
                FailStops.<RuntimeException>rethrow(failure);
            }
            return;
        }
        // Stamp precedes mailbox add so a coalesced key's seal is always younger than leaseNanos.
        r.leaseNanos = System.nanoTime();
        if (island.pendingSnapshotKeys.add(key)) {
            island.pendingChunkSnapshots.add(key);
        }
        if (r.cas(St.TRACKED, St.REQUESTED) && mainBuilds) {
            VanillaChunkSends.comeBackWhenIdle(r.owner, level, key);
        }
    }

    /** Island unit end, under the unit claim: seal up to SEALS_PER_UNIT pending leases. */
    public static void sealPending(RegionizedServer rs, IslandRegistry.PIsland island) {
        if (island.pendingChunkSnapshots.isEmpty()) return;
        ServerLevel level = rs.level;
        int budget = SEALS_PER_UNIT;
        int[] outcome = new int[1]; // 0=empty, 1=consumed, 2=sealed
        while (budget > 0) {
            outcome[0] = 0;
            // Poll and seal share one admission so peer W cannot orphan the coalescing bit after poll.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                Long key = island.pendingChunkSnapshots.poll();
                if (key == null) return;
                long k = key;
                outcome[0] = 1;
                island.pendingSnapshotKeys.remove(k);
                if (rs.islandOwnerOfChunk(k) != island) {
                    requeueToCurrentOwner(rs, k);
                    return;
                }
                LevelChunk chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(k), ChunkPos.getZ(k));
                if (chunk == null) {
                    return;
                }
                Entry e = new Entry(chunk, ((FabroliaWriteGen) chunk).fabrolia$sealWriteGen(),
                        new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null));
                publish(level, k, e);
                outcome[0] = 2;
            });
            if (outcome[0] == 0) break;
            if (outcome[0] == 2) budget--;
        }
    }

    /** Publication commits at most once per revision; records validate chunk identity and write gen. */
    private static void publish(ServerLevel level, long key, Entry e) {
        Entry prev = cache(level).put(key, e);
        if (prev != null) CACHE_BYTES.addAndGet(-prev.bytes);
        CACHE_BYTES.addAndGet(e.bytes);
        if (CACHE_BYTES.get() > CACHE_BYTE_BUDGET) {
            evict(level);
        }
    }

    private static void evict(ServerLevel level) {
        var map = cache(level);
        long now = System.nanoTime();
        for (var en : map.entrySet()) {
            Entry e = en.getValue();
            // Only unreferenced aged entries; conditional remove avoids dropping a newer seal.
            if (e.refs.get() == 0 && now - e.builtNanos > SNAPSHOT_MIN_AGE_NANOS
                    && map.remove(en.getKey(), e)) {
                CACHE_BYTES.addAndGet(-e.bytes);
            }
            if (CACHE_BYTES.get() <= CACHE_BYTE_BUDGET / 2) break;
        }
    }

    /** Unreferenced entries younger than this may still answer a REQUESTED record. */
    private static final long SNAPSHOT_MIN_AGE_NANOS = 2_000_000_000L;

    /** Main, ~1/s: drop unreferenced snapshots whose chunk unloaded/changed or was written since seal. */
    public static void pruneDeadSnapshots() {
        long now = System.nanoTime();
        for (var levelCache : CACHE.entrySet()) {
            var chunks = levelCache.getKey().getChunkSource();
            var map = levelCache.getValue();
            for (var en : map.entrySet()) {
                Entry e = en.getValue();
                if (e.refs.get() != 0 || now - e.builtNanos <= SNAPSHOT_MIN_AGE_NANOS) continue;
                long key = en.getKey();
                LevelChunk live = chunks.getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
                if ((live != e.chunk
                        || ((FabroliaWriteGen) live).fabrolia$writeGen() != e.writeGenAtSeal)
                        && map.remove(key, e)) {
                    CACHE_BYTES.addAndGet(-e.bytes);
                }
            }
        }
    }

    /** Re-lease a stranded mailbox key to the chunk's current owner (or leave ownerless for main-inline). */
    public static void requeueToCurrentOwner(RegionizedServer rs, long chunkKey) {
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(chunkKey);
        if (owner != null && !owner.retired) {
            if (owner.pendingSnapshotKeys.add(chunkKey)) {
                owner.pendingChunkSnapshots.add(chunkKey);
            }
        }
    }

    private static ConcurrentHashMap<Long, Entry> cache(ServerLevel level) {
        return CACHE.computeIfAbsent(level, l -> new ConcurrentHashMap<>());
    }

    public static void dropLevelCache(ServerLevel level) {
        var m = CACHE.remove(level);
        if (m != null) for (Entry e : m.values()) CACHE_BYTES.addAndGet(-e.bytes);
    }

    /**
     * Replaces vanilla sendNextChunks transport. Offers one async batch and returns 0;
     * the next Main sender pass collects completed count via {@link #applyCompletedChunkBatch}.
     */
    public static int sendNextChunks(ServerPlayer p, ServerLevel level, int maxToSend) {
        RegionScheduler.throwWorkerFailureIfAny();
        PlayerState ps = PLAYERS.get(p.connection);
        if (ps == null || ps.closed || ps.activePublication != null
                || ps.records.isEmpty() || maxToSend <= 0) return 0;
        RegionizedServer[] runtime = new RegionizedServer[1];
        @SuppressWarnings("unchecked")
        ArrayList<Rec>[] candidateSlot = new ArrayList[1];
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            runtime[0] = RegionScheduler.forLevel(level);
            long playerPos = p.chunkPosition().pack();
            candidateSlot[0] = ps.candidates.prepare(playerPos);
        });
        RegionizedServer rs = runtime[0];
        ArrayList<Rec> candidates = candidateSlot[0];
        if (candidates.isEmpty()) return 0;
        ArrayList<Reservation> reservations = new ArrayList<>(Math.min(maxToSend, 64));
        int[] held = new int[1];
        try {
            for (Rec r : candidates) {
                if (reservations.size() + held[0] >= maxToSend) break;
                // Per-candidate admission so peer W stops before the next lease/snapshot/mod call.
                RegionScheduler.runSuccessBodyIfHealthy(() -> {
                    if (selectCandidate(level, rs, ps, r, reservations)) held[0]++;
                });
            }
        } catch (Throwable selectionFailure) {
            Throwable failure = publishFatalPreserving(selectionFailure);
            failure = terminalizeReservations(reservations, failure);
            FailStops.<RuntimeException>rethrow(publishFatalPreserving(failure));
            return 0;
        }
        if (reservations.isEmpty()) return 0;
        BatchPublication[] publicationSlot = new BatchPublication[1];
        try {
            RegionScheduler.runSuccessBodyIfHealthy(() ->
                    publicationSlot[0] = new BatchPublication(ps, p,
                            reservations.toArray(Reservation[]::new)));
        } catch (Throwable constructionFailure) {
            Throwable failure = publishFatalPreserving(constructionFailure);
            failure = terminalizeReservations(reservations, failure);
            FailStops.<RuntimeException>rethrow(publishFatalPreserving(failure));
            return 0;
        }
        BatchPublication publication = publicationSlot[0];
        RegionScheduler.commitSuccessIfHealthy(() -> ps.activePublication = publication);
        publication.publish(p);
        return 0;
    }

    /** Returns true when an escalated chunk is still waiting for Main and keeps its slot in the batch. */
    private static boolean selectCandidate(ServerLevel level,
                                           RegionizedServer rs,
                                           PlayerState ps,
                                           Rec r,
                                           ArrayList<Reservation> reservations) {
        if (r.st == St.TRACKED) {
            lease(level, rs, r);
        }
        // Adopt any fresher seal first; otherwise escalate frozen, already-escalated, or timed-out leases.
        if (r.st == St.REQUESTED && !adoptSeal(level, r)) {
            if (unitsSealNothing(level) || r.fenceFails >= ESCALATE_AFTER) {
                if (r.cas(St.REQUESTED, St.TRACKED)) lease(level, rs, r);
            } else if (System.nanoTime() - r.stateNanos > REQUESTED_TIMEOUT_NANOS
                    && r.cas(St.REQUESTED, St.TRACKED)) {
                r.fenceFails = ESCALATE_AFTER;
                r.owner.requestedTimeouts++;
                lease(level, rs, r);
            }
        }
        if (r.st != St.READY) {
            return r.st == St.REQUESTED && r.fenceFails >= ESCALATE_AFTER;
        }
        Entry e = r.entry;
        if (e == null) {
            r.cas(St.READY, St.TRACKED);
            return false;
        }
        LevelChunk live = level.getChunkSource().getChunkNow(
                ChunkPos.getX(r.chunkKey), ChunkPos.getZ(r.chunkKey));
        if (live == null || live != e.chunk) {
            demoteReady(r);
            return false;
        }
        if (((FabroliaWriteGen) live).fabrolia$writeGen() != e.writeGenAtSeal) {
            if (demoteReady(r)) {
                r.fenceFails++;
                ps.retriesFence++;
                lease(level, rs, r);
            }
            if (r.st != St.READY) {
                return r.st == St.REQUESTED && r.fenceFails >= ESCALATE_AFTER;
            }
        }
        Reservation res = r.tryReserve();
        if (res == null) return false;
        try {
            reservations.add(res);
        } catch (Throwable appendFailure) {
            Throwable failure = publishFatalPreserving(appendFailure);
            try {
                res.terminalizeFailure();
            } catch (Throwable cleanupFailure) {
                failure = publishFatalPreserving(mergeFailure(failure, cleanupFailure));
            }
            FailStops.<RuntimeException>rethrow(publishFatalPreserving(failure));
        }
        return false;
    }

    /** Main-side commit for a completed EventLoop batch; returns admitted chunk count or 0. */
    public static int applyCompletedChunkBatch(ServerPlayer p) {
        RegionScheduler.throwWorkerFailureIfAny();
        PlayerState ps = PLAYERS.get(p.connection);
        if (ps == null) return 0;
        BatchPublication publication = ps.activePublication;
        return publication == null ? 0 : publication.applySuccessOnMain();
    }

    /** Under /tick freeze no unit runs a body, so owners cannot seal; vanilla keeps sending chunks. */
    private static boolean unitsSealNothing(ServerLevel level) {
        return !level.tickRateManager().runsNormally();
    }

    /** Adopt a seal built after this record's lease (older entries were already rejected by lease()). */
    private static boolean adoptSeal(ServerLevel level, Rec r) {
        Entry e = cache(level).get(r.chunkKey);
        if (e == null || e.builtNanos - r.leaseNanos < 0) return false;
        e.refs.incrementAndGet();
        r.entry = e;
        if (!r.cas(St.REQUESTED, St.READY)) {
            r.entry = null;
            e.refs.decrementAndGet();
            return false;
        }
        return true;
    }

    /** Main ACK drain: retire the oldest outstanding batch skeleton. */
    public static void onAck(ServerPlayer p) {
        PlayerState ps = PLAYERS.get(p.connection);
        if (ps == null) return;
        Batch b = ps.outstanding.pollFirst();
        if (b == null) {
            ps.staleAcks++;
            LOGGER.warn("surplus chunk-batch ack from {} (no outstanding batch) — ignored",
                    p.getName().getString());
            return;
        }
        if (!b.publicationAccepted()) {
            RegionScheduler.throwWorkerFailureIfAny();
            Throwable failure = publishFatalPreserving(new IllegalStateException(
                    "chunk ACK observed an uncommitted batch publication"));
            b.cancelPublication();
            FailStops.<RuntimeException>rethrow(failure);
        }
        ps.lastAckNanos = System.nanoTime();
        for (int i = 0; i < b.count; i++) {
            Rec r = b.records[i];
            if (r.cas(St.ENQUEUED, St.ACKNOWLEDGED)) {
                Entry e = r.entry;
                r.entry = null;
                if (e != null) e.refs.decrementAndGet();
                ps.acked++;
            }
        }
    }

    // ------------------------------------------------------------------
    // liveness invariant + observability
    // ------------------------------------------------------------------

    /** Real clients that have acked or whose class name does not contain "Fake" (covers Carpet bots). */
    static boolean ackCapable(PlayerState ps) {
        if (ps.lastAckNanos != 0) {
            return true;
        }
        return !ps.player.getClass().getName().contains("Fake");
    }

    private static int lastFakeCapped = -1;
    private static long lastFakeSummaryNanos;

    /** Main, ~1/s: warn when an ack-capable player's oldest pending record exceeds 10s (30s backoff). */
    public static void liveness() {
        int fakeCapped = 0;
        for (PlayerState ps : PLAYERS.values()) {
            if (ps.records.isEmpty()) continue;
            boolean pending = false;
            Rec oldest = null;
            for (Rec r : ps.records.values()) {
                if (r.st.ordinal() < St.ENQUEUED.ordinal()) {
                    pending = true;
                    if (oldest == null || r.stateNanos < oldest.stateNanos) oldest = r;
                }
            }
            if (!pending) continue;
            if (!ackCapable(ps)) {
                fakeCapped++;
                continue;
            }
            long now = System.nanoTime();
            // Key on record state age, not lastFullSendNanos (which survives view rebuilds).
            long oldestAgeMs = (now - oldest.stateNanos) / 1_000_000;
            if (oldestAgeMs > 10_000
                    && now - ps.lastLivenessReportNanos > 30_000_000_000L) {
                ps.lastLivenessReportNanos = now;
                Batch ob = ps.outstanding.peekFirst();
                String diagnosis;
                if (!ps.player.connection.isAcceptingMessages()) {
                    diagnosis = "STALE SESSION — connection not accepting, quit() never ran (invariant breach)";
                } else {
                    diagnosis = switch (oldest.st) {
                        case TRACKED -> {
                            ServerLevel lvl = ps.level;
                            LevelChunk live = lvl == null ? null : lvl.getChunkSource().getChunkNow(
                                    ChunkPos.getX(oldest.chunkKey), ChunkPos.getZ(oldest.chunkKey));
                            yield live == null
                                    ? "waiting for chunk load/generation (server-side, not a delivery stall)"
                                    : "loaded but never selected — batch quota/unacked-cap starvation";
                        }
                        case REQUESTED -> "leased to owner mailbox, not reselected since — "
                                + "batch quota/unacked-cap starvation (escalates on reselection)";
                        case READY -> "sealed payload awaiting batch quota (unacked cap or quota starvation)";
                        case RESERVED -> "stuck inside a batch transaction (actionable)";
                        default -> "unexpected pending state";
                    };
                }
                long sinceSendMs = ps.lastFullSendNanos == 0 ? -1
                        : (now - ps.lastFullSendNanos) / 1_000_000;
                LOGGER.warn("[delivery-liveness] {} oldest pending chunk [{}, {}] state={} for {}ms "
                        + "({}); fenceFails={} requestedTimeouts={} lastEnqueue={}ms ago; outstanding "
                        + "batches={} oldest=#{} age={}ms; records={} — no auto-reset",
                        ps.player.getName().getString(),
                        ChunkPos.getX(oldest.chunkKey),
                        ChunkPos.getZ(oldest.chunkKey),
                        oldest.st, oldestAgeMs, diagnosis, oldest.fenceFails, ps.requestedTimeouts,
                        sinceSendMs, ps.outstanding.size(), ob == null ? 0 : ob.id,
                        ob == null ? 0 : (now - ob.createdNanos) / 1_000_000,
                        ps.records.size());
            }
        }
        long now = System.nanoTime();
        if (fakeCapped != lastFakeCapped && now - lastFakeSummaryNanos > 60_000_000_000L) {
            lastFakeCapped = fakeCapped;
            lastFakeSummaryNanos = now;
            if (fakeCapped > 0) {
                LOGGER.debug("Chunk delivery: {} non-acknowledging fake players are paused at the "
                        + "vanilla batch cap (expected carpet behavior)",
                        fakeCapped);
            }
        }
    }

    private static Throwable terminalizeReservations(Reservation[] reservations, Throwable primary) {
        Throwable failure = publishFatalPreserving(primary);
        for (Reservation reservation : reservations) {
            try {
                reservation.terminalizeFailure();
            } catch (Throwable cleanupFailure) {
                failure = publishFatalPreserving(mergeFailure(failure, cleanupFailure));
            }
        }
        return publishFatalPreserving(failure);
    }

    private static Throwable terminalizeReservations(Iterable<Reservation> reservations, Throwable primary) {
        Throwable failure = publishFatalPreserving(primary);
        for (Reservation reservation : reservations) {
            try {
                reservation.terminalizeFailure();
            } catch (Throwable cleanupFailure) {
                failure = publishFatalPreserving(mergeFailure(failure, cleanupFailure));
            }
        }
        return publishFatalPreserving(failure);
    }

    private static void terminalizeReservationsWithoutFailure(Reservation[] reservations) {
        Throwable failure = null;
        for (Reservation reservation : reservations) {
            try {
                reservation.terminalizeFailure();
            } catch (Throwable cleanupFailure) {
                failure = failure == null
                        ? publishFatalPreserving(cleanupFailure)
                        : publishFatalPreserving(mergeFailure(failure, cleanupFailure));
            }
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(publishFatalPreserving(failure));
        }
    }

    private static Throwable mergeFailure(Throwable primary, Throwable secondary) {
        if (primary == null) return secondary;
        if (secondary != null && secondary != primary) {
            try {
                primary.addSuppressed(secondary);
            } catch (Throwable suppressionFailure) {
                return publishFatalPreserving(suppressionFailure);
            }
        }
        return primary;
    }

    private static Throwable publishFatalPreserving(Throwable primary) {
        return RegionScheduler.publishFatalAndSelectWinner(primary);
    }
}

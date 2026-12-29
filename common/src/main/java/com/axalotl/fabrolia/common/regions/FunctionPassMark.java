package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-entity alternation between per-tick function passes and entity ticks. A head claims an entity
 * by CAS {@code OWED -> passId} and the entity's next tick resets to {@code OWED}, preventing double
 * passes across topology changes while letting multiple roots share one pass id. Resting entities
 * take every owner pass unless a Main pass (negative id) already ran ahead of an island pass (positive id).
 */
public interface FunctionPassMark {

    long OWED = 0L;
    /** A normal head can claim a new entity, but there is no older tick to catch up. */
    long FRESH = Long.MAX_VALUE;

    enum Claim { NEW, SAME, TAKEN }

    /** Claim a fresh or owed entity; SAME when this exact pass already holds it. */
    Claim fabrolia$claimFunctionPass(long passId);

    Claim fabrolia$claimRestingPass(long passId);

    /** It rested and ticks from now on: it owes a pass, unless Main has run one ahead of its island. */
    void fabrolia$restingEnds();

    /** Tick boundary: the next interval owes a pass again. */
    void fabrolia$functionPassTick();

    /** Whether Main can recover an unclaimed pass at the next entity turn. */
    boolean fabrolia$functionPassOwed();

    /**
     * Its place in vanilla's order of {@code @e}: among the entities of its level, the later it became visible the
     * higher.
     */
    long fabrolia$visibleOrder();

    void fabrolia$visibleOrder(long number);

    static AtomicLong newMark(FunctionPassMark entity) {
        // A login may miss both heads before its first Main turn. A mob summoned after them owes neither.
        return new AtomicLong(entity instanceof ServerPlayer ? OWED : FRESH);
    }

    static Claim claim(AtomicLong mark, long passId) {
        long observed = mark.get();
        if (observed == FRESH) {
            observed = mark.compareAndExchange(FRESH, passId);
            if (observed == FRESH) return Claim.NEW;
        }
        if (observed == OWED) observed = mark.compareAndExchange(OWED, passId);
        if (observed == OWED) return Claim.NEW;
        return observed == passId ? Claim.SAME : Claim.TAKEN;
    }

    static Claim claimResting(AtomicLong mark, long passId) {
        long observed = mark.get();
        if (observed == passId) return Claim.SAME;
        boolean mainRanIt = observed < OWED && passId > OWED;
        mark.set(mainRanIt ? OWED : passId);
        return mainRanIt ? Claim.TAKEN : Claim.NEW;
    }

    static void restingEnds(AtomicLong mark) {
        long observed = mark.get();
        if (observed > OWED && observed != FRESH) mark.set(OWED);
    }
}

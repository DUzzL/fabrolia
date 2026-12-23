package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-entity alternation between per-tick function passes and entity ticks.
 *
 * <p>Vanilla runs every per-tick root once over every entity between two of
 * its ticks. Partition membership can change between a pass and a tick (island
 * merge/split, stale-domain heal, gap adoption, lazy region index moves, async
 * ON/OFF), so the pass is claimed on the entity: a head opens a pass id and
 * takes an entity only by moving its mark {@code OWED → id}; the entity's next
 * tick resets the mark to {@code OWED}. Two different passes therefore never
 * both run an entity between two of its ticks, whatever partitions they belong
 * to; the roots of one pass (Main runs #tick roots and loops at different
 * points of one tick under one id) all see the same members.
 *
 * <p>An entity that rests ({@link RestingEntities}) has no ticks to alternate
 * with: every pass of its owner takes it. Only after a whole tick, whose
 * functions Main ran for all entities, the island's head of that tick leaves it
 * out. The ids of Main's passes are negative, those of the others positive.
 */
public interface FunctionPassMark {

    long OWED = 0L;

    enum Claim { NEW, SAME, TAKEN }

    /** Move {@code OWED → passId}; SAME when this exact pass already holds it. */
    Claim fabrolia$claimFunctionPass(long passId);

    /** The same for an entity that rests. */
    Claim fabrolia$claimRestingPass(long passId);

    /** It rested and ticks from now on: it owes a pass, unless Main has run one ahead of its island. */
    void fabrolia$restingEnds();

    /** Tick boundary: the next interval owes a pass again. */
    void fabrolia$functionPassTick();

    /** Whether no pass took this entity since its last tick (plain read). */
    boolean fabrolia$functionPassOwed();

    /** Its place in vanilla's order of {@code @e}: among the entities of its level, the later it became visible the higher. */
    long fabrolia$visibleOrder();

    void fabrolia$visibleOrder(long number);

    static Claim claim(AtomicLong mark, long passId) {
        long observed = mark.get();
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
        if (mark.get() > OWED) mark.set(OWED);
    }
}

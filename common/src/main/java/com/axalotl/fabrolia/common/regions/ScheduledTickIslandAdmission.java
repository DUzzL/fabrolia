package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ChunkLevel;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.block.CrafterBlock;
import net.minecraft.world.level.block.DetectorRailBlock;
import net.minecraft.world.level.block.DiodeBlock;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.LightningRodBlock;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.SculkSensorBlock;
import net.minecraft.world.level.block.TargetBlock;
import net.minecraft.world.level.block.TripWireBlock;
import net.minecraft.world.level.block.TripWireHookBlock;

/**
 * Pure policy for an island scheduled-tick eligibility hole.
 *
 * <p>{@code LevelTicks.tickCheck} is deliberately stricter than the distance
 * manager's block-ticking answer: vanilla also requires loaded entities and a
 * ready ticking-chunk future.  The stricter answer must therefore never be
 * replaced with the distance-manager answer.  The latter only distinguishes a
 * normal dormant simulation fringe from a transient publication gap inside an
 * otherwise block-ticking island:
 *
 * <ul>
 *   <li>exact true — collect the container, exactly as vanilla;</li>
 *   <li>exact false and block-DM false — leave this dormant container pending,
 *       but let the rest of the island run, exactly as vanilla;</li>
 *   <li>exact false and block-DM true for an ordinary world tick — make the
 *       same per-container vanilla refusal.  Leaves, sand and gravel must not
 *       freeze an otherwise healthy island while terrain is publishing;</li>
 *   <li>the same transient refusal for a unique redstone pulse tick — hold the
 *       complete island unit at the same logical tick.  A later block-event,
 *       entity or block-entity phase must not reach the same Observer/Diode
 *       while its old pos+type entry still occupies vanilla's dedup set.
 *       The hold bridges a readiness hole. Where the refusal cannot heal
 *       ({@link #loadsToTicking}) or has not healed in time
 *       ({@link #HOLD_LIMIT_NANOS}), and in a unit that must complete its tick
 *       (a global sprint or step), the container gets vanilla's refusal.</li>
 * </ul>
 */
public final class ScheduledTickIslandAdmission {

    enum Decision {
        ADMIT,
        DORMANT,
        HOLD
    }

    /**
     * How long refused containers may hold their island: far longer than the hole a chunk needs to
     * become ready (its ticking future completes, its entity status drains), short enough that a slow
     * disk or an entity file that cannot be read does not stop the players and farms around it.
     */
    static final long HOLD_LIMIT_NANOS = 1_000_000_000L;

    private ScheduledTickIslandAdmission() {}

    /**
     * What one island has left of {@link #HOLD_LIMIT_NANOS}. All its chunks share it, those that refuse the same tick
     * and those that refuse a later one: with a limit for each, eight broken chunks stopped the island for eight
     * seconds. A tenth of the time in which it does not wait is given back.
     */
    static final class HoldBudget {
        private long tick = Long.MIN_VALUE;
        private long asked;
        long used;

        /** Whether the island may wait at {@code unitTime} for a chunk that refuses at {@code now} (nanoTime). */
        boolean allows(long unitTime, long now) {
            if (tick == unitTime) used += now - asked;
            else if (used > 0L) used = Math.max(0L, used - (now - asked) / 10L);
            tick = unitTime;
            asked = now;
            return used < HOLD_LIMIT_NANOS;
        }
    }

    /** Whether a chunk with this loading ticket level becomes a ticking chunk. The simulation level
     *  does not say so: with a simulation distance above the view distance the outermost loaded chunks
     *  are simulated, but only loaded to {@code FULL}. */
    static boolean loadsToTicking(int loadingLevel) {
        return ChunkLevel.isBlockTicking(loadingLevel);
    }

    /** {@code entityTickingRange}: the distance manager's simulation-level
     *  answer (level {@code <= 31}), a narrowing heuristic only. It is NOT
     *  vanilla's exact check, which also needs the ready BLOCK_TICKING future
     *  and loaded entities. Outside that range vanilla refuses for distance
     *  alone, so the refusal is stable and stays DORMANT; inside it the exact
     *  refusal is a readiness hole. {@code pulseCoherenceRequired}: a due pulse
     *  waits behind it and the caller may hold for it
     *  ({@code IslandScheduledTicks.holdsFor}). */
    static Decision classify(boolean exactTickCheck, boolean entityTickingRange,
                             boolean pulseCoherenceRequired) {
        if (exactTickCheck) return Decision.ADMIT;
        return entityTickingRange && pulseCoherenceRequired
                ? Decision.HOLD : Decision.DORMANT;
    }

    /**
     * Scheduled block families whose vanilla pos+type de-duplication represents
     * a stateful redstone edge rather than merely redundant maintenance work.
     * If an old due entry from one of these families is retained, advancing any
     * later producer phase can irreversibly swallow the next edge.
     */
    public static boolean requiresPulseCoherence(Object type) {
        return type instanceof DiodeBlock
                || type instanceof ObserverBlock
                || type instanceof RedstoneTorchBlock
                || type instanceof DetectorRailBlock
                || type instanceof DispenserBlock
                || type instanceof CrafterBlock
                || type instanceof BasePressurePlateBlock
                || type instanceof ButtonBlock
                || type instanceof CommandBlock
                || type instanceof LecternBlock
                || type instanceof LightningRodBlock
                || type instanceof RedstoneLampBlock
                || type instanceof SculkSensorBlock
                || type instanceof TargetBlock
                || type instanceof TripWireBlock
                || type instanceof TripWireHookBlock;
    }

    /** Cadence-bound unit-head work runs once per candidate logical tick even
     *  when fail-closed admission retries that same candidate several times. */
    static boolean shouldApplyUnitHead(long appliedCandidateL, long candidateL) {
        return appliedCandidateL != candidateL;
    }

    /** Pure half of the block-frontier precommit belt. Identity is intentional:
     *  an equal replacement is still a different canonical tick/container.
     *  Null/null represents a stably absent container or empty head. */
    static boolean preparedShapeStable(Object preparedContainer, Object currentContainer,
                                       Object preparedHead, Object currentHead) {
        return preparedContainer == currentContainer
                && preparedHead == currentHead;
    }
}

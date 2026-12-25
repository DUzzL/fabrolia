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
 * Admission policy for an island's scheduled-tick eligibility hole:
 * <ul>
 *   <li>exact {@code tickCheck} true -> {@link Decision#ADMIT};</li>
 *   <li>outside simulation range or ordinary terrain tick -> {@link Decision#DORMANT} (vanilla refusal);</li>
 *   <li>transient readiness hole for a stateful redstone pulse tick -> {@link Decision#HOLD}
 *       within {@link #HOLD_LIMIT_NANOS} so a later phase cannot swallow the next edge.</li>
 * </ul>
 */
public final class ScheduledTickIslandAdmission {

    enum Decision {
        ADMIT,
        DORMANT,
        HOLD
    }

    static final long HOLD_LIMIT_NANOS = 1_000_000_000L;

    private ScheduledTickIslandAdmission() {}

    /** Island-wide share of {@link #HOLD_LIMIT_NANOS}; recovers 1/10 of non-waiting time. */
    static final class HoldBudget {
        private long tick = Long.MIN_VALUE;
        private long asked;
        long used;

        boolean allows(long unitTime, long now) {
            if (tick == unitTime) used += now - asked;
            else if (used > 0L) used = Math.max(0L, used - (now - asked) / 10L);
            tick = unitTime;
            asked = now;
            return used < HOLD_LIMIT_NANOS;
        }
    }

    /** Whether {@code loadingLevel} reaches block-ticking (simulation distance can exceed view distance). */
    static boolean loadsToTicking(int loadingLevel) {
        return ChunkLevel.isBlockTicking(loadingLevel);
    }

    /** {@code entityTickingRange} narrows transient readiness holes from stable distance refusals. */
    static Decision classify(boolean exactTickCheck, boolean entityTickingRange, boolean pulseCoherenceRequired) {
        if (exactTickCheck) return Decision.ADMIT;
        return entityTickingRange && pulseCoherenceRequired ? Decision.HOLD : Decision.DORMANT;
    }

    /** Block families whose pos+type dedup entry represents a stateful redstone edge. */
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

    /** Unit-head work runs once per candidate logical tick across fail-closed retries. */
    static boolean shouldApplyUnitHead(long appliedCandidateL, long candidateL) {
        return appliedCandidateL != candidateL;
    }

    /** Reference identity is intentional: a replaced container or head invalidates the prepared frontier. */
    static boolean preparedShapeStable(Object preparedContainer, Object currentContainer,
                                       Object preparedHead, Object currentHead) {
        return preparedContainer == currentContainer && preparedHead == currentHead;
    }
}

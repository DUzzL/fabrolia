package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.BlockEntitySleepDomains;
import com.axalotl.fabrolia.common.regions.HopperClockHeal;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Clock-domain coherence for Lithium's hopper search stamps (never-waking-hopper
 * fix, 2026-08-04; the defect writeup is {@link BlockEntitySleepDomains}).
 *
 * <p>Lithium 0.27 (MC 26.4) replaced the deadline-based one-tick sleep
 * ({@code SleepUntilTimeBlockEntityTickInvoker}, {@code sleepOnlyCurrentTick})
 * with a sleeping flag on the ticker wrapper that {@code setCooldown} clears
 * unconditionally. No wake deadline is stamped any more, so the stamp-side
 * override of {@code sleepOnlyCurrentTick} and its wake-side twin were removed
 * in the 26.4 port. One seam remains, merged onto vanilla
 * {@code HopperBlockEntity} at priority 1500 (after Lithium's 1000):
 * <ul>
 *   <li>{@link #fabrolia$onPushItemsTick}: at the head of every real hopper
 *       tick, clamp the three failed-search stamps
 *       ({@code collectItemEntityAttemptTime},
 *       {@code extract/insertInventoryEntityFailedSearchTime}) that a clock
 *       drop (island merge onto an older clock, async toggle) left in the
 *       hopper's FUTURE. A future stamp makes the shared movement tracker's
 *       "unchanged since stamp" shortcut swallow the single movement event a
 *       landing item ever emits; one tick later the refreshed stamp is past
 *       that event and the resting pile is invisible forever — the second
 *       forever-hole behind the farm report. Clamping to Lithium's own
 *       force-search sentinel costs one vanilla search, then the stamp
 *       re-anchors to the hopper's current timeline.</li>
 * </ul>
 *
 * <p>Gated in MixinCanceller ({@code !LITHIUM}): shadows Lithium-merged
 * members. The {@code @Shadow}s fail LOUDLY if Lithium's {@code block.hopper}
 * module is absent — deliberate, per the Task-#38 gating convention.
 */
@Mixin(value = HopperBlockEntity.class, priority = 1500)
public abstract class FabroliaLithiumHopperSleepMixin extends BlockEntity implements HopperClockHeal {

    protected FabroliaLithiumHopperSleepMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    // --- Lithium block.hopper failed-search stamps (merged onto the vanilla class)

    @Shadow(remap = false)
    private long collectItemEntityAttemptTime;

    @Shadow(remap = false)
    private long extractInventoryEntityFailedSearchTime;

    @Shadow(remap = false)
    private long insertInventoryEntityFailedSearchTime;

    @Override
    public void fabrolia$healSearchStamps(long evaluatorNow) {
        this.collectItemEntityAttemptTime =
                BlockEntitySleepDomains.healSearchStamp(this.collectItemEntityAttemptTime, evaluatorNow);
        this.extractInventoryEntityFailedSearchTime =
                BlockEntitySleepDomains.healSearchStamp(this.extractInventoryEntityFailedSearchTime, evaluatorNow);
        this.insertInventoryEntityFailedSearchTime =
                BlockEntitySleepDomains.healSearchStamp(this.insertInventoryEntityFailedSearchTime, evaluatorNow);
    }

    /**
     * Head of the real hopper tick, before vanilla stamps
     * {@code tickedGameTime} and before any Lithium tracker shortcut runs:
     * re-anchor future-residue search stamps against the same clock value
     * this tick is about to use.
     */
    @Inject(method = "pushItemsTick", at = @At("HEAD"))
    private static void fabrolia$onPushItemsTick(Level level, BlockPos pos, BlockState state,
                                                HopperBlockEntity blockEntity, CallbackInfo ci) {
        ((HopperClockHeal) blockEntity).fabrolia$healSearchStamps(level.getGameTime());
    }
}

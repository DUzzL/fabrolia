package com.axalotl.fabrolia.common.mixin.lithium;

import com.axalotl.fabrolia.common.regions.BlockEntitySleepDomains;
import com.axalotl.fabrolia.common.regions.HopperClockHeal;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Re-anchor Lithium's failed-search stamps when a hopper moves to an older clock. */
@Mixin(value = HopperBlockEntity.class, priority = 1500)
public abstract class FabroliaLithiumHopperSleepMixin implements HopperClockHeal {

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

package com.axalotl.fabrolia.common.mixin.timer;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.TimerClocks;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Timer clock fix (2026-11-01) — the defect write-up is on {@link TimerClocks}.
 * An entity's absolute timers are in the clock of its basis: the clock of the
 * thread that created it, W after a load, and the clock of each tick
 * ({@code commonTick} opens every entity tick). Saves write them in W.
 */
@Mixin(Entity.class)
public abstract class EntityTimerClockMixin implements TimerClocks.Stamped {

    @Shadow
    private EntityInLevelCallback levelCallback;

    @Unique
    private IslandRegistry.PIsland fabrolia$timerBasis = TimerClocks.currentBasis();

    @Override
    public IslandRegistry.PIsland fabrolia$timerBasis() {
        return this.fabrolia$timerBasis;
    }

    @Override
    public void fabrolia$setTimerBasis(IslandRegistry.PIsland basis) {
        this.fabrolia$timerBasis = basis;
    }

    @Override
    public void fabrolia$shiftTimers(long delta, boolean clamp) {
        TimerClocks.shiftEntity((Entity) (Object) this, delta, clamp);
    }

    @Inject(method = "commonTick", at = @At("HEAD"))
    private void fabrolia$timersOnTickClock(CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (self.level() instanceof ServerLevel level) {
            TimerClocks.ensureCurrent(this, level);
        }
    }

    /** An entity already in its level is loaded again by a {@code /data} write; chunk loads and dimension copies
     *  load before they are added. Nothing that a player saves is a timer. */
    @WrapMethod(method = "load")
    private void fabrolia$loadTimersInWall(ValueInput input, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        TimerClocks.load(this, this.levelCallback != EntityInLevelCallback.NULL && !(self instanceof Player)
                && self.level() instanceof ServerLevel level ? level : null, input, original);
    }

    @WrapMethod(method = "saveWithoutId")
    private void fabrolia$saveTimersInWall(ValueOutput output, Operation<Void> original) {
        Entity self = (Entity) (Object) this;
        long d = !(self instanceof Player) && self.level() instanceof ServerLevel level
                ? TimerClocks.toWallForSave(this, level) : 0L;
        TimerClocks.saveInWallTime(this, d, output, original);
    }
}

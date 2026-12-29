package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.FunctionPassMark;
import com.axalotl.fabrolia.common.regions.RestingEntities;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link FunctionPassMark} state and the entity's place in {@link RestingEntities}.
 * New entities owe a pass (vanilla passes them before their first tick). An
 * AtomicLong rather than a VarHandle on a mixin field: {@code @Unique} field
 * names may be remapped when merged.
 */
@Mixin(Entity.class)
public abstract class EntityFunctionPassMixin implements FunctionPassMark, RestingEntities.Rests {

    @Unique
    private final AtomicLong fabrolia$functionPass = new AtomicLong(FunctionPassMark.OWED);

    @Override
    public Claim fabrolia$claimFunctionPass(long passId) {
        return FunctionPassMark.claim(fabrolia$functionPass, passId);
    }

    @Override
    public Claim fabrolia$claimRestingPass(long passId) {
        return FunctionPassMark.claimResting(fabrolia$functionPass, passId);
    }

    @Override
    public void fabrolia$restingEnds() {
        FunctionPassMark.restingEnds(fabrolia$functionPass);
    }

    @Override
    public boolean fabrolia$functionPassOwed() {
        return fabrolia$functionPass.get() == FunctionPassMark.OWED;
    }

    @Override
    public void fabrolia$functionPassTick() {
        fabrolia$restingHead = Long.MIN_VALUE;
        fabrolia$functionPass.set(FunctionPassMark.OWED);
    }

    /** Written before the entity is listed anywhere. */
    @Unique
    private long fabrolia$visibleOrder;

    @Override
    public long fabrolia$visibleOrder() {
        return fabrolia$visibleOrder;
    }

    @Override
    public void fabrolia$visibleOrder(long number) {
        fabrolia$visibleOrder = number;
    }

    @Unique
    private long fabrolia$restingHead = Long.MIN_VALUE;

    @Override
    public long fabrolia$restingHead() {
        return fabrolia$restingHead;
    }

    @Override
    public void fabrolia$restingHead(long tick) {
        fabrolia$restingHead = tick;
    }

    @Unique
    private volatile RestingEntities.Spot fabrolia$restingSpot;

    @Override
    public RestingEntities.Spot fabrolia$restingSpot() {
        return fabrolia$restingSpot;
    }

    @Override
    public void fabrolia$restingSpot(RestingEntities.Spot spot) {
        fabrolia$restingSpot = spot;
    }
}

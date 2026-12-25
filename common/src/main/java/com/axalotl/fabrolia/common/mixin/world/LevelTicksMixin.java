package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.api.fastutil.Long2LongConcurrentHashMap;
import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.common.regions.CausalScheduledTickIndex;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandScheduledTicks;
import com.axalotl.fabrolia.common.regions.LevelTicksIslandAccess;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.ScheduledTickIslandAdmission;
import com.axalotl.fabrolia.common.regions.TickDomains;
import com.axalotl.fabrolia.common.regions.TickStripes;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTickAccess;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Queue;
import java.util.function.LongPredicate;

@Mixin(LevelTicks.class)
public abstract class LevelTicksMixin<T> implements LevelTickAccess<T>, LevelTicksIslandAccess<T> {
    @Shadow
    private final Long2ObjectMap<LevelChunkTicks<T>> allContainers = new Long2ObjectConcurrentHashMap<>();

    /** Keys indexed by region-grid cell so island units discover due containers per owned cell. */
    @Shadow
    private final Long2LongMap nextTickForContainer = Util.make(
            new Long2LongConcurrentHashMap(64, IslandScheduledTicks::scheduledTickCell),
            p_193262_ -> p_193262_.defaultReturnValue(Long.MAX_VALUE));

    @Shadow @Final private LongPredicate tickCheck;
    @Shadow @Final private Queue<ScheduledTick<T>> toRunThisTick;
    @Shadow @Final private List<ScheduledTick<T>> alreadyRunThisTick;

    @Unique
    private final TickStripes fabrolia$stripes = new TickStripes();

    @Unique
    private final IslandScheduledTicks.SliceRegistry fabrolia$sliceRegistry = new IslandScheduledTicks.SliceRegistry();

    @Override
    public Long2ObjectMap<LevelChunkTicks<T>> fabrolia$allContainers() {
        return this.allContainers;
    }

    @Override
    public Long2LongMap fabrolia$nextTickForContainer() {
        return this.nextTickForContainer;
    }

    @Override
    public LongPredicate fabrolia$tickCheck() {
        return this.tickCheck;
    }

    @Override
    public TickStripes fabrolia$tickStripes() {
        return fabrolia$stripes;
    }

    @Override
    public IslandScheduledTicks.SliceRegistry fabrolia$sliceRegistry() {
        return fabrolia$sliceRegistry;
    }

    @Override
    public Queue<ScheduledTick<T>> fabrolia$vanillaToRunThisTick() {
        return toRunThisTick;
    }

    @Override
    public List<ScheduledTick<T>> fabrolia$vanillaAlreadyRunThisTick() {
        return alreadyRunThisTick;
    }

    @WrapMethod(method = "addContainer")
    private void wrapAddContainer(ChunkPos pos, LevelChunkTicks<@NotNull T> container, Operation<Void> original) {
        long chunkKey = pos.pack();
        fabrolia$stripes.lock(chunkKey);
        try {
            original.call(pos, container);
            // Tag containers registering inside island territory onto the island clock immediately.
            RegionizedServer rsInstall = RegionScheduler.forTicksInstance((LevelTicks<T>) (Object) this);
            if (rsInstall != null) {
                TickDomains.onContainerInstalled(rsInstall.level, chunkKey, container);
            }
        } finally {
            fabrolia$stripes.unlock(chunkKey);
        }
    }

    @WrapMethod(method = "removeContainer")
    private void wrapRemoveContainer(ChunkPos pos, Operation<Void> original) {
        long chunkKey = pos.pack();
        fabrolia$stripes.lock(chunkKey);
        try {
            original.call(pos);
        } finally {
            fabrolia$stripes.unlock(chunkKey);
        }
    }

    /**
     * Serializes clock-domain rebasing and insertion under the chunk's lane stripe (shared with all
     * container retags) so concurrent schedules cannot corrupt the container or land on a stale clock basis.
     */
    @WrapMethod(method = "schedule")
    private void fabrolia$syncSchedule(ScheduledTick<T> tick, Operation<Void> original) {
        // Rebase and insert atomically under the stripe; rebaseScheduledTick's collapse path may re-enter it.
        long chunkKey = ChunkPos.pack(tick.pos());
        fabrolia$stripes.lock(chunkKey);
        try {
            tick = IslandCommands.rebaseScheduledTick((LevelTicks<T>) (Object) this, tick);
            if (ScheduledTickIslandAdmission.requiresPulseCoherence(tick.type())) {
                LevelChunkTicks<T> container = allContainers.get(ChunkPos.pack(tick.pos()));
                if (container != null) {
                    // Publish before insertion so the collector never observes an admitted tick without the hint.
                    ((CausalScheduledTickIndex) (Object) container).fabrolia$markPulseSensitiveTick();
                }
            }
            original.call(tick);
        } finally {
            fabrolia$stripes.unlock(chunkKey);
        }
    }

    /**
     * Consults the active island slice's collected set because island slices bypass vanilla's
     * {@code toRunThisTickSet}, preventing duplicate schedules; falls through to vanilla outside slices.
     */
    @Inject(method = "willTickThisTick", at = @At("HEAD"), cancellable = true)
    private void fabrolia$willTickThisTickSliceAware(BlockPos pos, T type, CallbackInfoReturnable<Boolean> cir) {
        Boolean collected = IslandScheduledTicks.willTickCollected((LevelTicks<T>) (Object) this, pos, type);
        if (collected != null) {
            cir.setReturnValue(collected);
        }
    }

    /** Clears every active slice replica together with vanilla state in one visibility cut. */
    @WrapMethod(method = "clearArea")
    private void fabrolia$clearSliceArea(BoundingBox box, Operation<Void> original) {
        IslandScheduledTicks.clearCollectedArea((LevelTicks<?>) (Object) this, box, () -> original.call(box));
    }

    /** Replicates vanilla {@code copyAreaFrom} while also snapshotting active custom slices; skips {@code original}. */
    @SuppressWarnings("unchecked")
    @WrapMethod(method = "copyAreaFrom")
    private void fabrolia$copySliceAreaFrom(LevelTicks<T> source, BoundingBox box, Vec3i offset,
                                            Operation<Void> original) {
        IslandScheduledTicks.copyCollectedAreaFrom((LevelTicks<T>) (Object) this, source, box, offset);
    }
}

package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

import java.util.List;
import java.util.Queue;
import java.util.function.LongPredicate;

/** Duck installed by {@code LevelTicksMixin} exposing concurrent scheduler state to {@link IslandScheduledTicks}. */
public interface LevelTicksIslandAccess<T> {

    Long2ObjectMap<LevelChunkTicks<T>> fabrolia$allContainers();

    Long2LongMap fabrolia$nextTickForContainer();

    LongPredicate fabrolia$tickCheck();

    /** Structural lock striped by region cell; rebases take the same stripe as schedule/add/remove. */
    TickStripes fabrolia$tickStripes();

    /** Visibility domain for collected slices (read: publish/detach/retire; write: clear/copy). */
    IslandScheduledTicks.SliceRegistry fabrolia$sliceRegistry();

    /** Vanilla private in-flight queues, read only while {@code copyAreaFrom} holds the scheduler cut. */
    Queue<ScheduledTick<T>> fabrolia$vanillaToRunThisTick();

    List<ScheduledTick<T>> fabrolia$vanillaAlreadyRunThisTick();

    /** Resolves a source tag's clock; an unregistered vanilla scheduler has only a WALL clock. */
    default long fabrolia$clockNow(long island) {
        RegionizedServer rs = RegionScheduler.forTicksInstance((LevelTicks<?>) this);
        if (rs != null) return TickDomains.resolveNow(rs.level, island);
        if (island == FabroliaTickDomain.WALL) return 0L;
        throw new IllegalStateException("island-tagged ticks have no registered clock: " + island);
    }
}

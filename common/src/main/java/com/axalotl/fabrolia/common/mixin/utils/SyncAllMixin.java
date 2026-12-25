package com.axalotl.fabrolia.common.mixin.utils;

import net.minecraft.server.players.SleepStatus;
import net.minecraft.util.profiling.ActiveProfiler;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.monster.warden.AngerManagement;
import net.minecraft.world.level.gameevent.EuclideanGameEventListenerRegistry;
import net.minecraft.world.level.lighting.DynamicGraphMinFixedPoint;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.spongepowered.asm.mixin.Mixin;

// Keep SectionStorage, PoiSection and SimpleCriterionTrigger out: they have their own guards, and blanket
// monitors there deadlocked Main against workers.
@Mixin(value = {
        // Required for Lithium's tick_scheduler (cached nextTickQueue + bucket tree + allTicks).
        LevelChunkTicks.class,
        // Load-bearing for PoiDistanceTrackerMixin deferral drain and off-Main ticket tracker entry.
        DynamicGraphMinFixedPoint.class,
        // Owner-side mutators only; SynchronisePlugin exempts stale-tolerant reads and owner-routed stop().
        PathNavigation.class,
        EuclideanGameEventListenerRegistry.class,
        AngerManagement.class,
        ActiveProfiler.class,
        // Leaf counters updated concurrently by Main and island workers.
        SleepStatus.class,
})
public class SyncAllMixin {
}

package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.utils.FabroliaPoiTracker;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.server.level.SectionTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Defers {@code SectionTracker.update} notifications into the village-distance graph so lock
 * order stays acyclic ({@code tracker -> storage} and {@code section -> storage}, never
 * {@code * -> tracker}).
 *
 * <p>Producers only acquire the leaf {@code fabrolia$pending} monitor. Draining snapshots and
 * clears pending positions under {@code fabrolia$pending}, releases it before any source read,
 * and recomputes {@code getLevelFromSource} + {@code update} atomically under {@code this} so a
 * stale level cannot overwrite a newer converged value.
 */
@Mixin(targets = "net.minecraft.world.entity.ai.village.poi.PoiManager$DistanceTracker")
public abstract class PoiDistanceTrackerMixin extends SectionTracker implements FabroliaPoiTracker {

    // Dummy super-call required by javac so superclass methods update/getLevelFromSource are reachable.
    protected PoiDistanceTrackerMixin(int levelCount, int expectedUpdates, int expectedLevels) {
        super(levelCount, expectedUpdates, expectedLevels);
    }

    /** Dirty sections awaiting drain, in insertion order; levels are recomputed at drain time. */
    @Unique
    private final LongLinkedOpenHashSet fabrolia$pending = new LongLinkedOpenHashSet();

    @Override
    public void fabrolia$enqueueTrackerUpdate(long sectionPos) {
        synchronized (this.fabrolia$pending) {
            this.fabrolia$pending.add(sectionPos);
        }
    }

    @Override
    public void fabrolia$drainTrackerUpdates() {
        synchronized (this) {
            final long[] batch;
            synchronized (this.fabrolia$pending) {
                if (this.fabrolia$pending.isEmpty()) {
                    return;
                }
                batch = this.fabrolia$pending.toLongArray();
                this.fabrolia$pending.clear();
            }
            // No pending-set lock may survive into a source read: a POI section
            // can enqueue while holding its own monitor.
            for (long sectionPos : batch) {
                this.update(sectionPos, this.getLevelFromSource(sectionPos), false);
            }
        }
    }
}

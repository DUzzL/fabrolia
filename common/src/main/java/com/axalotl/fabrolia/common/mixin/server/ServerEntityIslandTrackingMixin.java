package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.IslandTrackedEntityAccess;
import com.axalotl.fabrolia.common.regions.ServerEntityTrackerAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** Routes the state-publication half of entity tracking onto island L. */
@Mixin(ServerEntity.class)
public abstract class ServerEntityIslandTrackingMixin implements ServerEntityTrackerAccess {

    @Shadow @Final private Entity entity;
    @Shadow @Final private ServerEntity.Synchronizer synchronizer;

    /** Set before the tracker is published; null for a ServerEntity that no tracker created. */
    @Unique
    private IslandTrackedEntityAccess fabrolia$boundTracker;

    @Override
    public void fabrolia$bindTracker(IslandTrackedEntityAccess tracker) {
        this.fabrolia$boundTracker = tracker;
    }

    @Override
    public Object fabrolia$tracker() {
        IslandTrackedEntityAccess tracker = this.fabrolia$boundTracker;
        return tracker != null ? tracker : this.synchronizer;
    }

    @WrapMethod(method = "sendChanges")
    private void fabrolia$routeAutonomousEntityPublication(Operation<Void> original) {
        // The exact ChunkMap.TrackedEntity instance, also when a mod wraps the
        // synchronizer. Main publication, island publication and pairing teardown
        // all share its monitor, so a venue transition cannot overlap two
        // ServerEntity state machines (tickCount/codec/lastSent/dirty clears).
        Object tracker = this.fabrolia$tracker();
        synchronized (tracker) {
            switch (IslandEntityTracking.route(tracker, this.entity)) {
                case MAIN -> {
                    if (!IslandEntityTracking.beginMainPublication(tracker, this.entity)) {
                        IslandEntityTracking.deferDuplicateMainPublication(tracker);
                        break;
                    }
                    original.call();
                    if (tracker instanceof IslandTrackedEntityAccess tracked) {
                        tracked.fabrolia$markIslandTrackingPublished();
                    }
                    IslandEntityTracking.commitPendingPairingsAfterMain(tracker);
                    IslandEntityTracking.finishMainPublication(tracker);
                }
                case ISLAND, DROP -> {
                    // ISLAND is published at the island tail; DROP is a stale
                    // tracker or an active tracker without any recipient.
                }
            }
        }
    }
}

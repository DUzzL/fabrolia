package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.regions.IslandEntityTracking;
import com.axalotl.fabrolia.common.regions.IslandTrackedEntityAccess;
import com.axalotl.fabrolia.common.regions.ServerEntityTrackingAccess;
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
public abstract class ServerEntityIslandTrackingMixin implements ServerEntityTrackingAccess {

    @Shadow @Final private Entity entity;
    @Shadow @Final private ServerEntity.Synchronizer synchronizer;

    // Polymer decorates the packet sink. It must still receive every vanilla send,
    // but the enclosing tracker owns publication, pairing and retirement.
    @Unique private volatile IslandTrackedEntityAccess fabrolia$publicationTracker;

    @Override
    public void fabrolia$bindPublicationTracker(IslandTrackedEntityAccess tracker) {
        this.fabrolia$publicationTracker = tracker;
    }

    @Override
    public Object fabrolia$publicationOwner() {
        IslandTrackedEntityAccess tracker = this.fabrolia$publicationTracker;
        return tracker != null ? tracker : this.synchronizer;
    }

    @WrapMethod(method = "sendChanges")
    private void fabrolia$routeAutonomousEntityPublication(Operation<Void> original) {
        Object owner = fabrolia$publicationOwner();
        synchronized (owner) {
            switch (IslandEntityTracking.route(owner, this.entity)) {
                case MAIN -> {
                    if (!IslandEntityTracking.beginMainPublication(owner, this.entity)) {
                        IslandEntityTracking.deferDuplicateMainPublication(owner);
                        break;
                    }
                    original.call();
                    if (owner instanceof IslandTrackedEntityAccess tracker) {
                        tracker.fabrolia$markIslandTrackingPublished();
                    }
                    IslandEntityTracking.commitPendingPairingsAfterMain(owner);
                    IslandEntityTracking.finishMainPublication(owner);
                }
                case ISLAND, DROP -> {
                    // ISLAND is published at the island tail; DROP is a stale
                    // tracker or an active tracker without any recipient.
                }
            }
        }
    }
}

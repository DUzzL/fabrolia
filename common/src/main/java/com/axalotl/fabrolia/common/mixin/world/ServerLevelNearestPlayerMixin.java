package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.parallelised.utils.PlayerChunkIndex;
import com.axalotl.fabrolia.common.regions.EndArrivalSavedData;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.VmpTrackerIndexApply;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.player.Player;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Per-tick {@link PlayerChunkIndex} lookup. */
@Mixin(value = ServerLevel.class, priority = 900)
public abstract class ServerLevelNearestPlayerMixin {

    @Shadow public abstract List<ServerPlayer> players();

    @Inject(method = "tick", at = @At("HEAD"))
    private void fabrolia$rebuildPlayerIndex(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        RegionScheduler.runSuccessBodyIfHealthy(() -> {
            ServerLevel level = (ServerLevel) (Object) this;
            PlayerChunkIndex.rebuild(level);
            VmpTrackerIndexApply.scheduleFor(level);
            RegionizedServer rs = RegionScheduler.forLevel(level);
            if (rs != null) {
                // Lazy dimension runtimes must restore saved arrivals before ticking.
                EndArrivalSavedData.restoreInto(rs);
                rs.onLevelTickStart();
                rs.evictIdleRegions();
                rs.rebuildIslandsIfDirty();
            }
        });
        // Fence-free MAIN_SYNC safe point outside the entity phase (async levels only).
        RegionizedServer rs = RegionScheduler.forLevel((ServerLevel) (Object) this);
        if (rs != null && rs.asyncActive) {
            if (IslandCommands.hasRoutedPending()) {
                IslandCommands.drainRoutedBatch();
            }
            RegionScheduler.drainMainSyncOutOfPhase();
            if (IslandCommands.hasRoutedPending()) {
                IslandCommands.drainRoutedBatch();
            }
        }
    }

    /** EntityGetter#getNearestPlayer — base of predicate-variant chains including unbounded checkDespawn. */
    @SuppressWarnings("unused")
    public @Nullable Player getNearestPlayer(double x, double y, double z, double maxDistance,
                                             @Nullable Predicate<Entity> predicate) {
        // Unbounded queries use live membership rather than the HEAD snapshot.
        if (maxDistance < 0) return PlayerChunkIndex.nearestUnbounded(this.players(), x, y, z, predicate);
        ServerLevel self = (ServerLevel) (Object) this;
        PlayerChunkIndex idx = PlayerChunkIndex.usable(self);
        if (idx != null) {
            return idx.nearestPlayer(x, y, z, maxDistance, predicate);
        }
        // Vanilla's loop, unchanged.
        double best = -1.0;
        Player result = null;
        for (Player player : this.players()) {
            if (predicate == null || predicate.test(player)) {
                double d = player.distanceToSqr(x, y, z);
                if (d < maxDistance * maxDistance && (best == -1.0 || d < best)) {
                    best = d;
                    result = player;
                }
            }
        }
        return result;
    }

    /** ServerEntityGetter#getNearestEntity — funnel for TargetingConditions variants. */
    @SuppressWarnings({"unused", "unchecked"})
    public <T extends LivingEntity> @Nullable T getNearestEntity(List<? extends T> entities,
                                                                 TargetingConditions conditions,
                                                                 @Nullable LivingEntity source,
                                                                 double x, double y, double z) {
        ServerLevel self = (ServerLevel) (Object) this;
        if (entities == this.players()) {
            double range = ((TargetingConditionsAccessor) conditions).fabrolia$range();
            PlayerChunkIndex idx;
            if (range > 0.0 && (idx = PlayerChunkIndex.usable(self)) != null) {
                ServerPlayer result = idx.nearestPlayer(self, conditions, source, range, x, y, z);
                return (T) result;
            }
        }
        // Vanilla's loop, unchanged.
        double best = -1.0;
        T result = null;
        for (T t : entities) {
            if (conditions.test(self, source, t)) {
                double d = t.distanceToSqr(x, y, z);
                if (best == -1.0 || d < best) {
                    best = d;
                    result = t;
                }
            }
        }
        return result;
    }
}

package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.server.DistanceManagerAccessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.world.entity.Entity;

/** An optional positive hint. A stale hint always falls back to vanilla's live per-tracker decision. */
public final class MainTrackerSkip {
    public interface Access {
        Proof fabrolia$mainTrackerProof();
        void fabrolia$mainTrackerProof(Proof proof);
    }

    /** Shared by every tracker proved under one owner's claim against one completed simulation wave. */
    record Basis(IslandRegistry.PIsland owner, RegionizedServer runtime, MinecraftServer server,
                 long generation, CompletedSimulationView simulation, CompletedChunkLevels levels) {
        boolean current() {
            return simulation.fabrolia$completedLevels() == levels;
        }
    }

    public static final class Proof {
        volatile Basis basis;

        public boolean allows(IslandRegistry.PIsland owner, int state) {
            return allows(owner, state, RegionScheduler.activeTrackingGeneration());
        }

        boolean allows(IslandRegistry.PIsland owner, int state, long generation) {
            Basis known = basis;
            return known != null && known.owner == owner && !owner.retired
                    && generation != 0L && known.generation == generation
                    && state == IslandTrackedEntityAccess.TRACKING_ACTIVE && known.runtime.asyncActive
                    && !known.runtime.trackingTopologyTransitionOpenOnMain()
                    && !EntityTickLease.anyArrivalPending() && known.current()
                    && RegionalPlayerEntityTicksV2.isPhysicalServerThread(known.server);
        }
    }

    private static final ClassValue<Boolean> NATIVE_POSE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("chunkPosition").getDeclaringClass() == Entity.class
                        && type.getMethod("level").getDeclaringClass() == Entity.class
                        && type.getMethod("getVehicle").getDeclaringClass() == Entity.class
                        && type.getMethod("getRootVehicle").getDeclaringClass() == Entity.class;
            } catch (NoSuchMethodException impossible) {
                throw new AssertionError(impossible);
            }
        }
    };

    private MainTrackerSkip() {}

    /** An owner calls this only after revalidating the exact tracker, before any publication callback. */
    static void prove(IslandTrackedEntityAccess tracker, Entity entity,
                      RegionizedServer runtime, IslandRegistry.PIsland owner) {
        if (!(tracker instanceof Access tracked) || !(entity instanceof Access subject)) return;
        Proof proof = tracked.fabrolia$mainTrackerProof();
        if (proof != null && subject.fabrolia$mainTrackerProof() != proof) return;
        Basis previous = proof == null ? null : proof.basis;
        if (previous != null && previous == owner.mainTrackerBasis && previous.current()) return;
        if (!NATIVE_POSE.get(entity.getClass()) || entity.getVehicle() != null
                || !entity.getPassengers().isEmpty() || entity.getRootVehicle() != entity) return;
        Basis basis = owner.mainTrackerBasis;
        if (basis == null || basis.runtime != runtime || !basis.current()) {
            var manager = runtime.level.getChunkSource().chunkMap.getDistanceManager();
            var simulation = ((DistanceManagerAccessor) manager).fabrolia$simulationChunkTracker();
            if (!(simulation instanceof CompletedSimulationView view)) return;
            basis = new Basis(owner, runtime, runtime.level.getServer(),
                    RegionScheduler.activeTrackingGeneration(), view, view.fabrolia$completedLevels());
            owner.mainTrackerBasis = basis;
        }
        if (!ChunkLevel.isEntityTicking(basis.levels.get(entity.chunkPosition().pack()))) return;
        if (proof == null) {
            invalidate(subject.fabrolia$mainTrackerProof());
            proof = new Proof();
            subject.fabrolia$mainTrackerProof(proof);
            tracked.fabrolia$mainTrackerProof(proof);
        }
        proof.basis = basis;
    }

    public static void invalidate(Entity entity) {
        if (!(entity instanceof Access subject)) return;
        Proof proof = subject.fabrolia$mainTrackerProof();
        if (proof != null) proof.basis = null;
    }

    public static void invalidate(Proof proof) {
        if (proof != null) proof.basis = null;
    }
}

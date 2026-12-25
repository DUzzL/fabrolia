package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.function.Consumer;

/**
 * Duck on {@code ChunkMap.TrackedEntity} for Fabrolia's VMP tracker tick.
 * The pre-pass writes each tick's position snapshot once before viewer passes read it.
 */
public interface TrackedEntityPassAccess {

    /** Updates position snapshot, {@code lastSectionPos}, and {@code sectionPosChanged}; returns true if moved. */
    boolean fabrolia$passSnapshot(boolean areaChunkChanged);

    boolean fabrolia$passMoved();

    /** True iff vanilla {@code updatePlayer} matches current pairing, tracker is live, and nothing is staged. */
    boolean fabrolia$passPairingCurrent(ServerPlayer viewer, Vec3 viewerPos, int viewDistance);

    /** True iff {@code removePlayer(viewer)} is a no-op (unpaired and nothing staged). */
    boolean fabrolia$passAbsentAndIdle(ServerPlayer viewer);

    int fabrolia$islandTrackingStateRelaxed();

    /** If no membership is staged or committing, feeds every current viewer to {@code viewerSink} and returns true. */
    boolean fabrolia$passViewersSettled(Consumer<ServerPlayer> viewerSink);

    void fabrolia$markVmpRemoved();

    boolean fabrolia$vmpRemoved();

    /** 1-based slot in the dense area-index mirror, 0 when absent (index lock). */
    int fabrolia$denseSlot();

    void fabrolia$setDenseSlot(int slot);
}

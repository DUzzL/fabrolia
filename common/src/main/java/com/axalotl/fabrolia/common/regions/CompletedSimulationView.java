package com.axalotl.fabrolia.common.regions;

/**
 * Duck on {@code SimulationChunkTracker} exposing immutable simulation levels from the last
 * completed propagation wave ({@link CompletedChunkLevels}).
 *
 * <p>During a propagation wave, {@code setLevel} transiently removes entries at level >= 33;
 * concurrent worker reads of the live map would see a simulated chunk drop out for one tick and
 * tear contraptions across chunk borders. Republished under the mutation monitor at
 * {@code runAllUpdates} return so every reader observes only completed waves.
 */
public interface CompletedSimulationView {

    /** Simulation level from the last completed wave; 33 (not simulated) when absent. */
    int fabrolia$completedLevel(long chunkPos);

    CompletedChunkLevels fabrolia$completedLevels();
}

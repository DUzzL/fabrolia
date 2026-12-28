package com.axalotl.fabrolia.common.regions;

/** Entity-manager visibility publication when Main already holds the level's claims. */
public interface EntityVisibilityTransitions {
    void fabrolia$publishPendingVisibility(RegionizedServer runtime);
}

package com.axalotl.fabrolia.common.regions;

/** Tells Main whether {@code GameTestTicker.tick()} has live tests to run. */
public interface GameTestTickerAccess {
    boolean fabrolia$hasRunningTests();
}

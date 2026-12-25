package com.axalotl.fabrolia.common.regions;

/** Wall-epoch memo carried per daylight detector block entity ({@code DaylightDetectorBlockMixin});
 *  must be per-detector rather than per-thread so one detector does not consume the epoch for others. */
public interface DetectorEpochHolder {
    long fabrolia$lastDetectorEpoch();
    void fabrolia$setDetectorEpoch(long e);
}

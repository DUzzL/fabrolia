package com.axalotl.fabrolia.common.parallelised.utils;

/** Optional {@code ServerLevel} duck (Lithium compat) for sweeping leaked navigation listeners. */
public interface FabroliaNavAudit {
    void fabrolia$sweepNavLeaks();
}

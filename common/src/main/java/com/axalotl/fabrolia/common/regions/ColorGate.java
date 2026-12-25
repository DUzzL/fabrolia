package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;

/**
 * Color-DAG scheduling gate for cross-border region ordering.
 *
 * <p>A region of color C may be claimed for epoch E only after every existing lower-color neighbor
 * (8-neighborhood) in the same domain has completed epoch E. {@link #markDone} re-arms higher-color
 * neighbors after the volatile done-write for liveness.
 *
 * <p>The accepted dispatch/entity decision is also the queue phase cutoff: once a grouped region's
 * entity phase commits (or an ungrouped region passes the cutoff), later admissions belong to E+1.
 */
public final class ColorGate {

    private ColorGate() {}

    private static long key(int rx, int rz) {
        return (rx & 0xFFFFFFFFL) | ((rz & 0xFFFFFFFFL) << 32);
    }

    /**
     * Whether {@code r} may be claimed now under the color DAG. Compares epochs only within
     * {@code r}'s own domain (island separation guarantees no same-tick causal chain across domains).
     */
    public static boolean eligible(Region r, RegionizedServer rs) {
        if (rs == null) {
            return false;
        }
        EpochDomain d = r.domain;
        if (d == null) {
            return false;
        }
        long epoch = d.epoch;
        // Post-CAS stale-precheck guard paired with Region's DONE_SEAL handshake.
        if (r.doneEpoch >= epoch || r.hasSealedDone(epoch)) {
            return false;
        }
        // Once the entity body commits, late queue admissions belong to E+1.
        if (r.entityEpoch >= epoch) {
            return false;
        }
        // Checked before the color-0 shortcut so island regions cannot be claimed outside their unit window.
        if (!inUnitWindow(r, rs)) {
            return false;
        }
        if (!FabroliaConfig.useRegionColorGate() || r.color == 0) {
            return true;
        }
        ThreadedRegionizer reg = rs.regionizer();
        int rx = (int) r.gridKey;
        int rz = (int) (r.gridKey >>> 32);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int nColor = ((rx + dx) & 1) | (((rz + dz) & 1) << 1);
                if (nColor >= r.color) {
                    continue;
                }
                Region n = reg.peekByGridKey(key(rx + dx, rz + dz));
                if (n != null && n.state() == RegionState.ACTIVE
                        && n.domain == d && n.doneEpoch < epoch) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * While async is live, an island-owned region's queue may only drain during its unit's
     * entity-phase window (grouped for the current epoch, not yet done); other unit segments hold
     * only the island claim. Global-domain gap regions and sync mode are unaffected.
     */
    public static boolean inUnitWindow(Region r, RegionizedServer rs) {
        if (!rs.asyncActive) {
            return true;
        }
        EpochDomain d = r.domain;
        if (d == null || d.owner == null) {
            return true;
        }
        long e = d.epoch;
        return r.groupedEpoch == e && r.doneEpoch < e;
    }

    /** Idempotent completion attempt: publishes done and re-arms dependents if quiescent. */
    public static boolean tryMarkDone(Region r, RegionizedServer rs) {
        return tryMarkDone(r, rs, true);
    }

    /** {@code wakeOnPush=false} lets bulk dispatch sweeps issue one wake after all pushes. */
    public static boolean tryMarkDone(Region r, RegionizedServer rs, boolean wakeOnPush) {
        if (RegionScheduler.isActive()) {
            RegionScheduler.throwWorkerFailureIfAny();
        }
        if (rs == null) {
            return false;
        }
        EpochDomain d = r.domain;
        if (d == null) return false;
        long epoch = d.epoch;
        boolean published = publishDoneIfQuiescent(r, d, epoch, true,
                rs.isQueueOnlyEntityEpoch(d, epoch));
        if (published) {
            rearmDependents(r, rs, d, epoch, wakeOnPush);
        }
        return r.hasSealedDone(epoch);
    }

    /** Dispatch-transaction sweep: publishes done without pushing dependents (non-allocating). */
    static boolean tryMarkDoneWithoutPush(Region r, RegionizedServer rs) {
        if (rs == null) return false;
        EpochDomain d = r.domain;
        if (d == null) return false;
        long epoch = d.epoch;
        publishDoneIfQuiescent(r, d, epoch, true,
                rs.isQueueOnlyEntityEpoch(d, epoch));
        return r.hasSealedDone(epoch);
    }

    /** Wedge forensics: which lower-color neighbors hold {@code r} back. */
    public static String diagnose(Region r, RegionizedServer rs) {
        EpochDomain d = r.domain;
        long epoch = d.epoch;
        ThreadedRegionizer reg = rs.regionizer();
        int rx = (int) r.gridKey;
        int rz = (int) (r.gridKey >>> 32);
        StringBuilder sb = new StringBuilder(128);
        sb.append("region key=").append(Long.toHexString(r.gridKey))
          .append(" color=").append(r.color)
          .append(" epoch=").append(epoch)
          .append(" dispatched=").append(d.dispatchedEpoch)
          .append(" blockers:");
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nColor = ((rx + dx) & 1) | (((rz + dz) & 1) << 1);
                if (nColor >= r.color) continue;
                Region n = reg.peekByGridKey(key(rx + dx, rz + dz));
                if (n != null && n.state() == RegionState.ACTIVE
                        && n.domain == d && n.doneEpoch < epoch) {
                    sb.append(" [key=").append(Long.toHexString(n.gridKey))
                      .append(" c=").append(n.color)
                      .append(" done=").append(n.doneEpoch)
                      .append(" grouped=").append(n.groupedEpoch)
                      .append(" entity=").append(n.entityEpoch)
                      .append(" q=").append(n.queue().size())
                      .append(" claimed=").append(n.currentWorker() != null)
                      .append(" ents=").append(n.entityCount.get()).append(']');
                }
            }
        }
        return sb.toString();
    }

    /** Unconditional done (dispatch sweep for no-work regions). */
    public static void markDone(Region r, RegionizedServer rs) {
        markDone(r, rs, true);
    }

    public static void markDone(Region r, RegionizedServer rs, boolean wakeOnPush) {
        if (RegionScheduler.isActive()) {
            RegionScheduler.throwWorkerFailureIfAny();
        }
        if (rs == null) {
            return;
        }
        EpochDomain d = r.domain;
        if (d == null) return;
        long epoch = d.epoch;
        if (!publishDoneIfQuiescent(r, d, epoch, false,
                rs.isQueueOnlyEntityEpoch(d, epoch))) return;
        rearmDependents(r, rs, d, epoch, wakeOnPush);
    }

    /**
     * Linearizes queue admission, region claims, and done publication under {@code admissionLock}.
     * {@code DONE_SEAL} closes the CAS word before the authoritative second validation.
     */
    static boolean publishDoneIfQuiescent(
            Region r, EpochDomain expectedDomain, long epoch,
            boolean requireDispatchedDecision,
            boolean exactQueueOnlyEntityEpoch) {
        boolean published = false;
        Throwable failure = null;
        synchronized (r.admissionLock) {
            if (r.hasSealedDone(epoch)
                    || !doneInputsValid(r, expectedDomain, epoch,
                            requireDispatchedDecision,
                            exactQueueOnlyEntityEpoch)
                    || !r.tryBeginDoneSeal(epoch)) {
                return false;
            }
            try {
                // Authoritative second check after CAS(null -> DONE_SEAL).
                if (doneInputsValid(r, expectedDomain, epoch,
                        requireDispatchedDecision,
                        exactQueueOnlyEntityEpoch)) {
                    if (RegionScheduler.isActive()) {
                        RegionScheduler.commitSuccessIfHealthy(
                                () -> r.commitDoneSeal(expectedDomain, epoch));
                    } else {
                        r.commitDoneSeal(expectedDomain, epoch);
                    }
                    published = true;
                }
            } catch (Throwable completionFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        completionFailure);
            } finally {
                try {
                    r.releaseDoneSeal();
                } catch (Throwable releaseFailure) {
                    failure = RegionScheduler.publishFatalAndSelectWinner(
                            FailStops.mergeFailureCapped(failure, releaseFailure));
                }
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return published;
    }

    private static boolean doneInputsValid(
            Region r, EpochDomain expectedDomain, long epoch,
            boolean requireDispatchedDecision,
            boolean exactQueueOnlyEntityEpoch) {
        if (r.domain != expectedDomain || expectedDomain.epoch != epoch) {
            return false;
        }
        boolean dispatched = expectedDomain.dispatchedEpoch == epoch;
        if (requireDispatchedDecision && !dispatched) {
            return false;
        }
        boolean grouped = r.groupedEpoch == epoch;
        // Grouped participant whose entity body committed: retained queue work belongs to E+1.
        if (requireDispatchedDecision && dispatched
                && grouped && r.entityEpoch >= epoch) {
            return true;
        }
        // Ungrouped island region: retained queue work drains in the next unit (global lane excluded
        // because Main may await a future queued there in this tick).
        if (requireDispatchedDecision && dispatched
                && !grouped && expectedDomain.owner != null) {
            return true;
        }
        if (!r.queue().isEmpty()) {
            return false;
        }
        if (!requireDispatchedDecision) {
            return true;
        }
        // Exact-player queue-only groups owe no entity body, so the token applies only after the empty-queue check.
        return !grouped || r.entityEpoch >= epoch
                || exactQueueOnlyEntityEpoch;
    }

    private static void rearmDependents(
            Region r, RegionizedServer rs, EpochDomain source, long epoch, boolean wakeOnPush) {
        // Domain-agnostic: checks on each neighbor evaluate in the neighbor's own domain.
        if (!FabroliaConfig.useRegionColorGate()) {
            return;
        }
        ThreadedRegionizer reg = rs.regionizer();
        int rx = (int) r.gridKey;
        int rz = (int) (r.gridKey >>> 32);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (RegionScheduler.isActive()) {
                    RegionScheduler.throwWorkerFailureIfAny();
                }
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int nColor = ((rx + dx) & 1) | (((rz + dz) & 1) << 1);
                if (nColor <= r.color) {
                    continue;
                }
                Region n = reg.peekByGridKey(key(rx + dx, rz + dz));
                if (n == null || n.state() != RegionState.ACTIVE) {
                    continue;
                }
                if (!n.queue().isEmpty()) {
                    if (RegionScheduler.tryRearmReady(n, source, epoch) && wakeOnPush) RegionScheduler.wakeWorkers(1);
                }
            }
        }
    }
}

package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * Overworld<->Nether island linking and deadline-anchor cadence coupling.
 *
 * <p>On rebuild (inside the rebuilding level's quiesce window), populated Overworld cells are projected
 * via {@link CrossDimProjection} using live {@link DimensionType#getTeleportationScale} and intersected
 * with Nether islands. Links form immediately and drop after {@link #UNLINK_GRACE_TICKS} wall ticks of
 * absence. Coupled members share one deadline anchor (clamped to {@code now} so overdue members do not
 * pull partners into the past) and one lower-TPS-wins rate, while keeping independent {@code logicalTick}
 * clocks. Coherent pins and local sprints suspend coupling. The End is excluded.
 *
 * <p>Main-confined except volatile {@code PIsland.crossDimCoupling} and {@link Coupling#sharedTargetNanos}.
 * Partner claims are try-CAS'd in fixed dimension+id order (backing out on contention, retried in
 * {@link #mainTick}); every anchor write bumps {@code pacingGen} so stale pacer entries go inert.
 */
public final class CrossDimLinks {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-CrossDim");

    private CrossDimLinks() {}

    static final String SUPPORTED_PAIR = "minecraft:overworld=minecraft:the_nether";
    static final long UNLINK_GRACE_TICKS = 100;

    /**
     * Published via {@code PIsland.crossDimCoupling}; members share one anchor and rate while clocks stay per-island.
     */
    public static final class Coupling {
        /** Shared pacing target (nanos/tick), lower-TPS-wins, refreshed on Main; 0 = unresolved. */
        public volatile long sharedTargetNanos;
        /** Fixed global order (Overworld first, then id); never mutated after publication. */
        final ArrayList<IslandRegistry.PIsland> members = new ArrayList<>(2);
        boolean anchored;
    }

    /** Observed Overworld<->Nether island intersection with hysteresis. */
    static final class Link {
        IslandRegistry.PIsland ow;
        IslandRegistry.PIsland nether;
        /** Cell snapshots at last intersection for lineage voting across retirement. */
        final LongOpenHashSet owCells = new LongOpenHashSet(8);
        final LongOpenHashSet netherCells = new LongOpenHashSet(8);
        final LongOpenHashSet sharedCells = new LongOpenHashSet(4);
        long linkedAtWall;
        long lastIntersectWall;

        Link(IslandRegistry.PIsland ow, IslandRegistry.PIsland nether, long wallNow) {
            this.ow = ow;
            this.nether = nether;
            this.linkedAtWall = wallNow;
            this.lastIntersectWall = wallNow;
        }
    }

    private static final ArrayList<Link> LINKS = new ArrayList<>(2);
    private static final ArrayList<Coupling> COUPLINGS = new ArrayList<>(2);
    private static RegionizedServer lastOwRs;
    private static RegionizedServer lastNetherRs;
    private static final LongOpenHashSet PROJ_SCRATCH = new LongOpenHashSet(64);
    private static final LongOpenHashSet POPULATED_SCRATCH = new LongOpenHashSet(64);

    static long linksFormed;
    static long linksDropped;
    static long anchorsApplied;
    static long anchorsDeferred;
    static long couplingsSuspended;
    static long endRefusals;

    /** Main thread, called inside {@code rs}'s rebuild quiesce window to refresh links against partner topology. */
    public static void onRebuild(RegionizedServer rs) {
        if (rs == null) return;
        if (rs.level != null && rs.level.dimension() == Level.END) {
            endRefusals++;
            return;
        }
        if (!FabroliaConfig.fabroliaCrossDimCoupling) {
            dropAll("coupling disabled");
            return;
        }
        RegionizedServer owRs = null;
        RegionizedServer netherRs = null;
        for (RegionizedServer r : RegionScheduler.allLevels()) {
            if (r.level == null) continue;
            if (r.level.dimension() == Level.OVERWORLD) {
                owRs = r;
            } else if (r.level.dimension() == Level.NETHER) {
                netherRs = r;
            }
        }
        if (owRs == null || netherRs == null) return;
        if (rs != owRs && rs != netherRs) return;
        if (!owRs.asyncActive || !netherRs.asyncActive) {
            dropAll("precondition lost: both levels must be async");
            return;
        }
        lastOwRs = owRs;
        lastNetherRs = netherRs;
        recompute(owRs, netherRs, rs.level.getGameTime());
        refreshCouplings(owRs, netherRs);
    }

    /** Main thread drive head: refreshes shared rates, retries deferred anchors, and heals phase drift. */
    public static void mainTick() {
        if (LINKS.isEmpty() && COUPLINGS.isEmpty()) return;
        RegionizedServer owRs = lastOwRs;
        RegionizedServer netherRs = lastNetherRs;
        if (owRs == null || netherRs == null) return;
        if (!FabroliaConfig.fabroliaCrossDimCoupling || !owRs.asyncActive || !netherRs.asyncActive) {
            dropAll("coupling disabled or async precondition lost");
            return;
        }
        refreshCouplings(owRs, netherRs);
        // Re-anchor only when deadlines drift > 2 shared periods apart (post-sprint/overload), not in steady state.
        for (int i = 0; i < COUPLINGS.size(); i++) {
            Coupling c = COUPLINGS.get(i);
            long shared = c.sharedTargetNanos;
            if (!c.anchored || shared <= 0 || c.members.size() < 2) continue;
            long now = System.nanoTime();
            long min = Long.MAX_VALUE;
            long max = Long.MIN_VALUE;
            for (int m = 0; m < c.members.size(); m++) {
                long d = c.members.get(m).nextDeadlineNanos;
                if (d == 0) continue;
                // Overdue means "due now" (pacer fires at max(now, d)), not far apart.
                d = Math.max(d, now);
                min = Math.min(min, d);
                max = Math.max(max, d);
            }
            if (max != Long.MIN_VALUE && max - min > 2 * shared) {
                tryAnchor(c, owRs, netherRs);
            }
        }
    }

    /** Scheduler stop: drops links and published couplings while keeping lifetime counters. */
    public static synchronized void reset() {
        for (Coupling c : COUPLINGS) {
            for (int i = 0; i < c.members.size(); i++) {
                IslandRegistry.PIsland m = c.members.get(i);
                if (m.crossDimCoupling == c) m.crossDimCoupling = null;
            }
        }
        COUPLINGS.clear();
        LINKS.clear();
        lastOwRs = null;
        lastNetherRs = null;
    }

    private static void recompute(RegionizedServer owRs, RegionizedServer netherRs, long wallNow) {
        if (owRs.level.dimension() == Level.END || netherRs.level.dimension() == Level.END) {
            endRefusals++;
            return;
        }
        // 1. Re-resolve retired members via cell voting so reshapes keep link lineage.
        for (int i = 0; i < LINKS.size(); i++) {
            Link l = LINKS.get(i);
            if (l.ow.retired) {
                IslandRegistry.PIsland s = successorByCells(owRs, l.owCells);
                if (s != null) l.ow = s;
            }
            if (l.nether.retired) {
                IslandRegistry.PIsland s = successorByCells(netherRs, l.netherCells);
                if (s != null) l.nether = s;
            }
        }
        // 2. Intersect projected Overworld footprints with live Nether islands using live scale.
        double scale = DimensionType.getTeleportationScale(owRs.level.dimensionType(), netherRs.level.dimensionType());
        if (!(scale > 0.0) || !Double.isFinite(scale)) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    "invalid cross-dimension teleportation scale " + scale
                            + " between " + owRs.level.dimension().identifier()
                            + " and " + netherRs.level.dimension().identifier()));
            throw new AssertionError("fatal cross-dimension scale publication returned");
        }
        int dilation = CrossDimProjection.dilationInDestBlocks(scale);
        int shift = gridShift();
        POPULATED_SCRATCH.clear();
        for (IslandRegistry.PIsland ne : netherRs.islandRegistry.islands()) {
            if (!ne.retired) POPULATED_SCRATCH.addAll(ne.cells);
        }
        for (IslandRegistry.PIsland ow : owRs.islandRegistry.islands()) {
            if (ow.retired || ow.cells.isEmpty()) continue;
            PROJ_SCRATCH.clear();
            CrossDimProjection.projectOnto(ow.cells, POPULATED_SCRATCH, shift, scale, dilation, PROJ_SCRATCH);
            for (IslandRegistry.PIsland ne : netherRs.islandRegistry.islands()) {
                if (ne.retired || ne.cells.isEmpty() || !CrossDimProjection.intersects(PROJ_SCRATCH, ne.cells)) continue;
                Link l = findLink(ow, ne);
                if (l == null) {
                    l = new Link(ow, ne, wallNow);
                    LINKS.add(l);
                    linksFormed++;
                }
                l.lastIntersectWall = wallNow;
                refill(l.owCells, ow.cells);
                refill(l.netherCells, ne.cells);
                l.sharedCells.clear();
                LongIterator it = ne.cells.iterator();
                while (it.hasNext()) {
                    long k = it.nextLong();
                    if (PROJ_SCRATCH.contains(k)) l.sharedCells.add(k);
                }
            }
        }
        // 3. Hysteresis drop after UNLINK_GRACE_TICKS wall ticks without intersection.
        long grace = UNLINK_GRACE_TICKS;
        for (int i = LINKS.size() - 1; i >= 0; i--) {
            Link l = LINKS.get(i);
            if (l.lastIntersectWall == wallNow) continue;
            if (wallNow - l.lastIntersectWall >= grace) {
                LINKS.remove(i);
                linksDropped++;
                // Keep deadlines untouched for a clean split (no double/skipped tick); bump pacingGen only.
                l.ow.pacingGen++;
                l.nether.pacingGen++;
            }
        }
    }

    /**
     * Rebuilds {@link #COUPLINGS} from connected link components, applying session suspension, shared-rate
     * resolution, and anchoring. Unchanged member sets reuse their {@link Coupling} to avoid re-anchor churn.
     */
    private static void refreshCouplings(RegionizedServer owRs, RegionizedServer netherRs) {
        IdentityHashMap<IslandRegistry.PIsland, ArrayList<IslandRegistry.PIsland>> groupOf = new IdentityHashMap<>();
        for (int i = 0; i < LINKS.size(); i++) {
            Link l = LINKS.get(i);
            if (l.ow.retired || l.nether.retired) continue;
            ArrayList<IslandRegistry.PIsland> ga = groupOf.get(l.ow);
            ArrayList<IslandRegistry.PIsland> gb = groupOf.get(l.nether);
            if (ga == null && gb == null) {
                ArrayList<IslandRegistry.PIsland> g = new ArrayList<>(2);
                g.add(l.ow);
                g.add(l.nether);
                groupOf.put(l.ow, g);
                groupOf.put(l.nether, g);
            } else if (ga == null) {
                gb.add(l.ow);
                groupOf.put(l.ow, gb);
            } else if (gb == null) {
                ga.add(l.nether);
                groupOf.put(l.nether, ga);
            } else if (ga != gb) {
                for (int m = 0; m < gb.size(); m++) {
                    IslandRegistry.PIsland p = gb.get(m);
                    ga.add(p);
                    groupOf.put(p, ga);
                }
            }
        }
        ArrayList<Coupling> fresh = new ArrayList<>(2);
        IdentityHashMap<Coupling, Boolean> freshSet = new IdentityHashMap<>();
        for (ArrayList<IslandRegistry.PIsland> g : new LinkedHashSet<>(groupOf.values())) {
            if (g.size() < 2) continue;
            sortMembers(g, owRs);
            // Coherent pin or local sprint on any member suspends the group's cadence share.
            boolean suspended = false;
            for (int m = 0; m < g.size() && !suspended; m++) {
                IslandRegistry.PIsland p = g.get(m);
                RegionizedServer prs = rsOf(p, owRs, netherRs);
                if (prs == null || TemporalControl.isCoherent(prs, p) || TemporalControl.isSprinting(prs, p)) {
                    suspended = true;
                }
            }
            if (suspended) {
                boolean wasCoupled = false;
                for (int m = 0; m < g.size(); m++) {
                    if (g.get(m).crossDimCoupling != null) {
                        g.get(m).crossDimCoupling = null;
                        wasCoupled = true;
                    }
                }
                if (wasCoupled) couplingsSuspended++;
                continue;
            }
            Coupling c = carryOrNew(g);
            long shared = 0;
            for (int m = 0; m < g.size(); m++) {
                IslandRegistry.PIsland p = g.get(m);
                RegionizedServer prs = rsOf(p, owRs, netherRs);
                long t = prs != null ? TemporalControl.effectiveTargetNanos(prs, p) : TemporalControl.globalIslandTargetNanos;
                shared = Math.max(shared, t); // larger nanos = lower TPS wins
            }
            c.sharedTargetNanos = shared;
            for (int m = 0; m < g.size(); m++) {
                if (g.get(m).crossDimCoupling != c) g.get(m).crossDimCoupling = c;
            }
            if (!c.anchored) tryAnchor(c, owRs, netherRs);
            fresh.add(c);
            freshSet.put(c, Boolean.TRUE);
        }
        // Clear islands that left every coupling due to membership churn.
        for (int i = 0; i < COUPLINGS.size(); i++) {
            Coupling old = COUPLINGS.get(i);
            if (freshSet.containsKey(old)) continue;
            for (int m = 0; m < old.members.size(); m++) {
                IslandRegistry.PIsland p = old.members.get(m);
                if (p.crossDimCoupling == old) p.crossDimCoupling = null;
            }
        }
        COUPLINGS.clear();
        COUPLINGS.addAll(fresh);
    }

    /** Reuse the existing coupling when the member set is unchanged. */
    private static Coupling carryOrNew(ArrayList<IslandRegistry.PIsland> members) {
        Coupling prev = members.get(0).crossDimCoupling;
        if (prev != null && prev.members.size() == members.size()) {
            boolean same = true;
            for (int i = 0; i < members.size() && same; i++) {
                same = prev.members.get(i) == members.get(i);
            }
            if (same) return prev;
        }
        Coupling c = new Coupling();
        c.members.addAll(members);
        return c;
    }

    /**
     * Aligns every member's {@code nextDeadlineNanos} to the minimum pending deadline clamped to now,
     * and bumps {@code pacingGen} to invalidate pre-link pacer entries. Claims are acquired in fixed
     * global order (dimension, then id) with immediate back-out on contention; deferred anchors retry
     * from {@link #mainTick}.
     */
    private static boolean tryAnchor(Coupling c, RegionizedServer owRs, RegionizedServer netherRs) {
        IslandRegistry.PIsland[] members = c.members.toArray(IslandRegistry.PIsland[]::new);
        ArrayList<IslandRegistry.PIsland> claimed = new ArrayList<>(members.length);
        try {
            for (IslandRegistry.PIsland member : members) {
                RegionizedServer memberRuntime = rsOf(member, owRs, netherRs);
                if (memberRuntime != null && memberRuntime.currentThreadHoldsAllClaims()) continue;
                if (!member.tryClaimAutonomousWork()) {
                    releaseAnchorClaims(claimed, null);
                    try {
                        RegionScheduler.commitSuccessIfHealthy(() -> anchorsDeferred++);
                    } catch (Throwable peerFailure) {
                        FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(peerFailure));
                    }
                    return false;
                }
                // Record before fallible noteClaim so cleanup still releases this claim.
                claimed.add(member);
                member.noteClaim("crossdim-anchor");
            }

            long anchor = 0;
            for (IslandRegistry.PIsland member : members) {
                long d = member.nextDeadlineNanos;
                if (d != 0 && (anchor == 0 || d < anchor)) anchor = d;
            }
            // Clamp to now so a stale deadline does not charge partners as late in complete().
            long now = System.nanoTime();
            if (anchor != 0 && anchor < now) anchor = now;

            final long committedAnchor = anchor;
            RegionScheduler.commitSuccessIfHealthy(() -> {
                if (committedAnchor != 0) {
                    for (IslandRegistry.PIsland member : members) member.nextDeadlineNanos = committedAnchor;
                }
                for (IslandRegistry.PIsland member : members) member.pacingGen++;
                c.anchored = true;
                anchorsApplied++;
            });
        } catch (Throwable thrown) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            releaseAnchorClaims(claimed, failure);
            FailStops.<RuntimeException>rethrow(failure);
        }
        releaseAnchorClaims(claimed, null);
        try {
            RegionScheduler.commitSuccessIfHealthy(() -> {});
        } catch (Throwable peerFailure) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(peerFailure));
        }
        return true;
    }

    private static void releaseAnchorClaims(ArrayList<IslandRegistry.PIsland> claimed, Throwable primary) {
        Throwable failure = primary;
        for (int r = claimed.size() - 1; r >= 0; r--) {
            IslandRegistry.PIsland member;
            try {
                // Consume receipt before releasing so re-entry never releases another worker's claim.
                member = claimed.remove(r);
            } catch (Throwable cleanup) {
                failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
                continue;
            }
            try {
                member.clearClaim();
            } catch (Throwable cleanup) {
                failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
            }
            try {
                // Release permit independently so ledger-cleanup failure never retains the physical claim.
                member.unitClaim.set(false);
            } catch (Throwable cleanup) {
                failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private static Link findLink(IslandRegistry.PIsland ow, IslandRegistry.PIsland ne) {
        for (int i = 0; i < LINKS.size(); i++) {
            Link l = LINKS.get(i);
            if (l.ow == ow && l.nether == ne) return l;
        }
        return null;
    }

    /** Registry cell-vote: the live island covering the most of {@code cells}. */
    private static IslandRegistry.PIsland successorByCells(RegionizedServer rs, LongOpenHashSet cells) {
        IdentityHashMap<IslandRegistry.PIsland, Integer> votes = new IdentityHashMap<>(4);
        LongIterator it = cells.iterator();
        while (it.hasNext()) {
            IslandRegistry.PIsland p = rs.islandRegistry.byCell(it.nextLong());
            if (p != null && !p.retired) votes.merge(p, 1, Integer::sum);
        }
        IslandRegistry.PIsland best = null;
        int bestVotes = 0;
        for (var e : votes.entrySet()) {
            if (e.getValue() > bestVotes || (e.getValue() == bestVotes && best != null && e.getKey().id < best.id)) {
                best = e.getKey();
                bestVotes = e.getValue();
            }
        }
        return best;
    }

    private static void refill(LongOpenHashSet dst, LongOpenHashSet src) {
        dst.clear();
        dst.addAll(src);
    }

    private static RegionizedServer rsOf(IslandRegistry.PIsland p, RegionizedServer owRs, RegionizedServer netherRs) {
        if (owRs != null && p.level == owRs.level) return owRs;
        if (netherRs != null && p.level == netherRs.level) return netherRs;
        return null;
    }

    /** Fixed global order: Overworld first, then island id. */
    private static void sortMembers(ArrayList<IslandRegistry.PIsland> g, RegionizedServer owRs) {
        ServerLevel owLevel = owRs == null ? null : owRs.level;
        g.sort((a, b) -> {
            int da = a.level == owLevel ? 0 : 1;
            int db = b.level == owLevel ? 0 : 1;
            return da != db ? Integer.compare(da, db) : Long.compare(a.id, b.id);
        });
    }

    private static int gridShift() {
        RegionGrid g = RegionScheduler.grid();
        return g != null ? g.shift : RegionGrid.DEFAULT_SHIFT;
    }

    private static void dropAll(String reason) {
        if (LINKS.isEmpty() && COUPLINGS.isEmpty()) return;
        for (int i = 0; i < LINKS.size(); i++) {
            Link l = LINKS.get(i);
            l.ow.pacingGen++;
            l.nether.pacingGen++;
        }
        linksDropped += LINKS.size();
        LINKS.clear();
        for (int i = 0; i < COUPLINGS.size(); i++) {
            Coupling c = COUPLINGS.get(i);
            for (int m = 0; m < c.members.size(); m++) {
                if (c.members.get(m).crossDimCoupling == c) c.members.get(m).crossDimCoupling = null;
            }
        }
        COUPLINGS.clear();
        LOGGER.info("[crossdim] all links dropped: {}", reason);
    }

    public static int linkCount() {
        return LINKS.size();
    }

    /** {@code /fabrolia regions crossdim} listing. Main thread. */
    public static String status() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("Cross-dimension links")
          .append(": pair=").append(SUPPORTED_PAIR)
          .append(" grace=").append(UNLINK_GRACE_TICKS).append('t')
          .append(" | links=").append(LINKS.size())
          .append(" formed=").append(linksFormed)
          .append(" dropped=").append(linksDropped)
          .append(" anchors=").append(anchorsApplied)
          .append("(+").append(anchorsDeferred).append(" deferred)")
          .append(" suspended=").append(couplingsSuspended)
          .append(" endRefusals=").append(endRefusals);
        RegionizedServer owRs = lastOwRs;
        RegionizedServer netherRs = lastNetherRs;
        long wallNow = owRs != null && owRs.level != null ? owRs.level.getGameTime() : 0;
        for (int i = 0; i < LINKS.size(); i++) {
            Link l = LINKS.get(i);
            sb.append("\n  ").append(memberTag(owRs, l.ow))
              .append(" <-> ").append(memberTag(netherRs, l.nether))
              .append(" cells∩=").append(l.sharedCells.size());
            if (!l.sharedCells.isEmpty()) {
                sb.append('[');
                LongIterator it = l.sharedCells.iterator();
                int shown = 0;
                while (it.hasNext() && shown < 4) {
                    long k = it.nextLong();
                    if (shown > 0) sb.append(' ');
                    sb.append('(').append(CrossDimProjection.cellX(k)).append(',')
                      .append(CrossDimProjection.cellZ(k)).append(')');
                    shown++;
                }
                if (l.sharedCells.size() > shown) sb.append(" +").append(l.sharedCells.size() - shown);
                sb.append(']');
            }
            sb.append(" age=").append(wallNow - l.linkedAtWall).append('t')
              .append(" lastSeen=").append(wallNow - l.lastIntersectWall).append("t ago");
            Coupling c = l.ow.crossDimCoupling;
            if (c != null && c == l.nether.crossDimCoupling) {
                long shared = c.sharedTargetNanos;
                sb.append(" COUPLED sharedTps=")
                  .append(String.format(Locale.ROOT, "%.1f", shared > 0 ? 1_000_000_000.0 / shared : 0.0))
                  .append(c.anchored ? " anchored" : " anchor-pending");
                long da = l.ow.nextDeadlineNanos;
                long db = l.nether.nextDeadlineNanos;
                if (da != 0 && db != 0) {
                    sb.append(" Δdeadline=")
                      .append(String.format(Locale.ROOT, "%.2fms", (da - db) / 1_000_000.0));
                }
                sb.append(" ΔL=").append(l.ow.logicalTick - l.nether.logicalTick);
            } else {
                sb.append(" uncoupled (suspended or pending)");
            }
        }
        if (LINKS.isEmpty()) sb.append("\n  no links");
        return sb.toString();
    }

    private static String memberTag(RegionizedServer rs, IslandRegistry.PIsland p) {
        String handle = rs != null ? IslandMetrics.handle(rs, p) : ("island#" + p.id + "g" + p.gen);
        return handle + (p.retired ? "(retired)" : "");
    }

    static List<Link> linksView() {
        return LINKS;
    }
}

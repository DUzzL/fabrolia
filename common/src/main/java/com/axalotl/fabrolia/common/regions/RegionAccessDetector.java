package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Catches block writes that land outside the writing worker's claimed region or domain.
 *
 * <p>Active whenever async islands are live. Cross-domain writes log their origin and
 * fail the generation at the write site.
 */
public final class RegionAccessDetector {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-RegionAccess");

    /** A7 islands mode: writes that left the writer's TIMELINE — landed in a
     *  region whose domain differs from the execution context's. With async
     *  islands on, every such hit violates the separation invariant, whether
     *  caused by our topology/admission or an external writer. The origin is
     *  diagnostic only: either cause must stop the generation before this write. */
    private static final AtomicLong CROSS_DOMAIN = new AtomicLong();
    private static final AtomicLong LOGGED = new AtomicLong();
    private static final int MAX_STACK_LOGS = 8;

    private RegionAccessDetector() {}

    public static void onBlockWrite(Level level, BlockPos pos) {
        // The detector is live whenever async islands run (fail-closed depends on it).
        if (!RegionScheduler.asyncLive()) {
            return;
        }
        Thread t = Thread.currentThread();
        if (!(t instanceof RegionWorkerThread w)) {
            return;
        }
        if (w.exclusiveEntityPhase != null && w.exclusiveEntityPhase.ownsTarget(level, pos)) {
            return;
        }
        Region r = w.currentRegion;
        if (r == null) {
            // Coordinator-context write (island task / BE phase / deferral
            // replay — currentDomain set, no claim): classify by domain.
            EpochDomain mine = w.currentDomain;
            if (mine == null || mine.owner == null) {
                return;
            }
            RegionizedServer rsd = level instanceof ServerLevel sl ? RegionScheduler.forLevel(sl) : null;
            if (rsd == null) {
                return;
            }
            long wk = rsd.regionizer().grid.keyFor(pos.getX() >> 4, pos.getZ() >> 4);
            Region target = rsd.regionizer().peekByGridKey(wk);
            EpochDomain theirs = target != null ? target.domain : null;
            if (theirs != null && theirs != mine) {
                recordCrossDomain(pos, w, null, target, mine, theirs);
            }
            return;
        }
        RegionizedServer rs = level instanceof ServerLevel sl ? RegionScheduler.forLevel(sl) : null;
        if (rs == null) {
            return;
        }
        long writeKey = rs.regionizer().grid.keyFor(pos.getX() >> 4, pos.getZ() >> 4);
        if (level == r.level && writeKey == r.gridKey) {
            return;
        }
        Region target = rs.regionizer().peekByGridKey(writeKey);
        Thread holder = target != null ? target.currentWorker() : null;
        boolean unsafeCross = holder != null && holder != t;
        // A7 islands mode: timeline escape (async only). Writer context domain
        // vs target region domain — package-private reads, worker thread.
        if (rs.asyncActive && target != null) {
            EpochDomain mine = r.domain != null ? r.domain : w.currentDomain;
            EpochDomain theirs = target.domain;
            if (mine != null && theirs != null && mine != theirs) {
                recordCrossDomain(pos, w, r, target, mine, theirs);
            }
        }
        // Stack-log only the UNSAFE class: a cross write into an idle
        // neighbor is legal vanilla behavior under the color discipline.
        if (unsafeCross && LOGGED.get() < MAX_STACK_LOGS && LOGGED.incrementAndGet() <= MAX_STACK_LOGS) {
            LOGGER.warn("[region-access] UNSAFE cross-region write @ {} from region {} on {} (target running on {})",
                    pos.toShortString(), Long.toHexString(r.gridKey), t.getName(), holder.getName(),
                    new Throwable("write origin"));
        }
    }

    /** Origin classes for a cross-domain write (2026-07-14: the old message
     *  blamed "a mod" unconditionally — the production trip was pure vanilla
     *  fluid spread routed by OUR topology; operators must not be told to
     *  remove mods for Fabrolia's own defects). */
    public enum CrossDomainOrigin {
        MOD_CROSS_DOMAIN_WRITE,
        TOPOLOGY_FRONTIER_VIOLATION,
        STALE_OWNERSHIP_CONTEXT,
        VANILLA_SCHEDULER_BUG,
        UNKNOWN
    }

    /**
     * Mixin's names for members it adds to a class: {@code handler$abc000$MODID$name} for an
     * injector of any kind, {@code md1a2b3c$MODID$name$0} for a renamed helper. Other names with
     * dollar signs say nothing about their mod: {@code lambda$name$0}, a member somebody named
     * {@code prefix$name}, or {@code name$mixinextras$wrapped$385}, which is vanilla's own body
     * below a wrapper.
     */
    private static final Pattern GRAFTED_MEMBER = Pattern.compile(
            "(?:\\w+\\$[a-z]{3,}[0-9a-f]{3,}|md[0-9a-f]{6})\\$([^$]+)\\$.+");
    private static final Set<String> OWN_GRAFTS = Set.of("fabrolia", "minecraft", "lambda");

    /** Classify by the actual write stack: any non-(vanilla|fabrolia|jdk)
     *  frame, or a foreign mixin handler grafted into vanilla (method names
     *  like {@code handler$abc000$MODID$name}), implicates that mod. A pure
     *  vanilla+fabrolia stack is OUR routing/topology defect: target in the
     *  global domain → frontier violation; executing island retired → stale
     *  context; island→island → scheduler bug. */
    static CrossDomainOrigin classify(StackTraceElement[] stack, EpochDomain mine,
                                      EpochDomain theirs, StringBuilder culprit) {
        for (StackTraceElement f : stack) {
            String cls = f.getClassName();
            String m = f.getMethodName();
            Matcher grafted = GRAFTED_MEMBER.matcher(m);
            if (grafted.matches() && !OWN_GRAFTS.contains(grafted.group(1))) {
                culprit.append("mixin '").append(grafted.group(1)).append("' at ")
                       .append(cls).append('.').append(m);
                return CrossDomainOrigin.MOD_CROSS_DOMAIN_WRITE;
            }
            if (cls.startsWith("net.minecraft") || cls.startsWith("com.axalotl.fabrolia")
                    || cls.startsWith("java.") || cls.startsWith("jdk.")
                    || cls.startsWith("it.unimi") || cls.startsWith("com.mojang")
                    || cls.startsWith("sun.")) {
                continue;
            }
            culprit.append(cls).append('.').append(m);
            return CrossDomainOrigin.MOD_CROSS_DOMAIN_WRITE;
        }
        if (theirs != null && theirs.owner == null) {
            return CrossDomainOrigin.TOPOLOGY_FRONTIER_VIOLATION;
        }
        if (mine != null && mine.owner != null && mine.owner.retired) {
            return CrossDomainOrigin.STALE_OWNERSHIP_CONTEXT;
        }
        if (mine != null && theirs != null) {
            return CrossDomainOrigin.VANILLA_SCHEDULER_BUG;
        }
        return CrossDomainOrigin.UNKNOWN;
    }

    /** Full-context cross-domain report. {@code claimed} null = coordinator/
     *  lane context (no region claim — the 2026-07-13 reroute bug's signature);
     *  the logged stack carries the mutation source (random tick vs neighbor
     *  update vs mod, and whether lithium selected the block). */
    private static void recordCrossDomain(BlockPos pos, RegionWorkerThread w,
                                          Region claimed, Region target,
                                          EpochDomain mine, EpochDomain theirs) {
        long n = CROSS_DOMAIN.incrementAndGet();
        Throwable origin = new Throwable("write origin");
        StringBuilder culprit = new StringBuilder();
        CrossDomainOrigin cls = classify(origin.getStackTrace(), mine, theirs, culprit);
        if (n <= MAX_STACK_LOGS) {
            String exec = claimed != null
                    ? "CLAIMED region " + Long.toHexString(claimed.gridKey)
                        + " island#" + (claimed.islandId)
                        + (mine.owner != null
                            ? " domain=island#" + mine.owner.id + "@e" + mine.epoch
                                + " L" + mine.owner.logicalTick
                            : " domain=global@e" + mine.epoch)
                    : "NO CLAIM (lane/coordinator)"
                        + (mine.owner != null
                            ? " domain=island#" + mine.owner.id + "@e" + mine.epoch
                                + " L" + mine.owner.logicalTick
                            : " domain=global@e" + mine.epoch);
            String tgt = target != null
                    ? "region " + Long.toHexString(target.gridKey)
                        + " island#" + target.islandId
                        + (theirs.owner != null
                            ? " domain=island#" + theirs.owner.id + "@e" + theirs.epoch
                                + " L" + theirs.owner.logicalTick
                                + " unitClaim=" + theirs.owner.unitClaim.get()
                            : " domain=global@e" + theirs.epoch)
                    : "region <unmapped>";
            LOGGER.error("[region-access] CROSS-DOMAIN write @ {} (chunk [{}, {}]) — target {} vs executing {} on {} "
                    + "(currentRegion={} currentDomain={}) — origin={}{} — the execution timeline does not own "
                    + "the target; report this full block",
                    pos.toShortString(), pos.getX() >> 4, pos.getZ() >> 4,
                    tgt, exec, w.getName(),
                    w.currentRegion == null ? "-" : Long.toHexString(w.currentRegion.gridKey),
                    w.currentDomain == null ? "-"
                            : (w.currentDomain.owner == null ? "global"
                                : "island#" + w.currentDomain.owner.id),
                    cls, culprit.length() == 0 ? "" : " culprit=" + culprit,
                    origin);
        }
        // This setBlock has not entered its native body. Its enclosing producer
        // may already have performed other effects, so neither a later replay
        // nor an async-to-sync retry can repair the ownership violation.
        FabroliaConfig.asyncFailClosedTripped = true;
        String detail = switch (cls) {
            case MOD_CROSS_DOMAIN_WRITE -> "mod cross-domain writer " + culprit;
            case TOPOLOGY_FRONTIER_VIOLATION, STALE_OWNERSHIP_CONTEXT,
                    VANILLA_SCHEDULER_BUG -> "Fabrolia scheduler/topology defect " + cls;
            default -> "unclassified cross-domain writer";
        };
        IllegalStateException failure = new IllegalStateException(
                "cross-domain live write at " + pos.toShortString() + ": " + detail,
                origin);
        IslandCommands.publishAndPropagate(failure);
    }
}

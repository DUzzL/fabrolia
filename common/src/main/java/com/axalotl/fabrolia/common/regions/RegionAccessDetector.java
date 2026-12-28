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
 * Catches block writes outside the writing worker's claimed region or domain while async islands are
 * live: mod writes are handed to Main ({@link IslandMainCall}); pure vanilla/Fabrolia cross-domain
 * writes fail-close the generation.
 */
public final class RegionAccessDetector {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-RegionAccess");

    private static final AtomicLong CROSS_DOMAIN = new AtomicLong();
    private static final AtomicLong LOGGED = new AtomicLong();
    private static final int MAX_STACK_LOGS = 8;

    private RegionAccessDetector() {}

    /** @return true when Main must perform this write because a mod writes beyond the running island */
    public static boolean onBlockWrite(Level level, BlockPos pos) {
        if (!RegionScheduler.asyncLive()) {
            return false;
        }
        Thread t = Thread.currentThread();
        if (!(t instanceof RegionWorkerThread w)) {
            ForeignMainWork.changesBlock(level, pos);
            return false;
        }
        return onWorkerBlockWrite(level, pos, w, true);
    }

    /** The ownership test for a mod's destruction before vanilla knows whether the block is air. */
    public static boolean routesBlockDestruction(Level level, BlockPos pos) {
        return Thread.currentThread() instanceof RegionWorkerThread w && RegionScheduler.asyncLive()
                && onWorkerBlockWrite(level, pos, w, false);
    }

    private static boolean onWorkerBlockWrite(Level level, BlockPos pos, RegionWorkerThread w, boolean confirmedWrite) {
        if (w.exclusiveEntityPhase != null && w.exclusiveEntityPhase.ownsTarget(level, pos)) {
            return false;
        }
        Region r = w.currentRegion;
        if (r == null) {
            // Coordinator context (island task, BE phase, deferral replay): classify by domain.
            EpochDomain mine = w.currentDomain;
            if (mine == null || mine.owner == null) {
                return false;
            }
            RegionizedServer rsd = level instanceof ServerLevel sl ? RegionScheduler.forLevel(sl) : null;
            if (rsd == null) {
                return false;
            }
            long wk = rsd.regionizer().grid.keyFor(pos.getX() >> 4, pos.getZ() >> 4);
            Region target = rsd.regionizer().peekByGridKey(wk);
            return (target == null || target.domain != mine)
                    && leavesTimeline(rsd, wk, pos, w, null, target, mine, confirmedWrite);
        }
        RegionizedServer rs = level instanceof ServerLevel sl ? RegionScheduler.forLevel(sl) : null;
        if (rs == null) {
            return false;
        }
        long writeKey = rs.regionizer().grid.keyFor(pos.getX() >> 4, pos.getZ() >> 4);
        if (level == r.level && writeKey == r.gridKey) {
            return false;
        }
        Region target = rs.regionizer().peekByGridKey(writeKey);
        Thread holder = confirmedWrite && target != null ? target.currentWorker() : null;
        RegionizedServer home = level == r.level ? rs : RegionScheduler.forLevel(r.level);
        if (home != null && home.asyncActive) {
            EpochDomain mine = r.domain != null ? r.domain : w.currentDomain;
            if (mine != null && (target == null || target.domain != mine)
                    && leavesTimeline(rs, writeKey, pos, w, r, target, mine, confirmedWrite)) {
                return true;
            }
        }
        // A write into an idle neighbour is legal vanilla behaviour under the color discipline.
        if (holder != null && holder != w && LOGGED.get() < MAX_STACK_LOGS && LOGGED.incrementAndGet() <= MAX_STACK_LOGS) {
            LOGGER.warn("[region-access] UNSAFE cross-region write @ {} from region {} on {} (target running on {})",
                    pos.toShortString(), Long.toHexString(r.gridKey), w.getName(), holder.getName(),
                    new Throwable("write origin"));
        }
        return false;
    }

    /** Non-mod writes fail closed only at the actual write, not on a potential no-op. */
    private static boolean leavesTimeline(RegionizedServer runtime, long cell, BlockPos pos, RegionWorkerThread w,
                                          Region claimed, Region target, EpochDomain mine, boolean confirmedWrite) {
        ServerLevel home = claimed != null ? claimed.level : mine.owner.domainLevel();
        if (home != runtime.level) {
            return true;
        }
        EpochDomain theirs = target != null ? target.domain : null;
        if (theirs == null && mine.owner != null && runtime.islandOwnerOfCell(cell) == mine.owner) {
            return false; // unmaterialized cell in the island's own halo
        }
        Throwable origin = new Throwable("write origin");
        CrossDomainOrigin cls = classify(origin.getStackTrace(), mine, theirs, new StringBuilder());
        if (cls == CrossDomainOrigin.MOD_CROSS_DOMAIN_WRITE) {
            return true;
        }
        if (confirmedWrite && theirs != null) {
            recordCrossDomain(pos, w, claimed, target, mine, theirs, origin, cls);
        }
        return false;
    }

    public enum CrossDomainOrigin {
        MOD_CROSS_DOMAIN_WRITE,
        TOPOLOGY_FRONTIER_VIOLATION,
        STALE_OWNERSHIP_CONTEXT,
        VANILLA_SCHEDULER_BUG,
        UNKNOWN
    }

    /** Matches Mixin-grafted members ({@code handler$abc000$MODID$name}, {@code md1a2b3c$MODID$name$0}). Names like
     *  {@code name$mixinextras$wrapped$385} say nothing about a mod: that is vanilla's own body below a wrapper. */
    private static final Pattern GRAFTED_MEMBER = Pattern.compile(
            "(?:\\w+\\$[a-z]{3,}[0-9a-f]{3,}|md[0-9a-f]{6})\\$([^$]+)\\$.+");
    private static final Set<String> OWN_GRAFTS = Set.of("fabrolia", "minecraft", "lambda");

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

    private static void recordCrossDomain(BlockPos pos, RegionWorkerThread w,
                                          Region claimed, Region target,
                                          EpochDomain mine, EpochDomain theirs,
                                          Throwable origin, CrossDomainOrigin cls) {
        long n = CROSS_DOMAIN.incrementAndGet();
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
                    + "(currentRegion={} currentDomain={}) — origin={} — the execution timeline does not own "
                    + "the target; report this full block",
                    pos.toShortString(), pos.getX() >> 4, pos.getZ() >> 4,
                    tgt, exec, w.getName(),
                    w.currentRegion == null ? "-" : Long.toHexString(w.currentRegion.gridKey),
                    w.currentDomain == null ? "-"
                            : (w.currentDomain.owner == null ? "global"
                                : "island#" + w.currentDomain.owner.id),
                    cls, origin);
        }
        // The enclosing producer may already have had other effects: neither a replay nor a sync retry can repair this.
        FabroliaConfig.asyncFailClosedTripped = true;
        String detail = switch (cls) {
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

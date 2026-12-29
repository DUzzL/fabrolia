package com.axalotl.fabrolia.common.regions;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Scheduled-tick clock-domain engine over {@link FabroliaTickDomain}-tagged containers.
 * {@link #resolveNow} resolves a container's tagged clock (WALL, live or retired owner, retained
 * {@code FINAL_CLOCKS}) and fail-stops if unresolved. {@link #rebaseTo} shifts every trigger
 * by {@code targetNow - tagNow} preserving type/pos/priority/sub-tick order and retags atomically
 * under the container monitor. {@link #collapseAllToWall} returns all island-tagged containers to
 * WALL before shutdown/async-off teardown so saves pack accurate remaining delays.
 */
public final class TickDomains {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-TickDomains");

    private TickDomains() {}

    /** Tag resolution failures (expected zero). */
    public static final AtomicLong UNRESOLVED_TAGS = new AtomicLong();
    /** Containers rebased at registration (load into an island's territory). */
    public static final AtomicLong LOAD_REBASES = new AtomicLong();

    public static long wallNow(ServerLevel level) {
        return IslandClock.wallTime(level);
    }

    /**
     * Retained {@code islandId -> final logicalTick} snapshots per level, captured in
     * {@code RegionScheduler.stop()} before {@code active=false} disables {@code forLevel},
     * so shutdown collapse and final world save can resolve tags. Cleared on next start.
     */
    private static final Map<ServerLevel, Long2LongOpenHashMap> FINAL_CLOCKS = new ConcurrentHashMap<>();

    /** Snapshot live and retired island clocks before {@code active=false} takes effect. */
    public static void retainFinalClocks(Collection<RegionizedServer> levels) {
        for (RegionizedServer rs : levels) {
            IslandRegistry registry = rs.islandRegistry();
            var live = registry.identitySnapshot();
            Long2LongOpenHashMap m;
            synchronized (registry.retiredClocks) {
                m = new Long2LongOpenHashMap(registry.retiredClocks);
            }
            for (IslandRegistry.PIsland p : live) {
                m.put(p.id, p.logicalTick);
            }
            FINAL_CLOCKS.put(rs.level, m);
        }
    }

    public static void clearFinalClocks() {
        FINAL_CLOCKS.clear();
    }

    /** "Now" in {@code c}'s tagged domain; logs forensics and throws if unresolvable. */
    public static long resolveNow(ServerLevel level, LevelChunkTicks<?> c) {
        return resolveNow(level, c, Long.MIN_VALUE, null);
    }

    /** Context-rich variant; pass {@code Long.MIN_VALUE}/null when chunk/lane are unknown. */
    public static long resolveNow(ServerLevel level, LevelChunkTicks<?> c, long chunkKey, String lane) {
        long now = probeNow(level, ((FabroliaTickDomain) (Object) c).fabrolia$domainIsland());
        if (now != Long.MIN_VALUE) {
            return now;
        }
        UNRESOLVED_TAGS.incrementAndGet();
        String report = fabrolia$unresolvedReport(level, c,
                (FabroliaTickDomain) (Object) c, chunkKey, lane,
                RegionScheduler.forLevel(level));
        LOGGER.error(report);
        throw new IllegalStateException(report);
    }

    /** Retained-clock resolution for detached slices without a container after collection. */
    public static long resolveNow(ServerLevel level, long island) {
        long now = probeNow(level, island);
        if (now != Long.MIN_VALUE) return now;
        UNRESOLVED_TAGS.incrementAndGet();
        throw new IllegalStateException("unresolved scheduled-tick slice clock island#" + island);
    }

    /** Resolution order: WALL, live owner, retired clock, FINAL_CLOCKS; MIN_VALUE if unresolved. */
    private static long probeNow(ServerLevel level, long id) {
        if (id == FabroliaTickDomain.WALL) {
            return wallNow(level);
        }
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs != null) {
            IslandRegistry registry = rs.islandRegistry();
            for (IslandRegistry.PIsland p : registry.identitySnapshot()) {
                if (p.id == id) {
                    return !p.retired && p.domain != null
                            ? VibrationDomains.domainNow(p.logicalTick, p.domain.unitGameTime)
                            : p.logicalTick;
                }
            }
            synchronized (registry.retiredClocks) {
                long retired = registry.retiredClocks.get(id);
                if (retired != Long.MIN_VALUE) return retired;
            }
        }
        // Shutdown window or pre-existing id: fall back to retained final-clock snapshot.
        Long2LongOpenHashMap finals = FINAL_CLOCKS.get(level);
        if (finals != null) {
            synchronized (finals) {
                if (finals.containsKey(id)) {
                    return finals.get(id);
                }
            }
        }
        return Long.MIN_VALUE;
    }

    private static String fabrolia$unresolvedReport(ServerLevel level, LevelChunkTicks<?> c,
            FabroliaTickDomain tag, long chunkKey, String lane, RegionizedServer rs) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("scheduled-tick container tagged island#").append(tag.fabrolia$domainIsland())
          .append(" gen ").append(tag.fabrolia$domainGen())
          .append(" cannot be resolved — dim=").append(level.dimension().identifier());
        if (chunkKey != Long.MIN_VALUE) {
            sb.append(" chunk=[").append(ChunkPos.getX(chunkKey))
              .append(',').append(ChunkPos.getZ(chunkKey)).append(']');
        }
        if (lane != null) {
            sb.append(" lane=").append(lane);
        }
        IslandRegistry.PIsland owner = (rs != null && chunkKey != Long.MIN_VALUE)
                ? rs.islandOwnerOfChunk(chunkKey) : null;
        sb.append(" currentOwner=").append(owner == null ? "n/a"
                : ("island#" + owner.id + "g" + owner.gen + " L=" + owner.logicalTick));
        long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
        int n = 0;
        try {
            for (var it = c.getAll().iterator(); it.hasNext(); ) {
                ScheduledTick<?> t = it.next();
                min = Math.min(min, t.triggerTick());
                max = Math.max(max, t.triggerTick());
                n++;
            }
        } catch (Throwable ignored) {
        }
        sb.append(" triggers=").append(n);
        if (n > 0) {
            sb.append(" range=[").append(min).append("..").append(max).append(']')
              .append(" wallNow=").append(wallNow(level));
        }
        sb.append(" action=FAIL-STOP (no retag, trigger shift, save, unpack, or successor tick). "
                + "This path is designed unreachable — report with logs; use "
                + "/fabrolia regions ticks scan|inspect|clear-stale|reschedule only after diagnosis.");
        return sb.toString();
    }

    /**
     * Rebases {@code c} into {@code targetId} ({@link FabroliaTickDomain#WALL} or island id) at
     * {@code targetNow}. Caller holds the required lane lock, rebuild safe point, or quiesce.
     */
    public static int rebaseTo(ServerLevel level, LevelChunkTicks<?> c,
                               long targetId, long targetGen, long targetNow) {
        return rebaseTo(level, c, targetId, targetGen, targetNow, Long.MIN_VALUE, null);
    }

    public static int rebaseTo(ServerLevel level, LevelChunkTicks<?> c,
                               long targetId, long targetGen, long targetNow,
                               long chunkKey, String lane) {
        FabroliaTickDomain tag = (FabroliaTickDomain) (Object) c;
        if (tag.fabrolia$domainIsland() == targetId) {
            tag.fabrolia$setDomain(targetId, targetGen);
            return 0;
        }
        // Resolve, shift, and retag atomically under the container monitor so packTicksConsistent
        // cannot observe a half-rebased container. No path takes a lane lock while holding this monitor.
        synchronized (c) {
            long tagNow = resolveNow(level, c, chunkKey, lane);
            long delta = targetNow - tagNow;
            int moved = 0;
            // Gate on peek(), not count(): Lithium's count() is dedup-set cardinality and diverges
            // when unpack() inserts duplicates; peek() is null-safe in both vanilla and Lithium.
            if (delta != 0 && c.peek() != null) {
                moved = shiftAllErased(c, delta);
            }
            tag.fabrolia$setDomain(targetId, targetGen);
            return moved;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int shiftAllErased(LevelChunkTicks<?> c, long delta) {
        return shiftAll((LevelChunkTicks) c, delta);
    }

    /**
     * Rebuilds the container while removing matching ticks so deleting one of two same-(pos,type)
     * ticks keeps the survivor's dedup key (native removeIf drops it).
     */
    public static <T> int drainRemoveIf(LevelChunkTicks<T> c, Predicate<ScheduledTick<T>> remove) {
        synchronized (c) {
            List<ScheduledTick<T>> keep = null;
            int removed = 0;
            // Check peek() before poll(): Lithium's poll() throws NPE on empty/packed containers.
            for (ScheduledTick<T> t; c.peek() != null && (t = c.poll()) != null; ) {
                if (remove.test(t)) {
                    removed++;
                } else {
                    if (keep == null) keep = new ArrayList<>();
                    keep.add(t);
                }
            }
            if (keep != null) {
                for (ScheduledTick<T> t : keep) {
                    restoreAccepted(c, t);
                }
            }
            return removed;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static int drainRemoveIfErased(LevelChunkTicks<?> c, Predicate<ScheduledTick<?>> remove) {
        return drainRemoveIf((LevelChunkTicks) c, (Predicate) remove);
    }

    /** Order-preserving trigger shift keeping duplicate same-key obligations distinct. */
    public static <T> int shiftAll(LevelChunkTicks<T> c, long delta) {
        synchronized (c) {
            List<ScheduledTick<T>> all = new ArrayList<>();
            // Check peek() before poll(): Lithium's poll() throws NPE on empty/packed containers.
            for (ScheduledTick<T> t; c.peek() != null && (t = c.poll()) != null; ) {
                all.add(t);
            }
            all.sort(ScheduledTick.DRAIN_ORDER);
            for (ScheduledTick<T> t : all) {
                restoreAccepted(c, new ScheduledTick<>(t.type(), t.pos(), t.triggerTick() + delta,
                        t.priority(), t.subTickOrder()));
            }
            return all.size();
        }
    }

    /**
     * Lossless inverse of collection that preserves duplicate (pos,type) ticks in the queue.
     * Caller owns the lane lock when onTickAdded updates its next-tick index.
     */
    @SuppressWarnings("unchecked")
    public static <T> void restoreAccepted(LevelChunkTicks<T> container, ScheduledTick<T> tick) {
        synchronized (container) {
            if (container.hasScheduledTick(tick.pos(), tick.type())) {
                ((AcceptedTickAccess<T>) container).fabrolia$restoreAccepted(tick);
            } else {
                container.schedule(tick);
            }
        }
    }

    /**
     * Snapshots {@code getAll()} under the container monitor: Lithium's stream iterator lazily
     * compacts buckets and resets {@code firstIndex} during terminal traversal (after {@code getAll()}
     * returns), which corrupts a concurrent drain.
     */
    public static <T> Stream<ScheduledTick<T>> snapshotAll(
            LevelChunkTicks<T> c, Supplier<Stream<ScheduledTick<T>>> raw) {
        ArrayList<ScheduledTick<T>> snapshot = new ArrayList<>();
        synchronized (c) {
            raw.get().forEach(snapshot::add);
        }
        return snapshot.stream();
    }

    /**
     * Runs {@code pack()} under the container monitor: Lithium's pack iterates live buckets and
     * triggers compaction, and chunk serialization can run off-thread (e.g. c2me) during a drain.
     */
    public static <T> List<SavedTick<T>> packUnderMonitor(
            LevelChunkTicks<T> c, Supplier<List<SavedTick<T>>> raw) {
        synchronized (c) {
            return raw.get();
        }
    }

    /**
     * Registration hook (chunk load/promotion): moves island-owned containers onto the island clock
     * and collapses stale island tags in sync/gap territory to WALL. For freshly deserialized
     * containers this only retags (relative {@code pendingTicks} are anchored later by {@link #unpackBasis}).
     */
    public static void onContainerInstalled(ServerLevel level, long chunkKey, LevelChunkTicks<?> c) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null) return;
        if (!rs.asyncActive) {
            // Non-async consumption is WALL-clocked everywhere; collapse any stale island tag on sight.
            fabrolia$collapseStaleTag(level, chunkKey, c, "install-sync");
            return;
        }
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(chunkKey);
        if (owner == null || owner.retired) {
            // Gap territory (no live island) is consumed on main's wall lane.
            fabrolia$collapseStaleTag(level, chunkKey, c, "install-gap");
            return;
        }
        int moved = rebaseTo(level, c, owner.id, owner.gen, owner.logicalTick);
        if (moved > 0) {
            LOAD_REBASES.incrementAndGet();
        }
    }

    /** Collapses a non-WALL-tagged container to WALL; no-op for WALL-tagged containers. */
    public static void fabrolia$collapseStaleTag(ServerLevel level, long chunkKey,
                                                 LevelChunkTicks<?> c, String site) {
        if (((FabroliaTickDomain) (Object) c).fabrolia$domainIsland() == FabroliaTickDomain.WALL) {
            return;
        }
        int moved = rebaseTo(level, c, FabroliaTickDomain.WALL, -1, IslandClock.wallTime(level), chunkKey, site);
        if (moved > 0) {
            LOGGER.info("[tick-domains] {} chunk=[{},{}]: stale island tag collapsed to wall at {} ({} pending ticks)",
                    level.dimension().identifier(), ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey), site, moved);
        }
    }

    /** Consumption healed at scan time (tag != consuming lane). */
    public static final AtomicLong CONSUMER_HEALS = new AtomicLong();

    /**
     * Enforces the consuming lane's clock domain at scan time (a chunk may register before its
     * island exists). Rebases both block and fluid containers together so the shared save basis
     * stays consistent, and returns the container's refreshed head trigger (or MAX_VALUE if empty).
     */
    public static long enforceConsumerDomain(ServerLevel level, LevelTicksIslandAccess<?> access,
                                             long chunkKey, long laneIslandId, long laneGen,
                                             long laneNow) {
        Object o = access.fabrolia$allContainers().get(chunkKey);
        if (!(o instanceof LevelChunkTicks<?> c)) return Long.MAX_VALUE;
        FabroliaTickDomain tag = (FabroliaTickDomain) (Object) c;
        if (tag.fabrolia$domainIsland() == laneIslandId) {
            ScheduledTick<?> head = c.peek();
            return head == null ? Long.MAX_VALUE : head.triggerTick();
        }
        LevelTicksIslandAccess<?> sibling = (LevelTicksIslandAccess<?>)
                (access == level.getBlockTicks() ? level.getFluidTicks() : level.getBlockTicks());
        // GLOBAL LOCK ORDER: block lane first, fluid second (prevents AB-BA and keeps pair heal atomic).
        boolean accessIsBlock = access == level.getBlockTicks();
        LevelTicksIslandAccess<?> blockLane = accessIsBlock ? access : sibling;
        LevelTicksIslandAccess<?> fluidLane = accessIsBlock ? sibling : access;
        int moved;
        long newNext;
        blockLane.fabrolia$tickStripes().lock(chunkKey);
        try {
            fluidLane.fabrolia$tickStripes().lock(chunkKey);
            try {
                moved = rebaseTo(level, c, laneIslandId, laneGen, laneNow, chunkKey, "consume");
                Object so = sibling.fabrolia$allContainers().get(chunkKey);
                if (so instanceof LevelChunkTicks<?> sc) {
                    rebaseTo(level, sc, laneIslandId, laneGen, laneNow);
                    ScheduledTick<?> sh = sc.peek();
                    if (sh != null) {
                        sibling.fabrolia$nextTickForContainer().put(chunkKey, sh.triggerTick());
                    } else {
                        sibling.fabrolia$nextTickForContainer().remove(chunkKey);
                    }
                } else {
                    sibling.fabrolia$nextTickForContainer().remove(chunkKey);
                }
                // Publish refreshed head inside the lane lock so a concurrent schedule() cannot be overwritten.
                ScheduledTick<?> head = c.peek();
                newNext = head == null ? Long.MAX_VALUE : head.triggerTick();
                if (newNext == Long.MAX_VALUE) {
                    access.fabrolia$nextTickForContainer().remove(chunkKey);
                } else {
                    access.fabrolia$nextTickForContainer().put(chunkKey, newNext);
                }
            } finally {
                fluidLane.fabrolia$tickStripes().unlock(chunkKey);
            }
        } finally {
            blockLane.fabrolia$tickStripes().unlock(chunkKey);
        }
        if (moved > 0) {
            CONSUMER_HEALS.incrementAndGet();
        }
        return newNext;
    }

    /**
     * Collapses every island-tagged container to WALL (idempotent). Shutdown callers pass their
     * pre-captured level list because {@code RegionScheduler.allLevels()} is empty after {@code active=false}.
     */
    public static void collapseAllToWall() {
        collapseAllToWall(RegionScheduler.allLevels());
    }

    public static void collapseAllToWall(Collection<RegionizedServer> levels) {
        for (RegionizedServer rs : levels) {
            ServerLevel level = rs.level;
            long wall = wallNow(level);
            int bad = collapseLane(level, (LevelTicksIslandAccess<?>) level.getBlockTicks(), wall, "block");
            bad += collapseLane(level, (LevelTicksIslandAccess<?>) level.getFluidTicks(), wall, "fluid");
            if (bad > 0) {
                LOGGER.error("[tick-domains] {}: {} container(s) failed clean collapse — triggers may be shifted; "
                        + "run /fabrolia regions ticks scan after restart", level.dimension().identifier(), bad);
            }
        }
    }

    private static int collapseLane(ServerLevel level, LevelTicksIslandAccess<?> access,
                                    long wall, String lane) {
        long t0 = System.nanoTime();
        long unresolvedBefore = UNRESOLVED_TAGS.get();
        int containers = 0, ticks = 0, leftTagged = 0;
        for (var e : access.fabrolia$allContainers().long2ObjectEntrySet()) {
            Object o = e.getValue();
            if (!(o instanceof LevelChunkTicks<?> c)) continue;
            FabroliaTickDomain tag = (FabroliaTickDomain) (Object) c;
            if (tag.fabrolia$domainIsland() == FabroliaTickDomain.WALL) continue;
            // Reporting only (never a gate; Lithium's count() is dedup cardinality, not queue size).
            int n = c.count();
            rebaseTo(level, c, FabroliaTickDomain.WALL, -1, wall, e.getLongKey(), lane);
            if (tag.fabrolia$domainIsland() != FabroliaTickDomain.WALL) {
                leftTagged++;
                LOGGER.error("[tick-domains] container {} chunk=[{},{}] {} STILL island-tagged after collapse — report this",
                        level.dimension().identifier(), ChunkPos.getX(e.getLongKey()),
                        ChunkPos.getZ(e.getLongKey()), lane);
            }
            containers++;
            ticks += n;
        }
        long unresolved = UNRESOLVED_TAGS.get() - unresolvedBefore;
        if (containers > 0) {
            LOGGER.info("[tick-domains] {} {}: collapsed {} containers ({} pending ticks) to wall-clock in {}ms{}",
                    level.dimension().identifier(), lane, containers, ticks,
                    (System.nanoTime() - t0) / 1_000_000,
                    (unresolved == 0 && leftTagged == 0) ? ", all tags resolved"
                            : (" — " + unresolved + " UNRESOLVED, " + leftTagged + " left tagged (see errors)"));
        }
        return (int) unresolved + leftTagged;
    }

    /**
     * Save-time basis for {@code chunk}'s tick pack: resolves the block container's tagged clock
     * (rebasing a mismatched fluid container into it so both pack against one basis).
     */
    public static long saveBasis(ServerLevel level, ChunkAccess chunk, long wall) {
        var bt = chunk.getBlockTicks();
        if (!(bt instanceof LevelChunkTicks<?> c)) {
            return wall; // proto/worldgen chunks: vanilla wall semantics
        }
        long saveChunkKey = chunk.getPos().pack();
        var tag = (FabroliaTickDomain) (Object) c;
        long b = tag.fabrolia$domainIsland();
        long basis = resolveNow(level, c, saveChunkKey, "block");
        // The packet's island has a candidate tick but has not advanced yet. Peers can already be there.
        var sender = IslandClock.mainBeforeTick() ? IslandBlockEvents.routedOwner() : null;
        if (sender != null && sender.level == level && sender.id == b && sender.gen == tag.fabrolia$domainGen()) {
            basis = IslandClock.routedOwnerTime();
        }
        var ft = chunk.getFluidTicks();
        if (ft instanceof LevelChunkTicks<?> fc) {
            long f = ((FabroliaTickDomain) (Object) fc).fabrolia$domainIsland();
            if (b != f) {
                LevelTicksIslandAccess<?> fa = (LevelTicksIslandAccess<?>) level.getFluidTicks();
                fa.fabrolia$tickStripes().lock(saveChunkKey);
                try {
                    rebaseTo(level, fc, b, tag.fabrolia$domainGen(), basis);
                } finally {
                    fa.fabrolia$tickStripes().unlock(saveChunkKey);
                }
                LOGGER.warn("block/fluid tick containers of chunk {} were tagged differently "
                        + "(block island#{} vs fluid island#{}) — fluid lane rebased to block's domain at save",
                        chunk.getPos(), b, f);
            }
        }
        fabrolia$warnDelayOverflow(level, c, basis, "block");
        if (ft instanceof LevelChunkTicks<?> fscan) {
            fabrolia$warnDelayOverflow(level, fscan, basis, "fluid");
        }
        return basis;
    }

    /**
     * Resolves save basis and packs both lanes atomically against concurrent rebases (e.g. c2me IO
     * serialization). Lock order: block stripe -> fluid stripe -> block monitor -> fluid monitor.
     */
    public static ChunkAccess.PackedTicks packTicksConsistent(
            ServerLevel level, ChunkAccess chunk, long wall,
            LongFunction<ChunkAccess.PackedTicks> raw) {
        var blockTicks = chunk.getBlockTicks();
        var fluidTicks = chunk.getFluidTicks();
        if (!(blockTicks instanceof LevelChunkTicks<?> bc) || !(fluidTicks instanceof LevelChunkTicks<?> fc)) {
            return raw.apply(wall);
        }
        LevelTicksIslandAccess<?> blockLane = (LevelTicksIslandAccess<?>) level.getBlockTicks();
        LevelTicksIslandAccess<?> fluidLane = (LevelTicksIslandAccess<?>) level.getFluidTicks();
        long chunkKey = chunk.getPos().pack();
        blockLane.fabrolia$tickStripes().lock(chunkKey);
        try {
            fluidLane.fabrolia$tickStripes().lock(chunkKey);
            try {
                synchronized (bc) {
                    synchronized (fc) {
                        long basis = saveBasis(level, chunk, wall);
                        return raw.apply(basis);
                    }
                }
            } finally {
                fluidLane.fabrolia$tickStripes().unlock(chunkKey);
            }
        } finally {
            blockLane.fabrolia$tickStripes().unlock(chunkKey);
        }
    }

    /** Throttled read-only warning when a remaining delay overflows vanilla's int SavedTick.delay. */
    private static void fabrolia$warnDelayOverflow(ServerLevel level, LevelChunkTicks<?> c,
                                                   long basis, String lane) {
        c.getAll().forEach(t -> {
            long remaining = t.triggerTick() - basis;
            if ((int) remaining != remaining) {
                Object type = t.type();
                String typeName;
                if (type instanceof Block b) {
                    typeName = BuiltInRegistries.BLOCK.getKey(b).toString();
                } else if (type instanceof Fluid f) {
                    typeName = BuiltInRegistries.FLUID.getKey(f).toString();
                } else {
                    typeName = String.valueOf(type);
                }
                ThrottledLog.warn(LOGGER, "tickdomains.save-delay-overflow." + lane,
                        level.dimension().identifier() + "|" + lane,
                        "[tick-domains] {} {} scheduled tick {} at {}: remaining delay {} does not fit the int "
                                + "delay field of vanilla's saved-tick format and will wrap on save "
                                + "(vanilla behavior — value untouched); audit with /fabrolia regions ticks inspect",
                        level.dimension().identifier(), lane, typeName,
                        t.pos().toShortString(), remaining);
            }
        });
    }

    /**
     * Anchor for {@code LevelChunkTicks.unpack}: uses the container's tagged clock (WALL -> raw wall,
     * island -> resolved clock) rather than {@code callerNow}, because {@link #onContainerInstalled}
     * retags before {@code startTickingChunk} unpacks relative {@code pendingTicks}.
     */
    public static long unpackBasis(ServerLevel level, LevelChunkTicks<?> c, long callerNow) {
        // callerNow is retained for the injection ABI only and never used as a fallback.
        if (((FabroliaTickDomain) (Object) c).fabrolia$domainIsland() == FabroliaTickDomain.WALL) {
            return IslandClock.wallTime(level);
        }
        return resolveNow(level, c);
    }
}

package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Tracks cross-island block-entity links (e.g. remote storage networks, wireless menus) so linked
 * islands never hold unit claims concurrently ({@link #admits}). Links are created via {@link #use},
 * {@link #keep}, or {@link #onBlockEntityWrite}, and expire after {@link #KEEP_UNITS} idle units.
 */
public final class RemoteLinks {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Islands");

    // Long-lived on purpose: a mod may keep what it found (Tom's Simple Storage rescans connectors every 20 ticks).
    static final int KEEP_UNITS = 100;
    private static final long WAIT_FRESH_NANOS = 10_000_000L;
    private static final int MAX_LOGS = 20;

    static final IslandRegistry.PIsland[] NO_ISLANDS = {};
    private static final Link[] NO_LINKS = {};

    private static volatile Link[] links = NO_LINKS;
    private static final Object TABLE = new Object();
    private static final Object ADMISSION = new Object();
    private static int logs;

    private RemoteLinks() {
    }

    interface End {
        IslandRegistry.PIsland owner();
    }

    private record Cell(ServerLevel level, long key) implements End {
        @Override
        public IslandRegistry.PIsland owner() {
            // Link maintenance must not create a runtime under TABLE.
            RegionizedServer runtime = RegionScheduler.publishedForLevel(level);
            if (!RegionScheduler.isActive() || runtime == null || !runtime.asyncActive) return null;
            IslandRegistry.PIsland owner = runtime.islandOwnerOfCell(key);
            return owner == null || owner.retired ? null : owner;
        }

        @Override
        public String toString() {
            RegionGrid grid = RegionScheduler.grid();
            int shift = 4 + (grid == null ? RegionGrid.DEFAULT_SHIFT : grid.shift);
            return level.dimension().identifier() + " around x " + (((int) key) << shift)
                    + ", z " + (((int) (key >>> 32)) << shift);
        }
    }

    private static final class Link {
        final End user;
        final End target;
        int idleUnits;
        long lastUse;

        Link(End user, End target) {
            this.user = user;
            this.target = target;
            renew();
        }

        void renew() {
            IslandRegistry.PIsland owner = user.owner();
            lastUse = owner == null ? Long.MIN_VALUE : owner.domain.unitGameTime;
            idleUnits = 0;
        }
    }

    /** Links {@code pos} to {@code target}; returns false until both islands mutually exclude. */
    public static boolean use(ServerLevel level, BlockPos pos, ServerLevel targetLevel, BlockPos target) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)) return true;
        IslandRegistry.PIsland island = islandOf(worker);
        if (island == null) return true;
        Cell far = cell(targetLevel, ChunkPos.pack(target));
        IslandRegistry.PIsland owner = far == null ? null : far.owner();
        if (owner == island) return true;
        if (owner == null) return false;
        link(cell(level, ChunkPos.pack(pos)), far);
        return excludes(island, owner);
    }

    static void keep(ServerLevel level, long chunk, ServerLevel targetLevel, long targetChunk) {
        link(cell(level, chunk), cell(targetLevel, targetChunk));
    }

    // The first write cannot be undone; it creates the link that protects the later ones.
    public static void onBlockEntityWrite(Level level, BlockPos pos) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker)
                || !(level instanceof ServerLevel serverLevel)) {
            return;
        }
        IslandRegistry.PIsland island = islandOf(worker);
        if (island == null) return;
        RegionizedServer runtime = RegionScheduler.forLevel(serverLevel);
        if (runtime == null || !runtime.asyncActive) return;
        long chunk = ChunkPos.pack(pos);
        IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(chunk);
        if (owner == island || owner == null || CopperIslandClaims.ownsExtra(owner, island)
                || NetherPortalTransfers.owns(serverLevel, pos)) {
            return;
        }
        ServerLevel home = island.domainLevel();
        var cells = island.cells.iterator();
        if (home == null || !cells.hasNext()) return;
        link(new Cell(home, cells.nextLong()), cell(serverLevel, chunk));
    }

    static boolean admitsUnit(IslandRegistry.PIsland source) {
        if (!admits(source, true, own -> false)) return false;
        if (source.linkedPartners.length != 0) source.linkedUnit = true;
        return true;
    }

    static void releaseUnit(IslandRegistry.PIsland source, boolean completed) {
        if (source.linkedUnit) source.linkedUnit = false;
        try {
            // Last storage access is over; a partner still sees the claim until retirement is published.
            if (completed) age(source);
        } finally {
            source.releaseClaim();
        }
    }

    /** After taking {@code island}'s claim, returns true iff no linked partner is running or waiting longer. */
    // A refused island must give its claim back and retry, so nothing ever waits while holding one.
    static boolean admits(IslandRegistry.PIsland island, boolean waits, Predicate<IslandRegistry.PIsland> own) {
        return blocker(island, waits, false, own) == null;
    }

    /** An accepted completion waits for a live claim, not the next turn of a merely queued partner. */
    static IslandRegistry.PIsland blocker(IslandRegistry.PIsland island, boolean waits, boolean completing,
                                           Predicate<IslandRegistry.PIsland> own) {
        Link[] all = links;
        List<IslandRegistry.PIsland> partners = all.length == 0 ? List.of() : partners(island, all);
        if (partners.isEmpty()) {
            if (island.linkedPartners.length != 0) island.linkedPartners = NO_ISLANDS;
            if (island.linkWaitSince != 0L) island.linkWaitSince = 0L;
            return null;
        }
        long now = System.nanoTime();
        synchronized (ADMISSION) {
            for (IslandRegistry.PIsland partner : partners) {
                if (own.test(partner)) continue;
                // Claim-before-check ensures at least one of two concurrent starters sees the other.
                if (partner.unitClaim.get() || !completing && waitsLonger(partner, island, now)) {
                    if (waits) {
                        if (island.linkWaitSince == 0L) island.linkWaitSince = now;
                        island.linkWaitSeen = now;
                    }
                    return partner;
                }
            }
        }
        synchronized (TABLE) {
            // Unrelated storage networks may change on every attempt.
            Link[] current = links;
            if (current != all && componentChanged(island, partners, all, current)) {
                if (waits && island.linkWaitSince != 0L) island.linkWaitSeen = now;
                return island;
            }
        }
        island.linkedPartners = partners.toArray(NO_ISLANDS);
        island.linkWaitSince = 0L;
        return null;
    }

    private static boolean componentChanged(IslandRegistry.PIsland source, List<IslandRegistry.PIsland> checked,
                                            Link[] before, Link[] after) {
        // Removal preserves order and new links append. Even a replacement with identical ends can
        // hide a gap during which a checked partner restarted without seeing our claim.
        int kept = 0;
        for (Link link : before) {
            if (kept < after.length && after[kept] == link) kept++;
        }
        for (int i = kept; i < after.length; i++) {
            var user = after[i].user.owner();
            var target = after[i].target.owner();
            if (user == source || target == source || checked.contains(user) || checked.contains(target)) return true;
        }
        if (kept == before.length) return false;
        var remaining = partners(source, after);
        return remaining.size() != checked.size() || !remaining.containsAll(checked);
    }

    // Fairness: without it, an island that is always behind would never let its partner start.
    private static boolean waitsLonger(IslandRegistry.PIsland other, IslandRegistry.PIsland source, long now) {
        long since = other.linkWaitSince;
        if (since == 0L || now - other.linkWaitSeen > WAIT_FRESH_NANOS) return false;
        long own = source.linkWaitSince;
        return own == 0L || since - own < 0L;
    }

    static boolean excludes(IslandRegistry.PIsland island, IslandRegistry.PIsland other) {
        return island.linkedUnit && lastAdmissionCovered(island, other);
    }

    /** Main predicts the next player venue between units; a worker must first win a fresh admission. */
    static boolean lastAdmissionCovered(IslandRegistry.PIsland island, IslandRegistry.PIsland other) {
        for (IslandRegistry.PIsland partner : island.linkedPartners) {
            if (partner == other) return true;
        }
        return false;
    }

    static boolean linked(IslandRegistry.PIsland island) {
        Link[] all = links;
        return all.length != 0 && !partners(island, all).isEmpty();
    }

    private static List<IslandRegistry.PIsland> partners(IslandRegistry.PIsland source, Link[] all) {
        List<IslandRegistry.PIsland> found = new ArrayList<>(2);
        int known;
        do {
            known = found.size();
            for (Link link : all) {
                IslandRegistry.PIsland user = link.user.owner();
                IslandRegistry.PIsland target = link.target.owner();
                if (user == null || target == null || user == target) continue;
                boolean hasUser = user == source || found.contains(user);
                boolean hasTarget = target == source || found.contains(target);
                if (hasUser != hasTarget) found.add(hasUser ? target : user);
            }
        } while (found.size() != known);
        return found;
    }

    private static void age(IslandRegistry.PIsland source) {
        for (Link link : links) {
            IslandRegistry.PIsland user = link.user.owner();
            if (user != source && user != null) continue;
            synchronized (TABLE) {
                // Another level may have repopulated an orphan since the lookup above.
                if (user == null ? link.user.owner() != null : link.lastUse == source.logicalTick) continue;
                if (++link.idleUnits > KEEP_UNITS) remove(link);
            }
        }
    }

    static void link(End user, End target) {
        if (user == null || target == null) return;
        boolean log;
        synchronized (TABLE) {
            Link[] old = links;
            Link known = find(old, user, target);
            if (known != null) {
                known.renew();
                return;
            }
            Link[] next = Arrays.copyOf(old, old.length + 1);
            next[old.length] = new Link(user, target);
            links = next;
            log = logs < MAX_LOGS;
            if (log) logs++;
        }
        if (log) {
            LOGGER.info("[async-islands] a mod connects storage of two islands ({} and {}). "
                    + "They no longer tick at the same time while it does.", user, target);
        }
    }

    private static Link find(Link[] all, End user, End target) {
        for (Link link : all) {
            if (link.user.equals(user) && link.target.equals(target)) return link;
        }
        return null;
    }

    private static void remove(Link gone) {
        Link[] old = links;
        Link[] next = Arrays.stream(old).filter(link -> link != gone).toArray(Link[]::new);
        if (next.length != old.length) links = next.length == 0 ? NO_LINKS : next;
    }

    static void clear() {
        synchronized (TABLE) {
            links = NO_LINKS;
            logs = 0;
        }
    }

    static int count() {
        return links.length;
    }

    private static IslandRegistry.PIsland islandOf(RegionWorkerThread worker) {
        Region region = worker.currentRegion;
        EpochDomain domain = region != null && region.domain != null ? region.domain : worker.currentDomain;
        return domain == null ? null : domain.owner;
    }

    private static Cell cell(ServerLevel level, long chunk) {
        RegionGrid grid = RegionScheduler.grid();
        return grid == null ? null : new Cell(level, grid.keyFor(chunk));
    }
}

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
 * Islands that reach into each other's block entities through a mod, and therefore never
 * tick at the same time.
 *
 * <p>Vanilla block entities only touch their own surroundings, so two islands never share
 * one. A mod can connect storage over any distance and into another dimension: linked
 * inventory networks, a wireless terminal. In vanilla all of that runs on the server
 * thread. Here a hopper of one island would take items out of a chest while a hopper of the
 * other island works on the same slot, and items vanish or double.
 *
 * <p>A link says that the island at {@code user} works on block entities at {@code target}.
 * While it exists, a claim on either island (or on one connected through further links)
 * also keeps the others from running: units, Main's single-island claims, golem windows and
 * chunk saves start only when nobody works on the others ({@link #admits}). Who is refused
 * gives the claim back and tries again like behind any other busy claim, so nothing waits
 * while it holds one. A copper golem's window ({@link CopperIslandClaims}) is not enough
 * here: the storage may be in another level, and the links stay for hours.
 *
 * <p>Where links come from:
 * <ul>
 * <li>{@link #use}: a mod whose lookup of the far block entity is known. The far side is
 * reported as missing until the two islands exclude each other, which is the case from the
 * using island's next unit on.</li>
 * <li>{@link #keep}: a menu that a player opened for a block in another island
 * ({@link PlayerRemoteState}).</li>
 * <li>{@link #onBlockEntityWrite}: every other mod. The first write to a block entity of
 * another island cannot be undone, but it creates the link that protects the next ones.</li>
 * </ul>
 */
public final class RemoteLinks {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Islands");

    /**
     * Units of the using island a link outlives its last use. A mod may keep what it found:
     * Tom's Simple Storage looks up its linked connectors every 20 ticks and works with the
     * result until then.
     */
    static final int KEEP_UNITS = 100;
    /** How long a refused island keeps its place in the line; a missed claim is retried every 2 ms. */
    private static final long WAIT_FRESH_NANOS = 10_000_000L;
    private static final int MAX_LOGS = 20;

    static final IslandRegistry.PIsland[] NO_ISLANDS = {};
    private static final Link[] NO_LINKS = {};

    /** Replaced as a whole under {@link #TABLE}; read without a lock. */
    private static volatile Link[] links = NO_LINKS;
    private static final Object TABLE = new Object();
    /** Two linked islands that want to start at the same moment are checked one after the other. */
    private static final Object ADMISSION = new Object();
    private static int logs;

    private RemoteLinks() {
    }

    /** One end of a link: a place, looked up again whenever its island is needed. */
    interface End {
        /** The island that owns the place now; null when none does (not loaded, islands off). */
        IslandRegistry.PIsland owner();
    }

    /** An island cell. Cells keep their key when islands merge, split or retire. */
    private record Cell(ServerLevel level, long key) implements End {
        @Override
        public IslandRegistry.PIsland owner() {
            RegionizedServer runtime = RegionScheduler.forLevel(level);
            if (runtime == null || !runtime.asyncActive) return null;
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
        /** Units of the user's island since the last use. */
        volatile int idleUnits;

        Link(End user, End target) {
            this.user = user;
            this.target = target;
        }
    }

    /**
     * The block entity at {@code pos} is about to work with the one at {@code target}, now
     * and until it asks again. False when it must treat the far one as missing: nobody owns
     * it, or its island does not yet wait for this one.
     */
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

    /** Something at {@code chunk} goes on working with the block entities at {@code targetChunk}. */
    static void keep(ServerLevel level, long chunk, ServerLevel targetLevel, long targetChunk) {
        link(cell(level, chunk), cell(targetLevel, targetChunk));
    }

    /**
     * {@code Level.blockEntityChanged} on a region worker: a block entity in another island
     * was changed by code no other rule knows.
     */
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

    /** {@link #admits} for a unit, which also counts how long a link was not used. */
    static boolean admitsUnit(IslandRegistry.PIsland source) {
        Link[] all = links;
        if (!admits(source, true, own -> false)) return false;
        if (all.length != 0) age(source, all);
        return true;
    }

    /**
     * The claim of {@code island} was just taken: whether nobody works on an island linked to
     * it. When false, the caller gives the claim back.
     *
     * @param waits the caller tries again until it succeeds, so the others let it go first
     * @param own   islands the caller also holds, or is about to hold, for the same body
     */
    static boolean admits(IslandRegistry.PIsland island, boolean waits, Predicate<IslandRegistry.PIsland> own) {
        Link[] all = links;
        List<IslandRegistry.PIsland> partners = all.length == 0 ? List.of() : partners(island, all);
        if (partners.isEmpty()) {
            if (island.linkedPartners.length != 0) island.linkedPartners = NO_ISLANDS;
            return true;
        }
        long now = System.nanoTime();
        synchronized (ADMISSION) {
            for (IslandRegistry.PIsland partner : partners) {
                if (own.test(partner)) continue;
                // Everyone takes the own claim before looking at the others, so of two that
                // start together at least one sees the other.
                if (partner.unitClaim.get() || waitsLonger(partner, island, now)) {
                    if (waits) {
                        if (island.linkWaitSince == 0L) island.linkWaitSince = now;
                        island.linkWaitSeen = now;
                    }
                    return false;
                }
            }
            island.linkWaitSince = 0L;
        }
        island.linkedPartners = partners.toArray(NO_ISLANDS);
        return true;
    }

    /** Without this an island that is always behind its schedule would never let the other one start. */
    private static boolean waitsLonger(IslandRegistry.PIsland other, IslandRegistry.PIsland source, long now) {
        long since = other.linkWaitSince;
        if (since == 0L || now - other.linkWaitSeen > WAIT_FRESH_NANOS) return false;
        long own = source.linkWaitSince;
        return own == 0L || since - own < 0L;
    }

    /** With the claim of {@code island}: whether {@code other} cannot tick before it is released. */
    static boolean excludes(IslandRegistry.PIsland island, IslandRegistry.PIsland other) {
        for (IslandRegistry.PIsland partner : island.linkedPartners) {
            if (partner == other) return true;
        }
        return false;
    }

    /** Whether block entities of {@code island} work with those of other islands. */
    static boolean linked(IslandRegistry.PIsland island) {
        Link[] all = links;
        return all.length != 0 && !partners(island, all).isEmpty();
    }

    /** The other islands linked to {@code source}, directly or through further links. */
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

    private static void age(IslandRegistry.PIsland source, Link[] all) {
        for (Link link : all) {
            IslandRegistry.PIsland user = link.user.owner();
            // A user without an island cannot use the link; any unit may count it out.
            if (user != source && user != null) continue;
            int idle = link.idleUnits + 1;
            link.idleUnits = idle;
            if (idle > KEEP_UNITS) remove(link);
        }
    }

    static void link(End user, End target) {
        if (user == null || target == null) return;
        Link known = find(links, user, target);
        if (known != null) {
            known.idleUnits = 0;
            return;
        }
        boolean log;
        synchronized (TABLE) {
            Link[] old = links;
            if (find(old, user, target) != null) return;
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
        synchronized (TABLE) {
            Link[] old = links;
            Link[] next = Arrays.stream(old).filter(link -> link != gone).toArray(Link[]::new);
            if (next.length != old.length) links = next.length == 0 ? NO_LINKS : next;
        }
    }

    /** The scheduler stopped: levels and islands of this session are gone. */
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

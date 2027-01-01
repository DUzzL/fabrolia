package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import it.unimi.dsi.fastutil.longs.LongIterator;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/**
 * Entity partition for one per-tick function pass: an island's {@link Region#entities} plus
 * applicable {@link RestingEntities}, or the Main remainder (global-domain and non-async levels).
 * Entities in transfer (arrival/portal pending) belong to no partition. Opening a {@link Pass}
 * claims each candidate via {@link FunctionPassMark} in vanilla relative order ({@link #inVanillaOrder}
 * for entities, PlayerList order for players) and adopts newly spawned entities for later lines.
 */
public abstract class FunctionPartition {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Functions");

    /** Candidate entities (players included), grouped by server level order. */
    protected abstract List<Entity> candidates();

    public abstract boolean owns(Entity entity);

    public abstract boolean ownsChunk(ServerLevel level, int cx, int cz);

    public abstract String describe();

    /** Claim this entity's pass (overridden by model tests without mixins). */
    protected FunctionPassMark.Claim claim(Entity entity, long passId) {
        FunctionPassMark mark = (FunctionPassMark) entity;
        return RestingEntities.holds(entity)
                ? mark.fabrolia$claimRestingPass(passId) : mark.fabrolia$claimFunctionPass(passId);
    }

    /** Entities spawned during the open pass (thread-confined to the pass runner). */
    private ArrayList<Entity> born;
    private boolean owesRewards;

    final void bornHere(Entity entity) {
        if (born != null) born.add(entity);
    }

    /** Line granted an advancement reward only Main can run; flushed before the next line. */
    public void oweRewards() {
        owesRewards = true;
    }

    public final boolean takeOwedRewards() {
        boolean owed = owesRewards;
        owesRewards = false;
        return owed;
    }

    /** True if holding a removed player (no level), which only world-unbounded {@code @a} selects. */
    boolean holdsRemoved() {
        return false;
    }

    /** Claimed members of one head pass, in vanilla relative order. */
    public static final class Pass {
        final FunctionPartition partition;
        final long id;
        final List<Entity> entities;
        final List<ServerPlayer> players;
        /** Lines ran under the fence and may have moved or spawned members. */
        boolean fenced;
        /** Opened inside a running tick after vanilla would have run tick functions. */
        boolean late;

        Pass(FunctionPartition partition, long id, List<Entity> entities, List<ServerPlayer> players) {
            this.partition = partition;
            this.id = id;
            this.entities = entities;
            this.players = players;
        }

        void adopt(List<Entity> born) {
            for (Entity e : born) {
                if (!e.isRemoved() && !(e instanceof ServerPlayer)
                        && partition.claim(e, id) == FunctionPassMark.Claim.NEW) {
                    entities.add(e);
                }
            }
        }

        void adoptBorn() {
            if (partition.born.isEmpty()) return;
            adopt(partition.born);
            partition.born.clear();
        }

        /** Re-attach members moved out of this partition by a previous fenced function in the same pass. */
        void rejoin(Pass before) {
            if (before.id != id || !before.fenced) return;
            fenced = true;
            for (Entity e : before.entities) {
                if (e.isRemoved() || partition.owns(e)) continue;
                entities.add(e);
                if (e instanceof ServerPlayer p) players.add(p);
            }
            FunctionPlayerSnapshot.sortByPlayerList(players);
        }

        public boolean isEmpty() {
            return entities.isEmpty();
        }

        /**
         * Recheck ownership before selecting: a dimension change or chunk move between pass open
         * and line execution can transfer ownership; skipping avoids triggering owner-local guards.
         */
        private boolean stillOwned(Entity e) {
            if (IslandCommands.fenceWindowHeld()) return true;
            // Also check the entity's current chunk: its region key updates only on its tick.
            if (partition.owns(e) && (!(e.level() instanceof ServerLevel level)
                    || partition.ownsChunk(level, e.chunkPosition().x(), e.chunkPosition().z()))) {
                return true;
            }
            LOST_MEMBERS.increment();
            ThrottledLog.warn(LOGGER, "function-partition-lost-member", e.getType() + "/" + partition.describe(),
                    "[functions] {} #{} left partition {} between the pass's opening and its line; it is not run"
                            + " by this pass ({} such members so far)",
                    e.getType(), e.getId(), partition.describe(), LOST_MEMBERS.sum());
            return false;
        }

        /** Recheck on each line: the previous one may have created, retagged or moved a member. */
        boolean maySelect(FunctionPlan.LinePlan line) {
            if (line.fanOutStage() != 0) return true; // The prefix needs its turn even for an empty fork.
            EntitySelector selector = line.fanOut();
            if (!selector.includesEntities()) return !players.isEmpty();
            Object type = selector.type;
            EntityType<?> exact = type.getClass() == EntityType.class ? (EntityType<?>) type : null;
            long tag = line.requiredTag();
            if (tag == 0 && exact == null) return true;
            for (Entity e : entities) {
                if (!(e instanceof FunctionTags.Access hints) || hints.fabrolia$mayMatch(exact, tag)) return true;
            }
            return false;
        }

        /** Vanilla {@code EntitySelector.findEntities} restricted to this pass (limit/sort-free selectors). */
        public List<Entity> select(EntitySelector selector, CommandSourceStack source)
                throws CommandSyntaxException {
            return select(selector, source, 0L);
        }

        List<Entity> select(EntitySelector selector, CommandSourceStack source, long requiredTag)
                throws CommandSyntaxException {
            selector.checkPermissions(source);
            Vec3 pos = selector.position.apply(source.getPosition());
            AABB box = selector.getAbsoluteAabb(pos);
            ServerLevel level = source.getLevel();
            boolean worldLimited = selector.isWorldLimited();
            ArrayList<Entity> out = new ArrayList<>();
            if (!selector.includesEntities()) {
                Predicate<Entity> predicate = selector.getPredicate(pos, box, null);
                for (ServerPlayer player : players) {
                    if (player.isRemoved() && (worldLimited || !partition.holdsRemoved())
                            || (worldLimited && player.level() != level)) continue;
                    if (!stillOwned(player)) continue;
                    if (predicate.test(player)) out.add(player);
                }
                return out;
            }
            Predicate<Entity> predicate = selector.getPredicate(pos, box, source.enabledFeatures());
            for (Entity e : entities) {
                if (requiredTag != 0 && e instanceof FunctionTags.Access hints
                        && !hints.fabrolia$mayMatch(null, requiredTag)) continue;
                if (e.isRemoved() || (worldLimited && e.level() != level)) continue;
                if (selector.type.tryCast(e) == null) continue;
                if (!stillOwned(e)) continue;
                if (predicate.test(e)) out.add(e);
            }
            return out;
        }
    }

    /**
     * Members of pass {@code passId}: candidates still owed a pass (claimed
     * now) and, when {@code acceptSame}, those this exact pass already holds
     * (later roots of the same Main pass).
     */
    public final Pass open(long passId, boolean acceptSame) {
        List<Entity> candidates = candidates();
        ArrayList<Entity> members = new ArrayList<>(candidates.size());
        boolean orderedAlready = true;
        long previous = Long.MIN_VALUE;
        for (Entity e : candidates) {
            FunctionPassMark.Claim c = claim(e, passId);
            if (c == FunctionPassMark.Claim.NEW || (acceptSame && c == FunctionPassMark.Claim.SAME)) {
                members.add(e);
                if (orderedAlready) {
                    long number = visibleOrder(e);
                    orderedAlready = number >= previous;
                    previous = number;
                }
            }
        }
        ArrayList<Entity> ordered = orderedAlready ? members : inVanillaOrder(members);
        ArrayList<ServerPlayer> players = new ArrayList<>();
        for (Entity e : ordered) {
            if (e instanceof ServerPlayer p) players.add(p);
        }
        FunctionPlayerSnapshot.sortByPlayerList(players);
        born = new ArrayList<>(0);
        return new Pass(this, passId, ordered, players);
    }

    /** Level by level, as they come, and in each level the entity that became visible first in front. */
    private ArrayList<Entity> inVanillaOrder(List<Entity> members) {
        int n = members.size();
        // The place number above, the index below: sorts without a look at the entities.
        long[] keys = new long[n];
        ArrayList<Entity> out = new ArrayList<>(n);
        for (int from = 0, to = 0; from < n; from = to) {
            Level level = members.get(from).level();
            do {
                keys[to] = visibleOrder(members.get(to)) << INDEX_BITS | to;
            } while (++to < n && members.get(to).level() == level);
            Arrays.sort(keys, from, to);
            for (int i = from; i < to; i++) out.add(members.get((int) keys[i] & INDEX_MASK));
        }
        return out;
    }

    private static final int INDEX_BITS = 24;
    private static final int INDEX_MASK = (1 << INDEX_BITS) - 1;

    /** Vanilla's order of {@code @e} inside a level (overridden by model tests without mixins). */
    protected long visibleOrder(Entity entity) {
        return ((FunctionPassMark) entity).fabrolia$visibleOrder();
    }

    /** For guards only: excludes resting entities. */
    static FunctionPartition island(RegionizedServer rs, IslandRegistry.PIsland island) {
        return new IslandPartition(rs, island, null);
    }

    /** {@code resting}: predicate for resting entities its lines may ask for, or null for none. */
    static FunctionPartition island(RegionizedServer rs, IslandRegistry.PIsland island, Predicate<Entity> resting) {
        return new IslandPartition(rs, island, resting);
    }

    static final class IslandPartition extends FunctionPartition {
        final RegionizedServer rs;
        final IslandRegistry.PIsland island;
        private final Predicate<Entity> resting;

        IslandPartition(RegionizedServer rs, IslandRegistry.PIsland island, Predicate<Entity> resting) {
            this.rs = rs;
            this.island = island;
            this.resting = resting;
        }

        @Override
        protected List<Entity> candidates() {
            ThreadedRegionizer regionizer = rs.regionizer();
            ArrayList<Entity> out = new ArrayList<>();
            EpochDomain d = island.domain;
            for (LongIterator it = island.cells.iterator(); it.hasNext(); ) {
                long cell = it.nextLong();
                addRegion(out, regionizer.peekByGridKey(cell), d, rs.level);
                // Chunks with selectable entities are FULL, so their cell is in island.cells.
                if (resting != null) {
                    RestingEntities.forEach(rs.level, cell, e -> {
                        if (live(e) && resting.test(e) && owns(e)) out.add(e);
                    });
                }
            }
            for (LongIterator it = island.haloCells.iterator(); it.hasNext(); ) {
                addRegion(out, regionizer.peekByGridKey(it.nextLong()), d, rs.level);
            }
            return out;
        }

        @Override
        protected FunctionPassMark.Claim claim(Entity entity, long passId) {
            // Take the pass even on a duplicate: after a wake-up Main must not recover it.
            FunctionPassMark.Claim claim = super.claim(entity, passId);
            if (entity instanceof RestingEntities.Rests member) {
                long tick = island.domain.unitGameTime;
                if (member.fabrolia$restingHead() == tick) return FunctionPassMark.Claim.TAKEN;
                if (member.fabrolia$restingSpot() != null) member.fabrolia$restingHead(tick);
            }
            return claim;
        }

        private static void addRegion(List<Entity> out, Region r, EpochDomain d, ServerLevel level) {
            if (r == null || r.domain != d || r.state() != RegionState.ACTIVE) return;
            for (Entity e : r.entities) {
                if (live(e) && listedHere(e, level, r) && tickOwnedByCurrentThread(e)) out.add(e);
            }
        }

        @Override
        public boolean owns(Entity entity) {
            if (entity.level() != rs.level) return false;
            if (RestingEntities.restsOn(entity, rs, island)) return true;
            long key = ((RegionKeyed) entity).fabrolia$getRegionKey();
            if (key == RegionKeyed.NO_REGION) return false;
            Region r = rs.regionizer().peekByGridKey(key);
            return r != null && r.domain == island.domain && r.entities.contains(entity);
        }

        @Override
        public boolean ownsChunk(ServerLevel level, int cx, int cz) {
            return level == rs.level && rs.islandOwnerOfChunk(ChunkPos.pack(cx, cz)) == island;
        }

        @Override
        public String describe() {
            return "island#" + island.id + "/g" + island.gen;
        }
    }

    static MainPartition main(MinecraftServer server) {
        return new MainPartition(server, null, null);
    }

    static MainPartition main(MinecraftServer server, Predicate<Entity> resting) {
        return new MainPartition(server, null, resting);
    }

    /** Main remainder restricted to one level (async OFF catch-up); excludes resting entities. */
    static MainPartition mainLevel(MinecraftServer server, ServerLevel level) {
        return new MainPartition(server, level, null);
    }

    static final class MainPartition extends FunctionPartition {
        final MinecraftServer server;
        final ServerLevel only;
        private final Predicate<Entity> resting;

        MainPartition(MinecraftServer server, ServerLevel only, Predicate<Entity> resting) {
            this.server = server;
            this.only = only;
            this.resting = resting;
        }

        static boolean partitioned(RegionizedServer rs) {
            return rs != null && IslandCommands.requiresMainFence(rs);
        }

        /** True if any claimed member lives in a level whose islands may be ticking. */
        boolean hasAsyncLevelMember(Pass pass) {
            for (Entity e : pass.entities) {
                if (e.level() instanceof ServerLevel level && partitioned(RegionScheduler.forLevel(level))) {
                    return true;
                }
            }
            return false;
        }

        private Iterable<ServerLevel> levels() {
            return only != null ? List.of(only) : server.getAllLevels();
        }

        @Override
        protected List<Entity> candidates() {
            ArrayList<Entity> out = new ArrayList<>();
            for (ServerLevel level : levels()) {
                RegionizedServer rs = RegionScheduler.forLevel(level);
                if (only != null || !partitioned(rs)) {
                    level.entityTickList.forEach(e -> {
                        if (live(e) && listedHere(e, level, null)) out.add(e);
                    });
                    if (resting != null) {
                        RestingEntities.forEach(level, e -> {
                            if (live(e) && resting.test(e) && owns(e)) out.add(e);
                        });
                    }
                } else {
                    // Copy-free walk; empty regions are skipped via exact entityCount.
                    EpochDomain global = rs.globalDomain;
                    rs.regionizer().forEachRegion(r -> {
                        if (r.domain != global || r.entityCount.get() == 0L) return;
                        for (Entity e : r.entities) {
                            if (live(e) && listedHere(e, level, r)) out.add(e);
                        }
                    });
                }
            }
            return out;
        }

        @Override
        public boolean owns(Entity entity) {
            if (!(entity.level() instanceof ServerLevel level)) return false;
            if (only != null) return level == only;
            RegionizedServer rs = RegionScheduler.forLevel(level);
            if (!partitioned(rs)) return true;
            long key = ((RegionKeyed) entity).fabrolia$getRegionKey();
            if (key == RegionKeyed.NO_REGION) return false;
            Region r = rs.regionizer().peekByGridKey(key);
            return r != null && r.domain == rs.globalDomain && r.entities.contains(entity);
        }

        @Override
        public boolean ownsChunk(ServerLevel level, int cx, int cz) {
            if (only != null) return level == only;
            RegionizedServer rs = RegionScheduler.forLevel(level);
            return !partitioned(rs) || rs.islandOwnerOfChunk(ChunkPos.pack(cx, cz)) == null;
        }

        @Override
        public String describe() {
            return only != null ? "main/" + only.dimension().identifier() : "main";
        }
    }

    /**
     * Island head membership: excludes players owned by Main (served by {@link
     * IslandFunctionHead#runMainSyncEntityPass}
     * so owner-local guards do not reject their state changes).
     */
    public static boolean tickOwnedByCurrentThread(Entity e) {
        return !(e instanceof ServerPlayer p) || PlayerTurnOwnership.currentThreadOwns(p);
    }

    /** Pass members their partition no longer owned when a line selected them ({@link Pass#select}). */
    public static final LongAdder LOST_MEMBERS = new LongAdder();

    /** Listings that were not membership ({@link #listedHere}); shown by the throttled warning. */
    public static final LongAdder FOREIGN_LISTINGS = new LongAdder();

    /**
     * Verifies {@code e} belongs to {@code level} and (when {@code listed != null}) its region key matches
     * {@code listed.gridKey}. A listing can briefly outlive ownership during dimension changes or portal transfers,
     * which would cause owner-local guards to fail if claimed here.
     */
    private static boolean listedHere(Entity e, ServerLevel level, Region listed) {
        if (e.level() == level
                && (listed == null || ((RegionKeyed) e).fabrolia$getRegionKey() == listed.gridKey)) {
            return true;
        }
        FOREIGN_LISTINGS.increment();
        ThrottledLog.warn(LOGGER, "function-partition-foreign-listing",
                e.getType() + "/" + (e.level() == level),
                "[functions] {} #{} is listed in {} (region key {}) but is of {} with key {}: not a member of this pass"
                        + " ({} such listings so far)",
                e.getType(), e.getId(), level.dimension().identifier(),
                listed == null ? "tick list" : Long.toString(listed.gridKey),
                e.level() instanceof ServerLevel own ? own.dimension().identifier() : "no server level",
                ((RegionKeyed) e).fabrolia$getRegionKey(), FOREIGN_LISTINGS.sum());
        return false;
    }

    private static boolean live(Entity e) {
        if (e.isRemoved()) return false;
        ParallelProcessor.TickGuard guard = (ParallelProcessor.TickGuard) e;
        return (!EntityTickLease.anyArrivalPending() || !guard.fabrolia$tickLease().isArrivalPending())
                && !guard.fabrolia$isPortalPending();
    }

    static FunctionPartition mainSyncTree(Entity root, IslandRegistry.PIsland heldIsland) {
        return new MainSyncTreePartition(root, heldIsland);
    }

    /**
     * Entity tree (root and passengers) whose MAIN_SYNC body physical Main is about to run under
     * {@code heldIsland}'s claim (null: global lane).
     */
    static class MainSyncTreePartition extends FunctionPartition {
        final Entity root;
        final IslandRegistry.PIsland heldIsland;

        MainSyncTreePartition(Entity root, IslandRegistry.PIsland heldIsland) {
            this.root = root;
            this.heldIsland = heldIsland;
        }

        @Override
        protected List<Entity> candidates() {
            ArrayList<Entity> out = new ArrayList<>(2);
            root.getSelfAndPassengers().forEach(e -> {
                // One lagging member does not make a newborn passenger owe a pass.
                if (live(e) && !RestingEntities.holds(e) && ((FunctionPassMark) e).fabrolia$functionPassOwed()) {
                    out.add(e);
                }
            });
            return out;
        }

        @Override
        public boolean owns(Entity e) {
            // root's passenger subtree; root may itself ride a vehicle when handed over by a region worker.
            for (Entity v = e; v != null; v = v.getVehicle()) {
                if (v == root) return true;
            }
            return false;
        }

        @Override
        public boolean ownsChunk(ServerLevel level, int cx, int cz) {
            if (IslandCommands.fenceWindowHeld()) return true;
            RegionizedServer rs = RegionScheduler.forLevel(level);
            if (rs == null || rs.currentThreadHoldsAllClaims()) return true;
            IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(ChunkPos.pack(cx, cz));
            return owner == heldIsland && (owner == null || IslandCommands.mainHolds(owner));
        }

        @Override
        public String describe() {
            return "main-sync " + root;
        }
    }

    /**
     * Removed player still in the player list (death screen or End credits): vanilla {@code @a} still
     * finds it, so Main runs its lines before its listener tick under its last island's claim.
     */
    static FunctionPartition removedPlayer(ServerPlayer player, IslandRegistry.PIsland heldIsland) {
        return new MainSyncTreePartition(player, heldIsland) {
            @Override
            protected List<Entity> candidates() {
                return List.of(player);
            }

            @Override
            boolean holdsRemoved() {
                return true;
            }
        };
    }
}

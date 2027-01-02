package com.axalotl.fabrolia.common.regions;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Runtime ownership envelope of an owner-local function body (island head pass, Main remainder pass,
 * or inline owner-local worker call). Guards turn any miss of the static proof into a fail-stop.
 * Stored in a plain field on region worker threads or a Main-confined static field to avoid shared
 * cache lines on hot chunk guards.
 */
public final class IslandFunctionScope {

    /** Scope of the single non-worker executor (physical Main). */
    private static FunctionPartition nonWorkerScope;
    private static Thread nonWorkerThread;

    private IslandFunctionScope() {}

    /** The partition whose owner-local body runs on this thread, or null. */
    public static FunctionPartition current() {
        Thread t = Thread.currentThread();
        if (t instanceof RegionWorkerThread w) return w.functionScope;
        return t == nonWorkerThread ? nonWorkerScope : null;
    }

    public static void run(FunctionPartition partition, Runnable body) {
        Thread t = Thread.currentThread();
        if (t instanceof RegionWorkerThread w) {
            FunctionPartition previous = w.functionScope;
            w.functionScope = partition;
            try {
                CommandState.read(body);
            } finally {
                w.functionScope = previous;
            }
            return;
        }
        Thread previousThread = nonWorkerThread;
        if (previousThread != null && previousThread != t) {
            throw new IllegalStateException("owner-local function scope entered on " + t.getName()
                    + " while " + previousThread.getName() + " holds the non-worker scope");
        }
        FunctionPartition previous = nonWorkerScope;
        nonWorkerThread = t;
        nonWorkerScope = partition;
        try {
            CommandState.read(body);
        } finally {
            nonWorkerScope = previous;
            nonWorkerThread = previous == null ? null : t;
        }
    }

    /** Temporarily leaves the scope for a non-owner-local body (fenced Main escalation). */
    public static void runUnscoped(Runnable body) {
        Thread t = Thread.currentThread();
        if (t instanceof RegionWorkerThread w) {
            FunctionPartition previous = w.functionScope;
            w.functionScope = null;
            try {
                body.run();
            } finally {
                w.functionScope = previous;
            }
            return;
        }
        if (nonWorkerThread != t) {
            body.run();
            return;
        }
        FunctionPartition previous = nonWorkerScope;
        nonWorkerScope = null;
        try {
            body.run();
        } finally {
            nonWorkerScope = previous;
        }
    }

    /**
     * Runs an owner-local reward inline inside the enclosing pass or current venue's partition if
     * it owns {@code player}; returns the partition used, or null when the caller must route it.
     */
    public static FunctionPartition runOwnerLocalReward(MinecraftServer server, ServerPlayer player,
                                                        CommandFunction<CommandSourceStack> function,
                                                        Runnable body) {
        return FunctionAnalyzer.withExactOwnerLocalProof(server.getFunctions(), function, proven -> {
            if (!proven) return null;
            FunctionPartition partition = current();
            if (partition == null) {
                partition = Thread.currentThread() instanceof RegionWorkerThread
                        ? partitionOfCurrentWorker(server) : mainPartitionFor(server, player);
            }
            if (!partition.owns(player)) return null;
            run(partition, body);
            return partition;
        });
    }

    /** Main's partition for {@code player}: its island if Main holds that island's claim, else Main's remainder. */
    private static FunctionPartition mainPartitionFor(MinecraftServer server, ServerPlayer player) {
        if (player.level() instanceof ServerLevel level) {
            RegionizedServer rs = RegionScheduler.forLevel(level);
            IslandRegistry.PIsland island = rs == null ? null
                    : rs.islandOwnerOfChunk(player.chunkPosition().pack());
            if (island != null && IslandCommands.mainHolds(island)) {
                return FunctionPartition.island(rs, island);
            }
        }
        return FunctionPartition.main(server);
    }

    /** Partition of the entity context this region worker currently executes for. */
    public static FunctionPartition partitionOfCurrentWorker(MinecraftServer server) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread w)) {
            throw new IllegalStateException("not a region worker: " + Thread.currentThread().getName());
        }
        Region region = w.currentRegion;
        EpochDomain domain = region != null ? region.domain : w.currentDomain;
        IslandRegistry.PIsland owner = domain != null ? domain.owner : null;
        if (owner == null) return FunctionPartition.main(server);
        RegionizedServer rs = RegionScheduler.forLevel(owner.domainLevel());
        if (rs == null) {
            throw new IllegalStateException("island#" + owner.id + " has no live level runtime");
        }
        return FunctionPartition.island(rs, owner);
    }

    /** Publish a fail-stop and throw: the owner-local proof was violated. */
    public static RuntimeException violation(FunctionPartition partition, String what) {
        IllegalStateException failure = new IllegalStateException(
                "owner-local function body (" + partition.describe() + ") attempted " + what
                        + "; the function plan proved this impossible");
        Throwable winner = RegionScheduler.publishFatalAndSelectWinner(failure);
        if (winner instanceof RuntimeException re) throw re;
        if (winner instanceof Error err) throw err;
        throw failure;
    }

    /**
     * While Main holds the all-island fence, no access races an island tick, so a Main remainder pass
     * reaching an entity/chunk whose owner changed after the pass opened runs like vanilla.
     */
    private static boolean fencedMain(FunctionPartition p) {
        return p instanceof FunctionPartition.MainPartition && IslandCommands.fenceWindowHeld();
    }

    public static void checkEntity(Entity entity, String what) {
        FunctionPartition p = current();
        if (p != null && !p.owns(entity) && !fencedMain(p)) {
            throw violation(p, what + " on non-owned entity " + entity);
        }
    }

    public static void checkChunk(ServerLevel level, int cx, int cz, ChunkStatus status) {
        // A structure predicate reads referenced start chunks up to 8 chunks away; starts are built at generation/load.
        if (status == ChunkStatus.STRUCTURE_STARTS) return;
        FunctionPartition p = current();
        if (p != null && !p.ownsChunk(level, cx, cz) && !fencedMain(p)) {
            throw violation(p, "chunk access " + level.dimension().identifier() + " [" + cx + "," + cz + "]");
        }
    }

    public static void forbid(String what) {
        FunctionPartition p = current();
        if (p != null) throw violation(p, what);
    }
}

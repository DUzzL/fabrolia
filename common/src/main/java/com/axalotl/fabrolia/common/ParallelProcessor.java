package com.axalotl.fabrolia.common;

import com.axalotl.fabrolia.api.utils.FabroliaCompatible;
import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelTickPassengerInvoker;
import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer;
import com.axalotl.fabrolia.common.parallelised.utils.FabroliaNavAudit;
import com.axalotl.fabrolia.common.regions.ChunkDelivery;
import com.axalotl.fabrolia.common.regions.EntityTickLease;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.FlatOwnerTasks;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry.PIsland;
import com.axalotl.fabrolia.common.regions.IslandTickUnit.AttemptReceipt;
import com.axalotl.fabrolia.common.regions.NetherPortalPlayerAccess;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.StopAfterFailure;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.EndPortalBlock;
import net.minecraft.world.level.block.NetherPortalBlock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static com.axalotl.fabrolia.common.utils.TickStats.*;

public final class ParallelProcessor {

    private ParallelProcessor() {}

    public interface TickGuard extends SyncItemPickup.PortalReservation {
        /** Entity has a portal teleport queued on main and must stop simulating until resolved. */
        @Override
        default boolean fabrolia$isPortalPending() { return false; }
        default void fabrolia$setPortalPending(boolean pending) {}
        @Override
        default boolean fabrolia$isPortalResolutionOwner() { return false; }
        /**
         * Negative cache for {@code NetherPortalPlayerAccess} custody: false proves not captured
         * (avoiding the global CAMERAS monitor on entity-pair pushes); true means consult the map.
         */
        default boolean fabrolia$mayBePortalCaptured() { return true; }
        default void fabrolia$setPortalCaptured(boolean captured) {}

        EntityTickLease fabrolia$tickLease();
        default boolean fabrolia$tryBeginTick() { return fabrolia$tickLease().tryBegin(); }
        default void fabrolia$endTick() { fabrolia$tickLease().end(); }
        /** Immutable class/type flags ({@code SYNC_*}; negative until computed). */
        byte fabrolia$getSyncCache();
        void fabrolia$setSyncCache(byte v);
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(ParallelProcessor.class);

    private static volatile MinecraftServer server;

    public static MinecraftServer getServer() { return server; }

    public static volatile ExecutorService executor;
    private static volatile boolean isShuttingDown = false;
    private static volatile boolean runtimesEnded = false;

    public static boolean serverStopping(MinecraftServer target) {
        return target.isStopped() || target == server && isShuttingDown;
    }

    /**
     * The runtimes of the stopping server are gone: its thread saves the world and may block
     * without polling tasks, so off-thread calls run on their caller again.
     */
    public static boolean runtimesEnded(MinecraftServer target) {
        return target == server && runtimesEnded;
    }

    public static final MobCategory[] CATEGORIES = MobCategory.values();

    private static final Class<?>[] BLOCKED_BASE_CLASSES = {
            AbstractBoat.class,
            FallingBlockEntity.class,
            Shulker.class,
            Enderman.class,
            Boat.class,
            Projectile.class,
            ServerPlayer.class,
            AbstractMinecart.class
    };

    private static final ClassValue<Boolean> BLOCKED_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> cls) {
            for (Class<?> base : BLOCKED_BASE_CLASSES) {
                if (base.isAssignableFrom(cls)) return Boolean.TRUE;
            }
            return Boolean.FALSE;
        }
    };

    private static boolean isBlocked(Class<?> cls) {
        return BLOCKED_CACHE.get(cls);
    }

    private static final ClassValue<Boolean> FABROLIA_API_COMPATIBLE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> cls) {
            return cls.isAnnotationPresent(FabroliaCompatible.class);
        }
    };

    public static boolean entitySupportsFabroliaApi(Entity entity) {
        return !"minecraft".equals(EntityType.getKey(entity.getType()).getNamespace())
                && !FABROLIA_API_COMPATIBLE.get(entity.getClass());
    }

    private static final byte SYNC_CLASS_BLOCKED = 1;
    private static final byte SYNC_API_UNSUPPORTED = 2;

    /** Fixed for the entity's life; config and mutable passengers are never cached here. */
    private static byte immutableTypeFlags(Entity entity) {
        if (!(entity instanceof TickGuard guard)) return computeImmutableTypeFlags(entity);
        byte cached = guard.fabrolia$getSyncCache();
        if (cached < 0) {
            cached = computeImmutableTypeFlags(entity);
            guard.fabrolia$setSyncCache(cached);
        }
        return cached;
    }

    private static byte computeImmutableTypeFlags(Entity entity) {
        return (byte) ((isBlocked(entity.getClass()) ? SYNC_CLASS_BLOCKED : 0)
                | (entitySupportsFabroliaApi(entity) ? SYNC_API_UNSUPPORTED : 0));
    }

    public static void setServer(MinecraftServer server) {
        RegionScheduler.forgetFinalSave();
        ParallelProcessor.server = server;
        NetherPortalTransfers.init(server);
        FlatOwnerTasks.start(server);
    }

    public static void setupThreadPool(int parallelism) {
        ExecutorService created = createPool(parallelism);
        executor = created;
        runtimesEnded = false;
        isShuttingDown = false;
    }


    private static ForkJoinPool createPool(int parallelism) {
        return new ForkJoinPool(parallelism, fabroliaWorkerFactory(),
                ParallelProcessor::fabrolia$failStopUncaught,
                /* asyncMode       */ true,
                /* corePoolSize    */ parallelism,
                /* maximumPoolSize */ parallelism,
                /* minimumRunnable */ 1,
                /* saturate        */ pool -> true,
                /* keepAliveTime   */ 60L, TimeUnit.SECONDS);
    }

    private static final AtomicInteger WORKER_COUNTER = new AtomicInteger();

    private static ForkJoinPool.ForkJoinWorkerThreadFactory fabroliaWorkerFactory() {
        int priority = FabroliaConfig.getThreadPriority();
        return pool -> {
            FabroliaForkJoinWorkerThread t = new FabroliaForkJoinWorkerThread(pool);
            t.setDaemon(true);
            t.setPriority(priority);
            t.setUncaughtExceptionHandler(ParallelProcessor::fabrolia$failStopUncaught);
            return t;
        };
    }

    private static void fabrolia$failStopUncaught(Thread thread, Throwable thrown) {
        Throwable winner = RegionScheduler.publishFatalAndSelectWinner(thrown);
        try {
            LOGGER.error("Uncaught exception in thread {}", thread.getName(), thrown);
        } catch (Throwable diagnosticFailure) {
            FailStops.mergeFailure(winner, diagnosticFailure);
        }
    }

    private static final class FabroliaForkJoinWorkerThread extends ForkJoinWorkerThread {
        FabroliaForkJoinWorkerThread(ForkJoinPool pool) {
            // No group of its own: inherits the server thread's, by which NeoForge tells the logical side.
            super(null, pool, false);
        }

        @Override
        protected void onStart() {
            super.onStart();
            setName("Fabrolia-Tick-Pool-Thread-" + WORKER_COUNTER.getAndIncrement());
        }
    }

    public static boolean isServerExecutionThread() {
        Thread t = Thread.currentThread();
        return t instanceof FabroliaForkJoinWorkerThread || RegionScheduler.isRegionWorker(t);
    }

    public static int getPoolSize() {
        return executor instanceof ForkJoinPool pool ? pool.getParallelism() : 0;
    }

    public static void onEntityTickBatchEnd(long batchStartNanos) {
        // Each fallible stage is gated against the generation fatal cut before entering.
        // applyDeferred never acquires a fence; fire-time awards already ran on each player's owner.
        RegionScheduler.runSuccessBodyIfHealthy(AdvancementBuffer::applyDeferred);
        var srcLevel = RegionScheduler.mainCurrentLevel;
        if (srcLevel != null) {
            if ((srcLevel.getGameTime() & 255) == 17 && srcLevel instanceof FabroliaNavAudit audit) {
                RegionScheduler.runSuccessBodyIfHealthy(audit::fabrolia$sweepNavLeaks);
            }
            var srcRs = RegionScheduler.forLevel(srcLevel);
            if (srcRs != null) {
                RegionScheduler.runSuccessBodyIfHealthy(srcRs::sealGlobalStage);
            }
        }
        // Rerouted region tasks (for regions already DONE this epoch) must land same-tick.
        RegionScheduler.runSuccessBodyIfHealthy(RegionScheduler::drainMainSafeNow);
        long elapsed = System.nanoTime() - batchStartNanos;
        RegionScheduler.commitSuccessIfHealthy(() -> {
            if (RECORDING_TICKS_LEFT.get() > 0) {
                TOTAL_BATCH_WALL_NS.addAndGet(elapsed);
            }
        });
    }

    public static void pumpUntilDone(CompletableFuture<?> future) {
        pumpUntilDone(future, false);
    }

    /**
     * When {@code serviceRoutedCommands} is true, main also drains the routed-command batch while
     * waiting, avoiding main ⇄ coordinator deadlock when an awaited island unit parks in
     * {@code IslandCommands.routeCommandBlock}. Only legal while main holds no claims and no
     * global-lane body is executing.
     */
    public static void pumpUntilDone(CompletableFuture<?> future, boolean serviceRoutedCommands) {
        pumpUntilDone0(future, null, serviceRoutedCommands);
    }

    /** Poll-only receipt: unlike CompletableFuture, cannot run user callbacks before notification. */
    public static void pumpUntilDone(AttemptReceipt receipt, boolean serviceRoutedCommands) {
        pumpUntilDone0(null, receipt, serviceRoutedCommands);
    }

    private static void pumpUntilDone0(
            CompletableFuture<?> future, AttemptReceipt receipt, boolean serviceRoutedCommands) {
        MinecraftServer s = server;
        if (s != null && s.isSameThread()) {
            // Never drain s.pollTask() (MinecraftServer queue) here: arbitrary mod/Carpet tasks
            // can acquire the ChunkMap monitor and park on this pool, deadlocking workers waiting
            // on ChunkMap. Drain per-level mainThreadProcessor instead (chunk completion callbacks
            // only, bounded hold time) so off-thread cold getChunk ticket schedules can complete.
            s.blockingCount++;
            try {
                final Thread pumpWaiter = Thread.currentThread();
                if (future != null) {
                    future.whenComplete((v, t) -> LockSupport.unpark(pumpWaiter));
                }
                // Brief spin avoids 100µs park overshoot on short barriers before falling back to park.
                long spinUntil = System.nanoTime() + 40_000L;
                while (!(future != null ? future.isDone() : receipt.isDone())) {
                    RegionScheduler.throwWorkerFailureIfAny();
                    boolean drained = RegionScheduler.drainReadyMainSyncTicks();
                    if (RegionScheduler.drainReadyMainTracking()) drained = true;
                    // Service one explicit main-only/main-safe job; autonomous work stays worker-owned.
                    if (RegionScheduler.stealOneRegionTask()) {
                        drained = true;
                    }
                    for (ServerLevel level : s.getAllLevels()) {
                        if (RegionScheduler.callSuccessBooleanIfHealthy(
                                () -> level.getChunkSource().mainThreadProcessor.pollTask())) {
                            drained = true;
                        }
                    }
                    // Run every iteration (internally throttled to 2ms) so a busy main cannot starve healing.
                    RegionScheduler.healColorGate();
                    if (serviceRoutedCommands && IslandCommands.hasRoutedPending()) {
                        long ran0 = IslandCommands.routedExecuted();
                        IslandCommands.drainRoutedBatch();
                        // Bodies deferred for a player's doTick stay queued; that is not progress.
                        drained = IslandCommands.routedExecuted() != ran0;
                    }
                    if (!drained) {
                        RegionScheduler.callSpareWorker();
                        if (System.nanoTime() < spinUntil) {
                            Thread.onSpinWait();
                        } else {
                            LockSupport.parkNanos("Fabrolia pumpUntilDone", 100_000L);
                        }
                    }
                }
            } finally {
                s.blockingCount--;
            }
        } else {
            long spinUntil = System.nanoTime() + 30_000L;
            long shutdownAbandonAt = 0;
            while (!(future != null ? future.isDone() : receipt.isDone())) {
                RegionScheduler.throwWorkerFailureIfAny();
                if (System.nanoTime() < spinUntil) {
                    Thread.onSpinWait();
                } else {
                    LockSupport.parkNanos("Fabrolia pumpUntilDone off-main", 25_000L);
                }
                // After scheduler teardown the completer may be gone; abandon after 5s grace.
                if (!RegionScheduler.isActive()) {
                    long now = System.nanoTime();
                    if (shutdownAbandonAt == 0) {
                        shutdownAbandonAt = now + 5_000_000_000L;
                    } else if (now > shutdownAbandonAt) {
                        throw new IllegalStateException(
                                "pumpUntilDone lost its completer after scheduler stop on "
                                        + Thread.currentThread().getName());
                    }
                }
            }
        }
        RegionScheduler.throwWorkerFailureIfAny();
        if (receipt != null) {
            receipt.throwIfFailed();
            return;
        }
        try {
            future.join();
        } catch (CompletionException wrapped) {
            Throwable original = wrapped.getCause();
            FailStops.<RuntimeException>rethrow(original == null ? wrapped : original);
        }
    }

    /**
     * Region-mode gate: entities that must tick on main even when reached by a region task
     * (trees containing a player, unsupported modded API contracts, or Wither/Dragon).
     * Flat-pool class blacklists and synchronizedEntities config are intentionally ignored here
     * because region tasks are already serial per island.
     */
    public static boolean requiresMainThread(Entity entity) {
        // Wither tracking/visibility teardown mutates its boss event; keep the whole tree on main.
        return requiresMainThreadTree(entity);
    }

    /** Uncached because vanilla ticks passengers from the root and the passenger tree is mutable. */
    public static boolean containsServerPlayerTick(Entity entity) {
        if (entity instanceof ServerPlayer) return true;
        // Use final getPassengers() rather than overridable predicates that modded entities can skew.
        for (Entity passenger : entity.getPassengers()) {
            if (containsServerPlayerTick(passenger)) return true;
        }
        return false;
    }

    /**
     * True when {@code entity} or a passenger sleeps in a bed outside {@code owner}'s island:
     * vanilla {@code stopSleeping} writes {@code BedBlock.OCCUPIED=false} at the remembered bed,
     * which would mutate a foreign island unless run under the global fence.
     */
    public static boolean sleepsOutsideIsland(Entity entity, RegionizedServer runtime, PIsland owner) {
        if (runtime == null) return false;
        if (entity instanceof LivingEntity living) {
            Optional<BlockPos> bed = living.getSleepingPos();
            if (bed.isPresent() && runtime.islandOwnerOfChunk(ChunkPos.pack(bed.get())) != owner) {
                return true;
            }
        }
        for (Entity passenger : entity.getPassengers()) {
            if (sleepsOutsideIsland(passenger, runtime, owner)) return true;
        }
        return false;
    }

    /**
     * True when a non-player in {@code entity}'s tree has an End-gateway or modded portal process:
     * those can load distant chunks or build exits in another domain and must run under the global
     * fence. Players use {@code PlayerDimensionTransition.deferPortal}.
     */
    public static boolean usesDistantPortal(Entity entity) {
        if (!(entity instanceof ServerPlayer)) {
            var process = entity.portalProcess;
            if (process != null
                    && !(process.portal instanceof NetherPortalBlock)
                    && !(process.portal instanceof EndPortalBlock)) {
                return true;
            }
        }
        for (Entity passenger : entity.getPassengers()) {
            if (usesDistantPortal(passenger)) return true;
        }
        return false;
    }

    /**
     * True when a non-player tree holds a non-Nether portal process and has a spectator follower:
     * vanilla {@code teleportSpectators} mutates main-held spectators in the same call, requiring
     * the global fence. Nether portals capture followers in {@code NetherPortalPlayerAccess}.
     */
    public static boolean leadsSpectatorsThroughPortal(Entity entity) {
        return usesNonNetherPortal(entity) && hasSpectatorFollower(entity);
    }

    private static boolean usesNonNetherPortal(Entity entity) {
        if (!(entity instanceof ServerPlayer)) {
            var process = entity.portalProcess;
            if (process != null && !(process.portal instanceof NetherPortalBlock)) {
                return true;
            }
        }
        for (Entity passenger : entity.getPassengers()) {
            if (usesNonNetherPortal(passenger)) return true;
        }
        return false;
    }

    private static boolean hasSpectatorFollower(Entity entity) {
        if (NetherPortalPlayerAccess.isPublishedCameraTarget(entity)) {
            return true;
        }
        for (Entity passenger : entity.getPassengers()) {
            if (hasSpectatorFollower(passenger)) return true;
        }
        return false;
    }

    /**
     * True when a pet may teleport to its same-dimension owner and the landing area around the
     * owner crosses outside {@code owner}'s island, requiring the global fence.
     */
    public static boolean teleportsToOwnerOutsideIsland(Entity entity, RegionizedServer runtime, PIsland owner) {
        if (runtime == null || !(entity instanceof TamableAnimal pet)) return false;
        LivingEntity petOwner = pet.getOwner();
        if (petOwner == null || pet.unableToMoveToOwner() || !pet.shouldTryTeleportToOwner()) return false;
        // Landing tries +-3 blocks plus 1 block of collision/path-type reads: check the corner chunks.
        BlockPos target = petOwner.blockPosition();
        for (int dx = -4; dx <= 4; dx += 8) {
            for (int dz = -4; dz <= 4; dz += 8) {
                long chunk = ChunkPos.pack((target.getX() + dx) >> 4, (target.getZ() + dz) >> 4);
                if (runtime.islandOwnerOfChunk(chunk) != owner) return true;
            }
        }
        return false;
    }

    /**
     * True when a leash in {@code entity}'s tree targets a same-level holder or fence knot in
     * another island: {@code Leashable.tickLeash} may mutate or remove the knot there.
     */
    public static boolean leashedOutsideIsland(Entity entity, RegionizedServer runtime, PIsland owner) {
        if (runtime == null) return false;
        if (entity instanceof Leashable leashable) {
            var leash = leashable.getLeashData();
            if (leash != null) {
                Entity holder = leash.leashHolder;
                BlockPos fence = null;
                if (leash.delayedLeashInfo != null) {
                    fence = leash.delayedLeashInfo.right().orElse(null);
                    if (holder == null) {
                        holder = leash.delayedLeashInfo.left().map(runtime.level::getEntity).orElse(null);
                    }
                }
                if (holder != null && holder.level() == runtime.level
                        && runtime.islandOwnerOfChunk(holder.chunkPosition().pack()) != owner
                        || fence != null && runtime.islandOwnerOfChunk(ChunkPos.pack(fence)) != owner) {
                    return true;
                }
            }
        }
        for (Entity passenger : entity.getPassengers()) {
            if (leashedOutsideIsland(passenger, runtime, owner)) return true;
        }
        return false;
    }

    /**
     * True when a non-player in {@code entity}'s tree holds an End-portal process in the End:
     * vanilla reads/loads the Overworld spawn chunk, which may belong to another island.
     */
    public static boolean exitsTheEnd(Entity entity) {
        if (!(entity instanceof ServerPlayer)) {
            var process = entity.portalProcess;
            if (process != null
                    && process.portal instanceof EndPortalBlock
                    && entity.level().dimension() == Level.END) {
                return true;
            }
        }
        for (Entity passenger : entity.getPassengers()) {
            if (exitsTheEnd(passenger)) return true;
        }
        return false;
    }

    /** Vanilla ticks a vehicle's live passenger tree, not just its root. */
    public static boolean containsCopperGolemTree(Entity entity) {
        if (entity instanceof CopperGolem) return true;
        var passengers = entity.getPassengers();
        for (int i = 0; i < passengers.size(); i++) {
            if (containsCopperGolemTree(passengers.get(i))) return true;
        }
        return false;
    }

    /** Inspect the raw cut before any entity ticks (even a parallel entity can break a golem's chest). */
    public static boolean flatCutRequiresSerialTicks(Iterable<Entity> members) {
        if (FabroliaConfig.disabled) return false;
        for (Entity entity : members) {
            if (containsCopperGolemTree(entity)) return true;
        }
        return false;
    }

    public static boolean shouldTickSynchronously(Entity entity) {
        if (isShuttingDown || FabroliaConfig.disabled) return true;
        if (containsMainOwnedTrackingEntity(entity)) return true;
        if (containsServerPlayerTick(entity)) {
            return true;
        }
        return containsPoolSynchronizedEntity(entity);
    }

    private static boolean containsPoolSynchronizedEntity(Entity entity) {
        if (immutableTypeFlags(entity) != 0
                || FabroliaConfig.isEntitySynchronized(EntityType.getKey(entity.getType()))) {
            return true;
        }
        for (Entity passenger : entity.getPassengers()) {
            if (containsPoolSynchronizedEntity(passenger)) return true;
        }
        return false;
    }

    private static boolean requiresMainThreadTree(Entity entity) {
        if (entity instanceof WitherBoss || entity instanceof EnderDragon
                || entity instanceof ServerPlayer
                || (immutableTypeFlags(entity) & SYNC_API_UNSUPPORTED) != 0) return true;
        for (Entity passenger : entity.getPassengers()) {
            if (requiresMainThreadTree(passenger)) return true;
        }
        return false;
    }

    /** {@link #requiresMainThread} without its {@link ServerPlayer} clause. */
    public static boolean requiresMainThreadBesidesPlayers(Entity entity) {
        if (entity instanceof WitherBoss || entity instanceof EnderDragon
                || (!(entity instanceof ServerPlayer)
                    && (immutableTypeFlags(entity) & SYNC_API_UNSUPPORTED) != 0)) return true;
        for (Entity passenger : entity.getPassengers()) {
            if (requiresMainThreadBesidesPlayers(passenger)) return true;
        }
        return false;
    }

    private static boolean containsMainOwnedTrackingEntity(Entity entity) {
        if (entity instanceof WitherBoss || entity instanceof EnderDragon) return true;
        for (Entity passenger : entity.getPassengers()) {
            if (containsMainOwnedTrackingEntity(passenger)) return true;
        }
        return false;
    }

    /** True only inside an entity tick, distinguishing real ticks from teleport setOldPosAndRot calls. */
    public static final ThreadLocal<Boolean> IN_ENTITY_TICK = ThreadLocal.withInitial(() -> false);

    public static void tickEntity(ServerLevel world, Entity entity, boolean fabrolia) {
        tickEntityVanillaGuarded(world, entity, fabrolia);
    }

    /** Runs a root entity tick inside vanilla's {@code guardEntityTick} crash boundary. */
    public static void tickEntityVanillaGuarded(ServerLevel world, Entity entity, boolean fabrolia) {
        tickVanillaGuarded(world, entity, fabrolia, () -> world.guardEntityTick(ticked -> {
            try {
                world.tickNonPassenger(ticked);
            } catch (Throwable thrown) {
                throwOwnFailure(thrown);
            }
        }, entity));
    }

    /**
     * Suppresses a foreign generation-fatal failure inside {@code guardEntityTick} so loaders/mods
     * (e.g. NeoForge's {@code removeErroringEntities}) do not discard this entity; {@link #tickVanillaGuarded}
     * rethrows it outside the guard.
     */
    private static void throwOwnFailure(Throwable thrown) {
        if (RegionScheduler.workerFailureOrNull() == null) FailStops.<RuntimeException>rethrow(thrown);
    }

    /** Runs a deferred passenger tick inside vanilla's {@code guardEntityTick} crash boundary. */
    public static void tickPassengerVanillaGuarded(ServerLevel world, Entity vehicle,
                                                   Entity passenger, boolean fabrolia) {
        tickVanillaGuarded(world, passenger, fabrolia, () -> world.guardEntityTick(ticked -> {
            try {
                ((ServerLevelTickPassengerInvoker) world).fabrolia$tickPassenger(vehicle, ticked);
            } catch (Throwable thrown) {
                throwOwnFailure(thrown);
            }
        }, passenger));
    }

    private static void tickVanillaGuarded(ServerLevel world, Entity entity, boolean fabrolia,
                                           Runnable guardedBody) {
        if (((TickGuard) entity).fabrolia$tickLease().isArrivalPending()) return;
        // Only read nanoTime when recording: concurrent workers contend on macOS's shared clock word.
        boolean recording = RECORDING_TICKS_LEFT.get() > 0;
        long start = recording ? System.nanoTime() : 0L;
        boolean prevInTick = IN_ENTITY_TICK.get();
        IN_ENTITY_TICK.set(Boolean.TRUE);
        Throwable failure = null;
        try {
            RegionScheduler.throwWorkerFailureIfAny();
            guardedBody.run();
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable thrown) {
            // Close start gates before cleanup can expose another root after this failure.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        } finally {
            try {
                IN_ENTITY_TICK.set(prevInTick);
            } catch (Throwable cleanup) {
                failure = FailStops.publishMergedFailure(failure, cleanup);
            }
            if (failure == null) {
                try {
                    if (recording && RECORDING_TICKS_LEFT.get() > 0) {
                        commitTickMetrics(entity.getType(), fabrolia, System.nanoTime() - start);
                    } else {
                        // Still take the success cut so a concurrent fatal failure blocks tails.
                        RegionScheduler.commitSuccessIfHealthy(NO_METRIC_COMMIT);
                    }
                    if (!prevInTick) {
                        // Players publish departure here; non-players remain visible through the claim.
                        NetherPortalTransfers.completeTickLocalDeparture(entity);
                    }
                } catch (Throwable cleanup) {
                    failure = FailStops.publishMergedFailure(failure, cleanup);
                }
            }
            if (!prevInTick && failure != null) {
                try {
                    NetherPortalTransfers.abortTickLocalTransfers();
                } catch (Throwable cleanup) {
                    failure = FailStops.publishMergedFailure(failure, cleanup);
                }
            }
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    private static final Runnable NO_METRIC_COMMIT = () -> {};

    /** Metric map lookups stay outside the success cut; only the atomic adds commit. */
    private static void commitTickMetrics(EntityType<?> type, boolean fabrolia, long elapsedNanos) {
        AtomicLong elapsedMetric;
        AtomicLong countMetric;
        AtomicLong totalElapsedMetric;
        AtomicLong totalCountMetric;
        if (fabrolia) {
            elapsedMetric = FABROLIA_TICK_TIME_NS.computeIfAbsent(type, _ -> new AtomicLong());
            countMetric = FABROLIA_TICK_COUNT.computeIfAbsent(type, _ -> new AtomicLong());
            totalElapsedMetric = TOTAL_FABROLIA_TIME_NS;
            totalCountMetric = TOTAL_FABROLIA_COUNT;
        } else {
            elapsedMetric = TICK_TIME_NS.computeIfAbsent(type, _ -> new AtomicLong());
            countMetric = TICK_COUNT.computeIfAbsent(type, _ -> new AtomicLong());
            totalElapsedMetric = TOTAL_SYNC_TIME_NS;
            totalCountMetric = TOTAL_SYNC_COUNT;
        }
        RegionScheduler.commitSuccessIfHealthy(() -> {
            elapsedMetric.addAndGet(elapsedNanos);
            countMetric.incrementAndGet();
            totalElapsedMetric.addAndGet(elapsedNanos);
            totalCountMetric.incrementAndGet();
        });
    }

    /**
     * Lifecycle boundary at the head of vanilla's {@code stopServer}. Stops both runtimes even on
     * failure; rethrows to abort saving only while a worker may still be running.
     */
    public static void stopServerRuntime() {
        Throwable failure = null;
        isShuttingDown = true;
        // Close any flat advancement tail before disconnect/save even when region threading is off.
        try {
            AdvancementBuffer.drainShutdownPassIfPending();
        } catch (Throwable primary) {
            failure = primary;
        }
        try {
            RegionScheduler.stop();
        } catch (Throwable primary) {
            failure = FailStops.mergeFailure(failure, primary);
        }
        if (failure != null) failure = RegionScheduler.publishFatalAndSelectWinner(failure);
        try {
            stop();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        boolean alone = RegionScheduler.retireForFinalSave(failure != null);
        runtimesEnded = alone;
        if (failure == null) return;
        if (!alone) FailStops.<RuntimeException>rethrow(failure);
        StopAfterFailure.save(server, failure);
    }

    public static void stop() {
        isShuttingDown = true;
        Throwable failure = null;

        ExecutorService stoppingExecutor = executor;
        if (stoppingExecutor != null) {
            LOGGER.info("Waiting for Fabrolia pool to shutdown...");
            boolean shutdownStarted = false;
            try {
                stoppingExecutor.shutdown();
                shutdownStarted = true;
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailure(failure, cleanup);
            }
            boolean interrupted = Thread.interrupted();
            long nextDiagnostic = System.nanoTime() + 15_000_000_000L;
            if (shutdownStarted || stoppingExecutor.isShutdown()) {
                while (!stoppingExecutor.isTerminated()) {
                    try {
                        stoppingExecutor.awaitTermination(1L, TimeUnit.SECONDS);
                    } catch (InterruptedException cleanup) {
                        interrupted = true;
                        failure = FailStops.mergeFailure(failure, cleanup);
                    }
                    long now = System.nanoTime();
                    if (!stoppingExecutor.isTerminated() && now >= nextDiagnostic) {
                        LOGGER.error("Fabrolia pool is still draining accepted work during shutdown; "
                                + "no task will be cancelled");
                        nextDiagnostic = now + 15_000_000_000L;
                    }
                }
            } else {
                failure = FailStops.mergeFailure(failure, new IllegalStateException(
                        "Fabrolia pool rejected shutdown and still accepts work"));
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        try {
            FlatOwnerTasks.closeAdmission();
            failure = FlatOwnerTasks.finish(failure);
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }

        if (failure == null) {
            try {
                RegionScheduler.throwWorkerFailureIfAny();
                NetherPortalTransfers.flushQuiescent();
                AdvancementBuffer.drainShutdownPassIfPending();
                AdvancementBuffer.verifyEmptyAfterShutdown();
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailure(failure, cleanup);
            }
        }
        if (failure != null && (stoppingExecutor == null || stoppingExecutor.isTerminated())) {
            try {
                failure = NetherPortalTransfers.cancelFailedGeneration(failure);
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailure(failure, cleanup);
            }
        }

        try {
            FabroliaConfig.clearCaches();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        try {
            NetherPortalTransfers.shutdown();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        try {
            // Unconditional so no delivery session outlives the server (Carpet fake players skip onDisconnect).
            ChunkDelivery.retireAllForServerStop();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        try {
            FlatOwnerTasks.retire();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        try {
            resetEntityTickStats();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }
}

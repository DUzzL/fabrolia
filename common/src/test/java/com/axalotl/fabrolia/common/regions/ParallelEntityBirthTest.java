package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class ParallelEntityBirthTest {
    private static final ChunkPos WEST = ChunkPos.ZERO, EAST = new ChunkPos(8, 0), FAR = new ChunkPos(24, 0);
    private static final ChunkPos COLD = new ChunkPos(16, 0);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void lateTntWaitsForNextUnitWithoutHoldingBackEitherExistingRoot() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enableEastFullChunk();
            Probe source = f.item(1, WEST), target = f.item(2, EAST);
            FuseTnt newborn = f.init(new FuseTnt(f.level), 3, EAST);
            newborn.setFuse(80);
            source.effect = () -> { source.effect = null; f.add(newborn); };
            f.add(source);
            f.add(target);

            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2), f.visits);
            assertEquals(80, newborn.getFuse());

            f.visits.clear();
            f.orderedPhase();
            assertEquals(List.of(1, 2, 3), f.visits);
            assertEquals(79, newborn.getFuse());
        }
    }

    @Test
    void liveMembersAndNestedWorkDoNotInheritTheBirthDeferral() throws Exception {
        try (Fixture f = new Fixture()) {
            Probe source = f.item(1, WEST), duplicate = f.item(2, EAST), readmitted = f.item(3, EAST);
            Probe fifoBirth = f.item(4, EAST), helperBirth = f.item(5, EAST), arrival = f.item(6, EAST);
            Probe late = f.item(7, EAST), afterBody = f.item(8, EAST);
            // Same numeric ID, different object: the new object's first registration still defers.
            Probe previousIdOwner = f.item(7, EAST);
            f.add(previousIdOwner);
            f.remove(previousIdOwner);
            f.add(source);
            f.add(duplicate);
            f.add(readmitted);
            source.effect = () -> {
                source.effect = null;
                f.add(duplicate);
                f.remove(readmitted);
                f.add(readmitted);
                f.west.queue().submit(() -> f.add(fifoBirth));
                f.west.queue().drain(1);
                var fanIn = new RegionTaskFanIn();
                fanIn.register(() -> f.add(helperBirth)).run();
                fanIn.awaitAndRethrow();
                CrossDimArrivals.PUBLISHING.set(true);
                try { f.add(arrival); }
                finally { CrossDimArrivals.PUBLISHING.remove(); }
                f.add(late);
            };

            f.parallelPhase(() -> f.add(afterBody));
            assertEquals(List.of(1, 2, 3, 4, 5, 6, 8), f.visits);
            f.visits.clear();
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8), f.visits);
        }
    }

    @Test
    void preAndPostHookBirthsWaitButTheEarlierFifoBirthDoesNot() throws Exception {
        try (Fixture f = new Fixture()) {
            Probe source = f.item(1, WEST), target = f.item(2, EAST);
            Probe pre = f.item(3, EAST), post = f.item(4, EAST), fifo = f.item(5, EAST);
            Probe sameCellPre = f.item(6, WEST);
            f.add(source);
            f.add(target);
            f.west.queue().submit(() -> f.add(fifo));
            var hook = new RegionTickHooks.Hook() {
                @Override public void preEntityTick(Region region) {
                    if (region == f.west) {
                        f.add(pre);
                        f.add(sameCellPre);
                    }
                }

                @Override public void postEntityTick(Region region) {
                    if (region == f.west) f.add(post);
                }
            };
            RegionTickHooks.register(hook);
            try { f.parallelPhase(() -> {}); }
            finally { RegionTickHooks.unregister(hook); }

            assertEquals(List.of(1, 2, 5), f.visits);
            f.visits.clear();
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 6, 2, 3, 4, 5), f.visits);
        }
    }

    @Test
    void movingAnUntickedBirthDoesNotChargeTheForeignTimeline() throws Exception {
        try (Fixture f = new Fixture()) {
            Probe source = f.item(1, WEST), anchor = f.item(2, EAST);
            Probe moved = f.item(3, WEST), foreignBirth = f.item(4, FAR);
            f.add(source);
            f.add(anchor);
            source.effect = () -> {
                source.effect = null;
                f.add(moved);
                // This notification must not spend an ordinary tick token on the just-deferred identity.
                f.add(moved);
                moved.state().chunk = FAR;
                f.runtime.reindexMovedTree(moved);
                f.add(foreignBirth);
            };
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2, 3, 4), f.visits);
        }
    }

    @Test
    void coldFirstDestinationDoesNotAdmitTheNewRootWhenItMovesBackIntoTheSourceCut() throws Exception {
        try (Fixture f = new Fixture()) {
            Probe source = f.item(1, WEST), anchor = f.item(2, EAST);
            Probe moved = f.item(3, COLD);
            f.add(source);
            f.add(anchor);
            source.effect = () -> {
                source.effect = null;
                f.add(moved);
                moved.state().chunk = EAST;
                f.runtime.reindexMovedTree(moved);
            };
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2), f.visits);
            f.visits.clear();
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2, 3), f.visits);
        }
    }

    @Test
    void canonicalBirthReceiptPrecedesEvenTheEarlierDuplicateIndexNotification() throws Exception {
        try (Fixture f = new Fixture()) {
            Probe source = f.item(1, WEST), anchor = f.item(2, EAST), newborn = f.item(3, EAST);
            f.add(source);
            f.add(anchor);
            Fixture.insert(new EntityTickList(), newborn); // A standalone list must not spend the witness.
            source.effect = () -> {
                source.effect = null;
                Fixture.insert(f.membership, newborn); // First registrar's notification is deliberately delayed.
                onOtherThread(() -> f.add(newborn));
            };
            f.parallelPhase(() -> {});
            RegionScheduler.onEntityAdd(newborn);
            assertEquals(List.of(1, 2), f.visits);
            f.visits.clear();
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2, 3), f.visits);
        }
    }

    @Test
    void sameThreadCausalHandoffDoesNotInheritTheSourceCut() throws Exception {
        var pool = new RegionWorkerPool(1);
        pool.start();
        try (Fixture f = new Fixture()) {
            Probe source = f.item(1, WEST), anchor = f.item(2, EAST);
            Probe handoffBirth = f.item(3, EAST), bodyBirth = f.item(4, EAST);
            f.add(source);
            f.add(anchor);
            source.effect = () -> {
                source.effect = null;
                pool.runSuccessBodyIfHealthy(() -> pool.wrapCausalHandoff(() -> f.add(handoffBirth)).run());
                f.add(bodyBirth);
            };
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2, 3), f.visits);
            f.visits.clear();
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2, 3, 4), f.visits);
        } finally {
            pool.stop();
        }
    }

    @Test
    void reservedPacketBodyIsPreexistingFifoNotAnEntityBirthSource() throws Exception {
        try (Fixture f = new Fixture()) {
            Probe source = f.item(1, WEST), anchor = f.item(2, EAST);
            Probe packetBirth = f.item(3, EAST), bodyBirth = f.item(4, EAST);
            var player = allocate(ServerPlayer.class);
            var listener = allocate(ServerGamePacketListenerImpl.class);
            set(ServerPlayer.class, player, "connection", listener);
            set(ServerGamePacketListenerImpl.class, listener, "player", player);
            var state = new AsyncIslandPlayerTicks.PlayerState();
            var owner = new IslandPlayerTurnSession.OwnerStamp(player, listener, f.island, 1, 0,
                    f.island.domain, 0, 1, IslandPlayerTurnSession.PlayerKind.REAL);
            assertTrue(state.session.attach(owner));
            state.session.enqueuePacket(owner, new AsyncIslandPlayerTicks.InboundPacket(
                    new BirthPacket(() -> f.add(packetBirth)), listener)).orElseThrow();
            var permit = state.session.tryReserveEarly(owner, 1).orElseThrow();

            var contextType = Class.forName(AsyncIslandPlayerTicks.class.getName() + "$TurnContext");
            var ctor = contextType.getDeclaredConstructor(AsyncIslandPlayerTicks.PlayerState.class, ServerPlayer.class,
                    IslandRegistry.PIsland.class, IslandPlayerTurnSession.OwnerStamp.class,
                    IslandPlayerTurnSession.EarlyPermit.class, boolean.class);
            ctor.setAccessible(true);
            var context = ctor.newInstance(state, player, f.island, owner, permit, false);
            var replay = AsyncIslandPlayerTicks.class.getDeclaredMethod("replayReservedPackets", contextType);
            replay.setAccessible(true);
            f.add(source);
            f.add(anchor);
            source.effect = () -> {
                source.effect = null;
                try {
                    replay.invoke(null, context);
                } catch (InvocationTargetException e) {
                    FailStops.<RuntimeException>rethrow(e.getCause());
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
                f.add(bodyBirth);
            };
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2, 3), f.visits);
            f.visits.clear();
            f.parallelPhase(() -> {});
            assertEquals(List.of(1, 2, 3, 4), f.visits);
        }
    }

    private record BirthPacket(Runnable body) implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {
        @Override public PacketType<? extends Packet<ServerGamePacketListenerImpl>> type() { return null; }
        @Override public void handle(ServerGamePacketListenerImpl listener) { body.run(); }
    }

    @Test
    void anEntityFailureDoesNotLeaveBirthAuthorityOnTheWorker() throws Exception {
        try (Fixture f = new Fixture()) {
            Probe source = f.item(1, WEST);
            var failure = new IllegalStateException("entity failure");
            source.effect = () -> { throw failure; };
            f.add(source);
            f.arm(f.island.domain, true, f.west, f.east);
            f.onWorker(worker -> {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> f.visit(f.west, worker)));
                assertNull(worker.parallelEntityBody);
                assertNull(worker.parallelEntityRootCut);
            });
        }
    }

    @FunctionalInterface
    private interface WorkerAction { void run(RegionWorkerThread worker); }

    private static final class Fixture implements AutoCloseable {
        final List<Integer> visits = new ArrayList<>();
        final SnapshotList membership = new SnapshotList();
        final TestLevel level = allocate(TestLevel.class);
        final TestChunkMap chunkMap = allocate(TestChunkMap.class);
        final RegionizedServer runtime = new RegionizedServer(level, new RegionGrid(3));
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(1, 0);
        final IslandRegistry.PIsland foreign = new IslandRegistry.PIsland(2, 0);
        final Region west, east, far;
        final Map<ServerLevel, RegionizedServer> levels;
        final Object oldActive, oldFailure;
        private long epoch = 8;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            level.visits = visits;
            level.rate = new TickRateManager();
            var chunkSource = allocate(ServerChunkCache.class);
            chunkMap.distance = allocate(TestDistance.class);
            set(ServerChunkCache.class, chunkSource, "chunkMap", chunkMap);
            set(ServerLevel.class, level, "chunkSource", chunkSource);
            set(ServerLevel.class, level, "entityTickList", membership);
            island.level = foreign.level = level;
            runtime.asyncActive = true;
            var ownership = new Long2ObjectOpenHashMap<EpochDomain>();
            ownership.put(runtime.regionizer().grid.keyFor(WEST), island.domain);
            ownership.put(runtime.regionizer().grid.keyFor(EAST), island.domain);
            ownership.put(runtime.regionizer().grid.keyFor(COLD), island.domain);
            ownership.put(runtime.regionizer().grid.keyFor(FAR), foreign.domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", ownership);
            west = runtime.regionFor(WEST);
            east = runtime.regionFor(EAST);
            far = runtime.regionFor(FAR);
            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, "PER_LEVEL");
            oldActive = get(RegionScheduler.class, "active");
            oldFailure = get(RegionScheduler.class, "orphanFatalFailure");
            levels.put(level, runtime);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
            set(RegionScheduler.class, null, "active", true);
        }

        void enableEastFullChunk() throws Exception {
            chunkMap.east = allocate(FullHolder.class);
            chunkMap.east.chunk = allocate(LevelChunk.class);
            chunkMap.distance.eastFull = true;
        }

        Probe item(int id, ChunkPos chunk) throws Exception { return init(allocate(Probe.class), id, chunk); }

        <T extends Entity & TestEntity> T init(T entity, int id, ChunkPos chunk) throws Exception {
            entity.state(new State(this, chunk));
            entity.setId(id);
            set(Entity.class, entity, "passengers", ImmutableList.of());
            set(Entity.class, entity, "chunkPosition", chunk);
            return entity;
        }

        /** Same lease/CAS seam as the transformed list, using Mojang's real linked membership. */
        static void insert(EntityTickList list, Entity entity) {
            var level = entity.level();
            var lease = RegionScheduler.canonicalTickListLease(list, entity, level);
            Object cut = lease == null ? null : RegionScheduler.parallelEntityRootCut(level);
            synchronized (list) {
                list.add(entity);
                if (lease != null) lease.markFirstTickListRegistration(cut);
            }
        }

        void add(Entity entity) {
            insert(membership, entity);
            RegionScheduler.onEntityAdd(entity);
        }

        void remove(Entity entity) {
            membership.remove(entity);
            RegionScheduler.onEntityRemove(entity);
        }

        void arm(EpochDomain domain, boolean parallel, Region... regions) {
            var publication = new EpochDomain.EntityDispatchPublication(parallel);
            domain.entityDispatchPublication = publication;
            domain.epoch = domain.dispatchedEpoch = domain.entityDispatchCutEpoch = epoch;
            if (parallel) {
                domain.entityBarrierArmedEpoch = epoch;
            } else {
                domain.queueOnlyEntityEpoch = domain.islandEntityQueueEpoch = epoch;
                domain.islandEntityQueueBarrier = CompletableFuture.completedFuture(null);
            }
            for (Region region : regions) region.groupedEpoch = epoch;
            publication.accept();
            Region cold = runtime.regionizer().peekByGridKey(runtime.regionizer().grid.keyFor(COLD));
            if (cold != null && cold.domain == domain) ColorGate.tryMarkDoneWithoutPush(cold, runtime);
        }

        /** Deliberately drive the legacy member dispatch, not an autonomous island unit. */
        void parallelPhase(Runnable betweenCells) throws Exception {
            arm(island.domain, true, west, east);
            arm(foreign.domain, true, far);
            onWorker(worker -> {
                assertFalse(ColorGate.eligible(east, runtime));
                visit(west, worker);
                betweenCells.run();
                visit(east, worker);
                visit(far, worker);
            });
            epoch++;
        }

        void orderedPhase() throws Exception {
            arm(island.domain, false, west, east);
            onWorker(worker -> runtime.tickIslandEntitiesInVanillaOrder(island, true));
            epoch++;
        }

        void visit(Region region, RegionWorkerThread worker) {
            assertTrue(ColorGate.eligible(region, runtime));
            assertTrue(region.tryClaim(worker, region.domain, epoch));
            worker.currentRegion = region;
            try {
                region.queue().drain(Integer.MAX_VALUE);
                assertTrue(runtime.runOwedEntityPhase(region));
                runtime.commitEntityPhase(region);
            } finally {
                worker.currentRegion = null;
                region.release(worker);
                region.finishClaimTransaction();
            }
            assertTrue(ColorGate.tryMarkDoneWithoutPush(region, runtime));
        }

        void onWorker(WorkerAction action) throws Exception {
            var task = new FutureTask<Void>(() -> {
                var worker = (RegionWorkerThread) Thread.currentThread();
                worker.currentDomain = island.domain;
                assertTrue(island.unitClaim.compareAndSet(false, true));
                island.noteClaim("parallel-entity-birth-test");
                try { action.run(worker); }
                finally {
                    island.clearClaim();
                    island.unitClaim.set(false);
                    worker.currentDomain = null;
                }
                return null;
            });
            Thread worker = new RegionWorkerThread(task, "parallel-entity-birth-test");
            worker.start();
            try { task.get(5, TimeUnit.SECONDS); }
            finally { worker.join(5_000); }
            assertFalse(worker.isAlive());
        }

        @Override public void close() throws Exception {
            levels.remove(level, runtime);
            set(RegionScheduler.class, null, "active", oldActive);
            set(RegionScheduler.class, null, "orphanFatalFailure", oldFailure);
        }
    }

    private static final class SnapshotList extends EntityTickList implements EntityTickListSnapshotAccess {
        @Override public List<Entity> fabrolia$snapshotEntities() {
            var snapshot = new ArrayList<Entity>();
            forEach(snapshot::add);
            return List.copyOf(snapshot);
        }
    }

    private static final class TestLevel extends ServerLevel {
        TickRateManager rate;
        List<Integer> visits;
        int nextId;
        TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public TickRateManager tickRateManager() { return rate; }
        @Override public int getNextEntityId() { return ++nextId; }
        @Override public void tickNonPassenger(Entity entity) {
            if (entity instanceof FuseTnt tnt) {
                visits.add(tnt.getId());
                tnt.tick();
            }
        }
    }

    private static final class TestChunkMap extends ChunkMap {
        TestDistance distance;
        FullHolder east;
        TestChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override protected ChunkHolder getVisibleChunkIfPresent(long pos) { return pos == EAST.pack() ? east : null; }
        @Override public net.minecraft.server.level.DistanceManager getDistanceManager() { return distance; }
    }

    private static final class TestDistance extends DistanceManager {
        boolean eastFull;
        TestDistance() { super(null, Runnable::run, Runnable::run); }
        @Override public boolean inEntityTickingRange(long pos) { return eastFull && pos == EAST.pack(); }
        @Override protected boolean isChunkToRemove(long pos) { throw new AssertionError(); }
        @Override protected ChunkHolder getChunk(long pos) { throw new AssertionError(); }
        @Override protected ChunkHolder updateChunkScheduling(long pos, int level, ChunkHolder chunk, int oldLevel) {
            throw new AssertionError();
        }
    }

    private static final class FullHolder extends ChunkHolder {
        LevelChunk chunk;
        FullHolder() { super(null, 0, null, null, null, null); }
        @Override public ChunkAccess getChunkIfPresent(ChunkStatus status) { return status == ChunkStatus.FULL ? chunk : null; }
    }

    private static final class State {
        final Fixture fixture;
        final EntityTickLease lease = new EntityTickLease();
        long key = RegionKeyed.NO_REGION, marked = Long.MIN_VALUE;
        ChunkPos chunk;
        State(Fixture fixture, ChunkPos chunk) { this.fixture = fixture; this.chunk = chunk; }
    }

    private interface TestEntity extends RegionKeyed, ParallelProcessor.TickGuard, FunctionPassMark {
        State state();
        void state(State state);
        @Override default EntityTickLease fabrolia$tickLease() { return state().lease; }
        @Override default long fabrolia$getRegionKey() { return state().key; }
        @Override default void fabrolia$setRegionKey(long key) { state().key = key; }
        @Override default boolean fabrolia$tryMarkRegionTick(long token) {
            if (state().marked == token) return false;
            state().marked = token;
            return true;
        }
        @Override default boolean fabrolia$carryRegionTickMark(long from, long to) {
            if (state().marked != from) return false;
            state().marked = to;
            return true;
        }
        @Override default byte fabrolia$getSyncCache() { return 0; }
        @Override default void fabrolia$setSyncCache(byte value) {}
        @Override default Claim fabrolia$claimFunctionPass(long id) { throw new AssertionError(); }
        @Override default void fabrolia$functionPassTick() {}
        @Override default boolean fabrolia$functionPassOwed() { return true; }
    }

    private static final class Probe extends ItemEntity implements TestEntity {
        private State state;
        Runnable effect;
        Probe() { super(null, null); }
        @Override public State state() { return state; }
        @Override public void state(State state) { this.state = state; }
        @Override public ChunkPos chunkPosition() { return state.chunk; }
        @Override public Level level() { return state.fixture.level; }
        @Override public EntityType<? extends ItemEntity> getType() { return EntityTypes.ITEM; }
        @Override public void checkDespawn() {
            state.fixture.visits.add(getId());
            if (effect != null) effect.run();
        }
    }

    /** The native TNT body owns the fuse; omit spatial hooks so the test needs no saved world. */
    private static final class FuseTnt extends PrimedTnt implements TestEntity {
        private State state;
        FuseTnt(TestLevel level) { super(EntityTypes.TNT, level); }
        @Override public State state() { return state; }
        @Override public void state(State state) { this.state = state; }
        @Override protected void handlePortal() {}
        @Override protected void applyGravity() {}
        @Override public void move(MoverType type, Vec3 movement) {}
        @Override protected void applyEffectsFromBlocks() {}
        @Override protected boolean updateFluidInteraction() { return false; }
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static Object get(Class<?> declaring, String name) throws ReflectiveOperationException {
        Field field = declaring.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static void set(Class<?> declaring, Object owner, String name, Object value) throws ReflectiveOperationException {
        Field field = declaring.getDeclaredField(name);
        field.setAccessible(true);
        field.set(owner, value);
    }

    private static void onOtherThread(Runnable body) {
        var task = new FutureTask<Void>(body, null);
        Thread other = Thread.ofPlatform().daemon().start(task);
        try {
            task.get(2, TimeUnit.SECONDS);
            other.join(2_000);
            assertFalse(other.isAlive());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}

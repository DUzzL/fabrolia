package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.fastutil.Long2IntConcurrentHashMap;
import com.axalotl.fabrolia.common.mixin.server.PersistentEntitySectionManagerMixin;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RestingEntities;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.ChunkEntities;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelCallback;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;

@Isolated
class SpawnIndexStrikeLifecycleTest {
    private static final ChunkPos ORIGIN = new ChunkPos(0, 0);
    private static final ChunkPos WEST = new ChunkPos(-1, 0);
    private final Field[] gateFields = new Field[3];
    private final Object[] previousGates = new Object[3];

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void isolateFailureAuthority() throws Exception {
        String[] names = {"pool", "transitionPool", "orphanFatalFailure"};
        for (int i = 0; i < names.length; i++) {
            gateFields[i] = RegionScheduler.class.getDeclaredField(names[i]);
            gateFields[i].setAccessible(true);
            previousGates[i] = gateFields[i].get(null);
            gateFields[i].set(null, null);
        }
    }

    @AfterEach
    void restoreFailureAuthority() throws Exception {
        for (int i = 0; i < gateFields.length; i++) gateFields[i].set(null, previousGates[i]);
    }

    @Test
    void leavingTheVisibleSetEndsAPendingPurgeStrike() throws Exception {
        ServerLevel level = censusLevel();
        LedgerZombie mob = ledgerZombie(level, 42);
        try {
            SpawnIndex.onTrackingStart(level, mob);
            assertFalse(SpawnIndex.strikeForPurge(level, mob), "first failed sighting only strikes");

            SpawnIndex.onTrackingEnd(level, mob);

            // The strike ledger must not keep the departed entity: had it kept
            // it, this sighting after a re-entry would count as the second.
            SpawnIndex.onTrackingStart(level, mob);
            assertFalse(SpawnIndex.strikeForPurge(level, mob),
                    "a strike taken before the entity left cannot carry over");
            assertTrue(SpawnIndex.strikeForPurge(level, mob), "consecutive sightings still purge");
        } finally {
            clear(level);
        }
    }

    @Test
    void aStrikeFromAWalkThatOutlivedTheEntitysMembershipIsNotKept() throws Exception {
        ServerLevel level = censusLevel();
        LedgerZombie mob = ledgerZombie(level, 43);
        try {
            SpawnIndex.onTrackingStart(level, mob);
            // A census iterator already holds the mob; a worker ends its
            // tracking before the census reaches it and strikes it.
            SpawnIndex.onTrackingEnd(level, mob);
            assertFalse(SpawnIndex.strikeForPurge(level, mob));

            assertFalse(SpawnIndex.strikeForPurge(level, mob),
                    "a strike on an entity outside the visible set must not stay in the ledger");
        } finally {
            clear(level);
        }
    }

    @Test
    void auditMatchesVanillaCapsAfterHideRestoreAndRemoval() throws Exception {
        var level = censusLevel();
        var ordinary = ledgerZombie(level, 105);
        var alwaysTicking = ledgerZombie(level, 106);
        alwaysTicking.alwaysTicking = true;
        var manager = level.getEntityManager();
        try {
            manager.updateChunkStatus(ORIGIN, Visibility.TRACKED);
            assertTrue(manager.addNewEntity(ordinary));
            assertTrue(manager.addNewEntity(alwaysTicking));

            // This manager has vanilla's visible lookup but no census tracking
            // hooks, so it exercises the audit's recovery from missed events.
            SpawnCensus.audit(level);
            assertSpawnCaps(level, 2, 2);
            manager.updateChunkStatus(ORIGIN, Visibility.TICKING);
            SpawnCensus.audit(level);
            assertSpawnCaps(level, 2, 2);

            manager.updateChunkStatus(ORIGIN, Visibility.HIDDEN);
            SpawnCensus.audit(level);
            assertSpawnCaps(level, 1, 2); // One miss can still be an in-flight move.
            SpawnCensus.audit(level);
            assertSpawnCaps(level, 1, 1);

            manager.updateChunkStatus(ORIGIN, Visibility.TRACKED);
            SpawnCensus.audit(level);
            assertSpawnCaps(level, 2, 2);

            ordinary.setRemoved(Entity.RemovalReason.UNLOADED_TO_CHUNK);
            SpawnCensus.audit(level);
            SpawnCensus.audit(level);
            assertSpawnCaps(level, 1, 1);
        } finally {
            clear(level);
        }
    }

    @Test
    void reconciliationDoesNotAdmitAMobFromASectionDetachedDuringItsProbe() throws Exception {
        var level = censusLevel();
        var mob = ledgerZombie(level, 107);
        var manager = level.getEntityManager();
        long sectionKey = SectionPos.asLong(mob.blockPosition());
        var walked = new EntitySectionStorage<EntityAccess>(EntityAccess.class, key -> Visibility.TRACKED) {
            @Override
            public EntitySection<EntityAccess> getSection(long key) {
                var observed = super.getSection(key);
                if (key == sectionKey && observed != null) {
                    // A worker's transfer can retire this handle while the
                    // audit still holds a snapshot with the entity in it.
                    mob.moveToBlock(new BlockPos(-1, 0, 0));
                    remove(key);
                }
                return observed;
            }
        };
        try {
            manager.updateChunkStatus(ORIGIN, Visibility.TRACKED);
            assertTrue(manager.addNewEntity(mob));
            walked.getOrCreateSection(sectionKey).add(mob);

            SpawnIndex.reconcile(level, walked);
            assertSpawnCaps(level, 0, 0);

            mob.moveToBlock(BlockPos.ZERO);
            SpawnCensus.audit(level);
            assertSpawnCaps(level, 1, 1);
        } finally {
            clear(level);
        }
    }

    @Test
    void destinationCensusSurvivesALateSourceAuditAndTrackingEnd() throws Exception {
        var source = censusLevel();
        var destination = censusLevel();
        var mob = ledgerZombie(source, 108);
        var sourceTracking = new TrackingProbe(source);
        var destinationTracking = new TrackingProbe(destination);
        try {
            source.getEntityManager().updateChunkStatus(ORIGIN, Visibility.TRACKED);
            assertTrue(source.getEntityManager().addNewEntity(mob));
            sourceTracking.fire("fabrolia$onStartTracking", mob);
            assertSpawnCaps(source, 1, 1);
            Entity fromOldWalk = SpawnIndex.getEntities(source).iterator().next();

            // Exercise the reuse case: the two vanilla managers detach/attach
            // the same instance, but the source's census event is delayed.
            mob.setRemoved(Entity.RemovalReason.CHANGED_DIMENSION);
            mob.arriveIn(destination);
            destination.getEntityManager().updateChunkStatus(ORIGIN, Visibility.TRACKED);
            assertTrue(destination.getEntityManager().addNewEntity(mob));
            destinationTracking.fire("fabrolia$onStartTracking", mob);
            assertSpawnCaps(source, 0, 0);
            assertSpawnCaps(destination, 1, 1);

            SpawnIndex.auditEntry(source, source.fabrolia$entityManager().fabrolia$sectionStorage(), fromOldWalk);
            sourceTracking.fire("fabrolia$onStopTracking", mob);
            assertSpawnCaps(destination, 1, 1);

            destination.getEntityManager().updateChunkStatus(ORIGIN, Visibility.HIDDEN);
            SpawnCensus.audit(destination);
            SpawnCensus.audit(destination);
            assertSpawnCaps(destination, 0, 0);
        } finally {
            clear(source);
            clear(destination);
        }
    }

    @Test
    void purgeRemovesMembershipAndContributionTogether() throws Exception {
        ServerLevel level = censusLevel();
        LedgerZombie mob = ledgerZombie(level, 44);
        try {
            SpawnIndex.onTrackingStart(level, mob);
            assertAgreement(level, mob, true);

            assertTrue(SpawnIndex.purge(level, mob, e -> true));
            assertAgreement(level, mob, false);
        } finally {
            SpawnIndex.clearLevel(level);
            SpawnCensus.clearLevel(level);
        }
    }

    @Test
    void purgeKeepsAnEntityTheRecheckFindsPresent() throws Exception {
        ServerLevel level = censusLevel();
        LedgerZombie mob = ledgerZombie(level, 45);
        try {
            SpawnIndex.onTrackingStart(level, mob);
            assertFalse(SpawnIndex.strikeForPurge(level, mob));

            assertFalse(SpawnIndex.purge(level, mob, e -> false),
                    "a section add that landed before the transaction keeps the entity");
            assertAgreement(level, mob, true);
            assertFalse(SpawnIndex.strikeForPurge(level, mob),
                    "the passed re-check clears the pending strike");
        } finally {
            SpawnIndex.clearLevel(level);
            SpawnCensus.clearLevel(level);
        }
    }

    @Test
    void crossingBetweenVisibleSectionsDuringPurgeKeepsVanillaSpawnCaps() throws Exception {
        var level = censusLevel();
        var mob = ledgerZombie(level, 46);
        var manager = level.getEntityManager();
        CountDownLatch positionPublished = new CountDownLatch(1);
        CountDownLatch enterSection = new CountDownLatch(1);
        CountDownLatch sectionAdded = new CountDownLatch(1);
        var move = new FutureTask<Void>(() -> {
            mob.position = new BlockPos(-1, 0, 0);
            positionPublished.countDown();
            await(enterSection);
            mob.callback.onMove();
            sectionAdded.countDown();
            SpawnIndex.ensurePresent(level, mob);
            SpawnCensus.update(level, mob, null);
            return null;
        });
        Thread mover = Thread.ofPlatform().daemon().unstarted(move);
        try {
            manager.updateChunkStatus(ORIGIN, Visibility.TRACKED);
            manager.updateChunkStatus(WEST, Visibility.TRACKED);
            assertTrue(manager.addNewEntity(mob));
            SpawnCensus.audit(level);
            assertSpawnCaps(level, 1, 1);

            mover.start();
            await(positionPublished);
            SpawnIndex.purge(level, mob, entity -> {
                var target = manager.sectionStorage.getSection(SectionPos.asLong(entity.blockPosition()));
                assertTrue(target == null || target.getEntities().noneMatch(candidate -> candidate == entity));
                enterSection.countDown();
                await(sectionAdded);
                // The add arrived after the absence observation. Before the
                // fix the membership fast path returned true here, and the
                // mover went straight to its refresh without re-adding.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!move.isDone() && mover.getState() != Thread.State.BLOCKED
                        && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertTrue(move.isDone() || mover.getState() == Thread.State.BLOCKED,
                        "move did not reach the census transaction");
                return true;
            });
            move.get(5, TimeUnit.SECONDS);
            // No intervening reconciliation and no vanilla startTracking:
            // both ends of the transfer were visible.
            assertSpawnCaps(level, 1, 1);
        } finally {
            enterSection.countDown();
            move.cancel(true);
            mover.join(5_000);
            clear(level);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "move did not reach its checkpoint");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void assertAgreement(ServerLevel level, LedgerZombie mob, boolean member) {
        assertEquals(member, SpawnIndex.getEntities(level).contains(mob), "membership");
        assertEquals(member, mob.trackedLevel == level, "tracked here");
        assertEquals(member ? 1 : 0, monsters(level), "counted monsters");
    }

    private static int monsters(ServerLevel level) {
        var vector = SpawnCensus.census(level).live.get(SpawnCensus.fabrolia$mapKey(0L));
        return vector == null ? 0 : vector.get(MobCategory.MONSTER.ordinal());
    }

    private static void assertSpawnCaps(CensusLevel level, int expectedVanilla, int expectedCensus) throws Exception {
        LocalMobCapCalculator localCap = new LocalMobCapCalculator(null);
        var withoutPlayers = new Long2ObjectOpenHashMap<List<ServerPlayer>>();
        withoutPlayers.put(ORIGIN.pack(), List.of());
        withoutPlayers.put(WEST.pack(), List.of());
        TestUnsafe.set(LocalMobCapCalculator.class, localCap, "playersNearChunk", withoutPlayers);
        NaturalSpawner.ChunkGetter getter = (key, accept) -> {
            // Admit both chunks so chunk filtering cannot mask a wrong visible-entity set.
            if (key == ORIGIN.pack()) accept.accept(level.origin);
            else if (key == WEST.pack()) accept.accept(level.west);
        };
        var vanilla = NaturalSpawner.createState(2, level, getter, localCap).getMobCategoryCounts();
        var census = SpawnCensus.reduce(level, getter).counts();
        assertEquals(expectedVanilla, vanilla.getInt(MobCategory.MONSTER), "vanilla spawn cap input");
        assertEquals(expectedCensus, census.getInt(MobCategory.MONSTER), "incremental spawn cap input");
    }

    private static CensusLevel censusLevel() throws Exception {
        var level = (CensusLevel) unsafe().allocateInstance(CensusLevel.class);
        TestUnsafe.set(ServerLevel.class, level, "entityManager", new CensusManager());
        TestUnsafe.set(ServerLevel.class, level, "waypointManager", new ServerWaypointManager());
        TestUnsafe.set(ServerLevel.class, level, "environmentAttributes", EnvironmentAttributeSystem.builder().build());
        level.origin = spawnChunk(ORIGIN);
        level.west = spawnChunk(WEST);
        SpawnCensus.LevelCensus census = SpawnCensus.census(level);
        census.costTypes = type -> false;
        census.costTypesBuiltAt = 0L;
        return level;
    }

    private static LevelChunk spawnChunk(ChunkPos pos) throws Exception {
        var chunk = (LevelChunk) unsafe().allocateInstance(LevelChunk.class);
        TestUnsafe.set(ChunkAccess.class, chunk, "chunkPos", pos);
        return chunk;
    }

    private static void clear(ServerLevel level) {
        SpawnIndex.clearLevel(level);
        SpawnCensus.clearLevel(level);
    }

    private static LedgerZombie ledgerZombie(ServerLevel level, int id) throws Exception {
        LedgerZombie mob = (LedgerZombie) unsafe().allocateInstance(LedgerZombie.class);
        mob.lock = new Object();
        mob.position = BlockPos.ZERO;
        mob.arriveIn(level);
        mob.setId(id);
        mob.setUUID(new UUID(0, id));
        TestUnsafe.set(Entity.class, mob, "passengers", ImmutableList.of());
        return mob;
    }

    /** Invoke the real mixin callbacks while the unmixed vanilla manager remains the count oracle. */
    private static final class TrackingProbe extends PersistentEntitySectionManagerMixin<Entity> {
        private TrackingProbe(ServerLevel level) throws ReflectiveOperationException {
            TestUnsafe.set(PersistentEntitySectionManagerMixin.class, this, "chunkVisibility",
                    new Long2ObjectOpenHashMap<Visibility>());
            fabrolia$bindSpawnIndex(level);
        }

        private void fire(String hook, Entity entity) throws ReflectiveOperationException {
            var method = PersistentEntitySectionManagerMixin.class.getDeclaredMethod(
                    hook, EntityAccess.class, CallbackInfo.class);
            method.setAccessible(true);
            method.invoke(this, entity, new CallbackInfo(hook, false));
        }

        @Override public void fabrolia$finishStatusTransitions(boolean healthy) {
            throw new AssertionError("unexpected status transition drain");
        }

        @Override public void close() {
            throw new AssertionError("unexpected close");
        }
    }

    private static final class CensusLevel extends ServerLevel implements ServerLevelEntityManagerAccessor {
        LevelChunk origin;
        LevelChunk west;

        private CensusLevel() {
            super(null, null, null, null, null, null, List.of(), false);
        }

        @Override public long getGameTime() { return 0L; }
        @Override public CensusManager fabrolia$entityManager() { return (CensusManager) getEntityManager(); }
    }

    private static final class CensusManager extends PersistentEntitySectionManager<Entity> implements TickingChunksAccess {
        private final Long2IntConcurrentHashMap ticking = new Long2IntConcurrentHashMap();

        private CensusManager() {
            super(Entity.class, new LevelCallback<>() {
                public void onCreated(Entity e) {}
                public void onDestroyed(Entity e) {}
                public void onTickingStart(Entity e) {}
                public void onTickingEnd(Entity e) {}
                public void onTrackingStart(Entity e) {}
                public void onTrackingEnd(Entity e) {}
                public void onSectionChange(Entity e) {}
            }, new EntityPersistentStorage<>() {
                public CompletableFuture<ChunkEntities<Entity>> loadEntities(ChunkPos pos) {
                    return CompletableFuture.completedFuture(new ChunkEntities<>(pos, List.of()));
                }
                public void storeEntities(ChunkEntities<Entity> entities) {}
                public void flush(boolean flushStorage) {}
            });
        }

        @Override
        public void updateChunkStatus(ChunkPos pos, Visibility status) {
            super.updateChunkStatus(pos, status);
            if (status.isTicking()) ticking.put(pos.pack(), 1);
            else ticking.remove(pos.pack());
        }

        @Override public Long2IntConcurrentHashMap fabrolia$tickingChunks() { return ticking; }

        @Override
        @SuppressWarnings("unchecked")
        public EntitySectionStorage<EntityAccess> fabrolia$sectionStorage() {
            return (EntitySectionStorage<EntityAccess>) (EntitySectionStorage<?>) sectionStorage;
        }

        @Override
        public void fabrolia$finishStatusTransitions(boolean healthy) {
            throw new AssertionError("the census fixture must not drain status transitions");
        }
    }

    /** Unit tests run without mixins, so the census ledger EntityMixin adds
     *  is implemented here: an eligible monster at chunk 0. */
    private static final class LedgerZombie extends Cow implements SpawnCensus.Ledger, RestingEntities.Rests {
        RestingEntities.Spot restingSpot;
        long restingHead = Long.MIN_VALUE;
        Object lock;
        ServerLevel trackedLevel;
        long chunk;
        int state;
        BlockPos position;
        boolean alwaysTicking;
        EntityInLevelCallback callback;

        private LedgerZombie() {
            super(EntityTypes.COW, null);
        }

        private void arriveIn(ServerLevel level) {
            unsetRemoved();
            setLevel(level);
        }

        private void moveToBlock(BlockPos pos) {
            position = pos;
            callback.onMove();
        }

        @Override public void setLevelCallback(EntityInLevelCallback callback) {
            super.setLevelCallback(callback);
            this.callback = callback;
        }
        @Override public EntityType<?> getType() { return EntityTypes.ZOMBIE; }
        @Override public boolean isAlwaysTicking() { return alwaysTicking; }
        @Override public BlockPos blockPosition() { return position; }
        @Override public ChunkPos chunkPosition() { return ChunkPos.containing(position); }
        @Override public long fabrolia$restingHead() { return restingHead; }
        @Override public void fabrolia$restingHead(long tick) { restingHead = tick; }
        @Override public RestingEntities.Spot fabrolia$restingSpot() { return restingSpot; }
        @Override public void fabrolia$restingSpot(RestingEntities.Spot spot) { restingSpot = spot; }
        @Override public boolean isPersistenceRequired() { return false; }
        @Override public boolean requiresCustomPersistence() { return false; }
        @Override public boolean isDeadOrDying() { return false; }
        @Override public Object fabrolia$censusLock() { return lock; }
        @Override public ServerLevel fabrolia$censusLevel() { return trackedLevel; }
        @Override public void fabrolia$setCensusLevel(ServerLevel value) { trackedLevel = value; }
        @Override public long fabrolia$censusChunk() { return chunk; }
        @Override public void fabrolia$setCensusChunk(long value) { chunk = value; }
        @Override public int fabrolia$censusState() { return state; }
        @Override public void fabrolia$setCensusState(int value) { state = value; }
    }
}

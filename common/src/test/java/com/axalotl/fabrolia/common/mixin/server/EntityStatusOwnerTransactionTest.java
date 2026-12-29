package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.mixin.commands.IslandFunctionSelectorGuardMixin;
import com.axalotl.fabrolia.common.mixin.server.PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Pass;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.regions.DiskSectionAttachments;
import com.axalotl.fabrolia.common.regions.EntityVisibilityTransitions;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.RegionGrid;
import com.axalotl.fabrolia.common.regions.RegionWorkerPool;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import com.axalotl.fabrolia.common.regions.TestDedicatedServer;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.TickTask;
import net.minecraft.server.commands.ExecuteCommand;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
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
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.parallel.Isolated
final class EntityStatusOwnerTransactionTest {
    @org.junit.jupiter.api.BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private final java.util.Map<String, Object> savedGate = new java.util.HashMap<>();

    @org.junit.jupiter.api.BeforeEach
    void isolateGate() throws Exception {
        for (String name : List.of("pool", "transitionPool", "orphanFatalFailure", "server")) {
            var field = schedulerField(name);
            savedGate.put(name, field.get(null));
            field.set(null, null);
        }
    }

    @org.junit.jupiter.api.AfterEach
    void restoreGate() throws Exception {
        for (var entry : savedGate.entrySet()) schedulerField(entry.getKey()).set(null, entry.getValue());
    }

    private static java.lang.reflect.Field schedulerField(String name) throws Exception {
        var field = com.axalotl.fabrolia.common.regions.RegionScheduler.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static IslandRegistry.PIsland owner(long id) throws Exception {
        var constructor = IslandRegistry.PIsland.class.getDeclaredConstructor(long.class, long.class);
        constructor.setAccessible(true);
        return constructor.newInstance(id, 0L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aRoutedCommandBeforeTheChunkPhaseDoesNotSeeThatPhasesDeferredDemotion() throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var disk = new TestEntity(18, 64);
        var manager = new ReloadManager(disk);
        var chunk = ChunkPos.ZERO;
        manager.updateChunkStatus(chunk, Visibility.TICKING);
        manager.processPendingLoads();
        var level = TestUnsafe.allocate(ReloadLevel.class);
        level.manager = manager;
        var server = TestUnsafe.allocate(TestDedicatedServer.class);
        TestUnsafe.set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
        TestUnsafe.set(MinecraftServer.class, server, "tickRateManager", new ServerTickRateManager(server));
        TestUnsafe.set(MinecraftServer.class, server, "levels", Map.of());
        TestUnsafe.set(ServerLevel.class, level, "server", server);
        var ctor = RegionizedServer.class.getDeclaredConstructor(ServerLevel.class, RegionGrid.class);
        ctor.setAccessible(true);
        var runtime = ctor.newInstance(level, new RegionGrid(2));
        runtime.asyncActive = true;
        runtime.islandRegistry().applyRebuildCells(List.of(LongArrayList.of(0L)), 99L);
        var owner = runtime.islandRegistry().byCell(0L);
        TestUnsafe.set(IslandRegistry.PIsland.class, owner, "level", level);
        Object domain = TestUnsafe.get(IslandRegistry.PIsland.class, owner, "domain");
        TestUnsafe.set(domain.getClass(), domain, "unitGameTime", 100L);
        var held = new CountDownLatch(1);
        var demotionQueued = new CountDownLatch(1);
        var routePublished = new CountDownLatch(1);
        var mainTasks = new ConcurrentLinkedQueue<TickTask>() {
            @Override public boolean add(TickTask task) {
                boolean added = super.add(task);
                routePublished.countDown();
                return added;
            }
        };
        TestUnsafe.set(BlockableEventLoop.class, server, "pendingRunnables", mainTasks);
        var poolCtor = RegionWorkerPool.class.getDeclaredConstructor(int.class);
        poolCtor.setAccessible(true);
        var pool = poolCtor.newInstance(1);
        var start = RegionWorkerPool.class.getDeclaredMethod("start");
        start.setAccessible(true);
        var stop = RegionWorkerPool.class.getDeclaredMethod("stop");
        stop.setAccessible(true);
        var enqueue = RegionWorkerPool.class.getDeclaredMethod("enqueueUnit", Runnable.class);
        enqueue.setAccessible(true);
        var route = IslandCommands.class.getDeclaredMethod("routeFencedIslandBody",
                RegionizedServer.class, IslandRegistry.PIsland.class, String.class, BooleanSupplier.class);
        route.setAccessible(true);
        var entityFound = new CompletableFuture<Boolean>();
        var levels = (Map<ServerLevel, RegionizedServer>) schedulerField("PER_LEVEL").get(null);
        Object wasActive = schedulerField("active").get(null);
        Object wasServer = TestUnsafe.get(ParallelProcessor.class, null, "server");
        levels.put(level, runtime);
        schedulerField("active").set(null, true);
        schedulerField("server").set(null, server);
        schedulerField("pool").set(null, pool);
        TestUnsafe.setStatic(ParallelProcessor.class, "server", server);
        try {
            start.invoke(pool);
            Runnable scheduledCommand = () -> {
                try {
                    assertTrue(owner.tryClaimAutonomousWork());
                    owner.noteClaim("scheduled command");
                    TestUnsafe.set(RegionWorkerThread.class, Thread.currentThread(), "currentDomain", domain);
                    held.countDown();
                    await(demotionQueued);
                    entityFound.complete((Boolean) route.invoke(null, runtime, owner, "execute if entity", (BooleanSupplier) () -> {
                        assertTrue(IslandCommands.inRoutedBatch() && IslandCommands.mainFenceOwns(owner));
                        selectEntities(level);
                        return manager.getEntityGetter().get(disk.uuid) == disk;
                    }));
                } catch (Throwable failure) {
                    entityFound.completeExceptionally(failure);
                } finally {
                    held.countDown();
                    owner.clearClaim();
                    owner.unitClaim.set(false);
                }
            };
            assertEquals(Boolean.TRUE, enqueue.invoke(pool, scheduledCommand));
            await(held);
            manager.statuses.offer(runtime, chunk.pack(), () -> manager.updateChunkStatus(chunk, Visibility.HIDDEN));
            manager.statuses.drain((key, body) ->
                    PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(owner, false, body),
                    Pass.CALLBACK);
            assertTrue(manager.statuses.hasPending(chunk.pack()));
            demotionQueued.countDown();
            await(routePublished);
            IslandCommands.drainRoutedBatch();
            assertTrue(entityFound.get(5, TimeUnit.SECONDS),
                    "the command runs in the earlier scheduled phase and still selects the resident");
            assertTrue(manager.statuses.hasPending(chunk.pack()), "the later chunk phase still owns the demotion");
        } finally {
            demotionQueued.countDown();
            stop.invoke(pool);
            manager.statuses.cancel();
            schedulerField("pool").set(null, null);
            levels.remove(level);
            schedulerField("active").set(null, wasActive);
            TestUnsafe.setStatic(ParallelProcessor.class, "server", wasServer);
        }
    }

    private static void selectEntities(ServerLevel level) {
        var selector = new IslandFunctionSelectorGuardMixin() {
            @Override public boolean isSelfSelector() { return false; }
        };
        try {
            var collect = IslandFunctionSelectorGuardMixin.class.getDeclaredMethod("fabrolia$guardEntities",
                    CommandSourceStack.class, org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class);
            collect.setAccessible(true);
            var sender = TestUnsafe.allocate(CommandSourceStack.class);
            TestUnsafe.set(CommandSourceStack.class, sender, "level", level);
            TestUnsafe.set(CommandSourceStack.class, sender, "server", level.getServer());
            collect.invoke(selector, sender, null);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void alreadyLoadedResidentIsSelectableAfterAPromotionDeferredUntilTheCommandFence() throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var disk = new TestEntity(17, 64);
        var manager = new ReloadManager(disk);
        ChunkPos chunk = ChunkPos.ZERO;
        manager.updateChunkStatus(chunk, Visibility.TICKING);
        manager.processPendingLoads();
        assertSame(disk, manager.getEntityGetter().get(disk.uuid));
        manager.updateChunkStatus(chunk, Visibility.HIDDEN);

        var level = TestUnsafe.allocate(ReloadLevel.class);
        level.manager = manager;
        level.chunks = TestUnsafe.allocate(ReloadChunks.class);
        level.chunks.chunk = TestUnsafe.allocate(ReloadChunk.class);
        var server = TestUnsafe.allocate(TestDedicatedServer.class);
        TestUnsafe.set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
        TestUnsafe.set(ServerLevel.class, level, "server", server);
        var ctor = RegionizedServer.class.getDeclaredConstructor(ServerLevel.class, RegionGrid.class);
        ctor.setAccessible(true);
        var runtime = ctor.newInstance(level, new RegionGrid(2));
        runtime.asyncActive = true;
        runtime.islandRegistry().applyRebuildCells(List.of(LongArrayList.wrap(new long[]{0L})), 100L);
        var owner = runtime.islandRegistry().byCell(0L);
        var queue = manager.statuses;
        Object wasActive = schedulerField("active").get(null);
        var levels = (Map<ServerLevel, RegionizedServer>) schedulerField("PER_LEVEL").get(null);
        levels.put(level, runtime);
        schedulerField("active").set(null, true);
        try {
            owner.unitClaim.set(true);
            try {
                queue.offer(runtime, chunk.pack(), () -> manager.updateChunkStatus(chunk, Visibility.TICKING));
                queue.drain((key, body) ->
                        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(owner, false, body),
                        Pass.CALLBACK);
                assertTrue(queue.hasPending(chunk.pack()), "the busy owner defers the promotion");
            } finally {
                owner.unitClaim.set(false);
            }
            assertTrue(runtime.quiesceAllIslands());
            try {
                var loaded = ExecuteCommand.class.getDeclaredMethod("isChunkLoaded", ServerLevel.class, BlockPos.class);
                loaded.setAccessible(true);
                assertEquals(Boolean.TRUE, loaded.invoke(null, level, disk.pos),
                        "the first command already passes vanilla's loaded predicate");
                IslandCommands.settleHandedOver();
                selectEntities(level);

                var byBox = new ArrayList<TestEntity>();
                manager.getEntityGetter().get(new AABB(disk.pos), byBox::add);
                var byUuid = manager.getEntityGetter().get(disk.uuid);
                EntitySectionStorage<TestEntity> sections = (EntitySectionStorage<TestEntity>)
                        TestUnsafe.get(PersistentEntitySectionManager.class, manager, "sectionStorage");
                String trace = "execute if loaded=true, diskBatchProcessed=" + manager.areEntitiesLoaded(chunk.pack())
                        + ", queuedPromotion=" + queue.hasPending(chunk.pack())
                        + ", residentSections=" + sections.getExistingSectionsInChunk(chunk.pack()).map(section ->
                        section.getStatus() + ":" + section.getEntities().map(TestEntity::getUUID).toList()).toList()
                        + ", uuidFound=" + (byUuid != null) + ", boxMatches=" + byBox.size();
                assertEquals(List.of(disk), byBox, trace);
                assertSame(disk, byUuid, trace);
            } finally {
                runtime.releaseAllIslands();
            }
        } finally {
            queue.cancel();
            levels.remove(level);
            schedulerField("active").set(null, wasActive);
        }
    }

    private static final class ReloadManager extends PersistentEntitySectionManager<TestEntity>
            implements EntityVisibilityTransitions {
        final PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions statuses =
                new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        final StatusProbe mixin = new StatusProbe();

        ReloadManager(TestEntity disk) throws Exception {
            super(TestEntity.class, new Callbacks(), new Storage() {
                @Override public CompletableFuture<ChunkEntities<TestEntity>> loadEntities(ChunkPos pos) {
                    return CompletableFuture.completedFuture(new ChunkEntities<>(pos, List.of(disk)));
                }
            });
            TestUnsafe.set(PersistentEntityUnloadRetryMixin.class, mixin, "fabrolia$statusTransitions", statuses);
        }

        @Override public void fabrolia$publishPendingVisibility(RegionizedServer runtime) {
            mixin.fabrolia$publishPendingVisibility(runtime);
        }
    }

    private static final class ReloadLevel extends ServerLevel implements ServerLevelEntityManagerAccessor {
        ReloadManager manager;
        ReloadChunks chunks;

        private ReloadLevel() { super(null, null, null, null, null, null, null, false); }

        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public long getGameTime() { return 100L; }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
        @Override public boolean areEntitiesLoaded(long chunk) { return manager.areEntitiesLoaded(chunk); }
        @SuppressWarnings({"rawtypes", "unchecked"})
        @Override public PersistentEntitySectionManager<Entity> fabrolia$entityManager() {
            return (PersistentEntitySectionManager) manager;
        }
    }

    private static final class ReloadChunks extends ServerChunkCache {
        LevelChunk chunk;
        private ReloadChunks() { super(null, null, null, null, Runnable::run, null, 0, 0, false, null); }
        @Override public LevelChunk getChunkNow(int x, int z) { return chunk; }
    }

    private static final class ReloadChunk extends LevelChunk {
        private ReloadChunk() { super(null, ChunkPos.ZERO); }
        @Override public FullChunkStatus getFullStatus() { return FullChunkStatus.ENTITY_TICKING; }
    }

    @Test
    void managedEntityLoadPollPromotesTheChunkWithoutAnotherWorldTick() throws Exception {
        var manager = new PersistentEntitySectionManager<>(
                TestEntity.class, new Callbacks(), new Storage());
        ChunkPos chunk = new ChunkPos(17, 5);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        statuses.offer(chunk.pack(), () -> manager.updateChunkStatus(chunk, Visibility.TICKING));

        // The old wait loop drained only the IO inbox. The visibility promotion
        // that requests this load was still queued for a suspended world tick.
        manager.processPendingLoads();
        assertFalse(manager.areEntitiesLoaded(chunk.pack()));
        assertFalse(statuses.isEmpty());

        StatusProbe probe = new StatusProbe();
        var field = PersistentEntityUnloadRetryMixin.class.getDeclaredField("fabrolia$statusTransitions");
        field.setAccessible(true);
        field.set(probe, statuses);
        var poll = PersistentEntityUnloadRetryMixin.class.getDeclaredMethod(
                "fabrolia$applyStatusesBeforePendingLoads",
                org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class);
        poll.setAccessible(true);
        poll.invoke(probe, new org.spongepowered.asm.mixin.injection.callback.CallbackInfo(
                "processPendingLoads", false));
        manager.processPendingLoads();
        assertTrue(manager.areEntitiesLoaded(chunk.pack()));
        assertTrue(statuses.idle());
        // A subsequent poll is harmless; the accepted promotion ran once.
        poll.invoke(probe, new org.spongepowered.asm.mixin.injection.callback.CallbackInfo(
                "processPendingLoads", false));
        assertTrue(manager.areEntitiesLoaded(chunk.pack()));
    }

    @Test
    void entityLoadProgressHookIsRequiredAtTheVanillaInboxHead() throws Exception {
        var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(PersistentEntityUnloadRetryMixin.class.getName()).accept(node, 0);
        var hook = node.methods.stream().filter(m ->
                m.name.equals("fabrolia$applyStatusesBeforePendingLoads")).findFirst().orElseThrow();
        List<org.objectweb.asm.tree.AnnotationNode> annotations = new ArrayList<>();
        if (hook.visibleAnnotations != null) annotations.addAll(hook.visibleAnnotations);
        if (hook.invisibleAnnotations != null) annotations.addAll(hook.invisibleAnnotations);
        var inject = annotations.stream().filter(a -> a.desc.endsWith("/Inject;")).findFirst().orElseThrow();
        var values = new java.util.HashMap<String, Object>();
        for (int i = 0; i < inject.values.size(); i += 2)
            values.put((String) inject.values.get(i), inject.values.get(i + 1));
        assertEquals(List.of("processPendingLoads"), values.get("method"));
        assertEquals(1, values.get("require"));
        var at = (org.objectweb.asm.tree.AnnotationNode) ((List<?>) values.get("at")).getFirst();
        assertEquals(List.of("value", "HEAD"), at.values);
        var calls = new ArrayList<String>();
        for (var instruction : hook.instructions)
            if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call) calls.add(call.name);
        assertEquals(List.of("fabrolia$drainStatusTransitionsAtTickHead"), calls);
    }

    private static final class StatusProbe extends PersistentEntityUnloadRetryMixin {
        @Override public com.axalotl.fabrolia.api.fastutil.Long2IntConcurrentHashMap fabrolia$tickingChunks() {
            throw new AssertionError("the status poll must not tick chunks");
        }
        @Override public net.minecraft.world.level.entity.EntitySectionStorage<EntityAccess> fabrolia$sectionStorage() {
            throw new AssertionError("the status poll must not tick entities");
        }
    }

    @Test
    void enteredMoveFinishesBeforeAnySectionOfTheChunkIsDemoted() throws Exception {
        IslandRegistry.PIsland owner = owner(712L);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch moveNow = new CountDownLatch(1);
        CountDownLatch moved = new CountDownLatch(1);
        AtomicReference<Throwable> moveFailure = new AtomicReference<>();
        Set<TestEntity> tracked = new HashSet<>();
        List<String> transitions = new ArrayList<>();
        TestEntity mover = new TestEntity(1, 0);
        TestEntity upper = new TestEntity(2, 16);
        LevelCallback<TestEntity> callbacks = new Callbacks() {
            @Override public void onTickingEnd(TestEntity entity) {
                // The vanilla status loop has already changed this section to
                // HIDDEN, but has not called stopTracking. An unfenced status
                // body releases the entered mover at exactly the reported cut.
                if (entity == mover && owner.unitClaim.get()
                        && owner.claimHolder != Thread.currentThread()) {
                    moveNow.countDown();
                    await(moved);
                }
            }
            @Override public void onTrackingStart(TestEntity entity) {
                if (!tracked.add(entity)) throw new IllegalStateException("duplicate startTracking");
                transitions.add("start:" + entity.id);
            }
            @Override public void onTrackingEnd(TestEntity entity) {
                if (!tracked.remove(entity)) throw new IllegalStateException("unbalanced stopTracking");
                transitions.add("stop:" + entity.id);
            }
        };
        PersistentEntitySectionManager<TestEntity> manager = new PersistentEntitySectionManager<>(
                TestEntity.class, callbacks, new Storage());
        ChunkPos chunk = new ChunkPos(0, 0);
        manager.updateChunkStatus(chunk, Visibility.TICKING);
        assertTrue(manager.addNewEntity(mover));
        assertTrue(manager.addNewEntity(upper));
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        Thread worker = new Thread(() -> {
            try {
                assertTrue(owner.tryClaimAutonomousWork());
                owner.noteClaim("entered-status-test-mover");
                entered.countDown();
                await(moveNow);
                mover.moveTo(16);
            } catch (Throwable failure) {
                moveFailure.set(failure);
            } finally {
                owner.clearClaim();
                owner.unitClaim.set(false);
                moved.countDown();
            }
        });
        worker.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            statuses.offer(chunk.pack(), () -> manager.updateChunkStatus(chunk, Visibility.HIDDEN));
            statuses.drain((key, body) ->
                    PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(owner, false, body),
                    Pass.CALLBACK);
            assertTrue(manager.canPositionTick(chunk), "busy notification must leave all visibility untouched");
        } finally {
            moveNow.countDown();
            worker.join(5000);
        }
        assertFalse(worker.isAlive());
        assertNull(moveFailure.get());
        statuses.drain((key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(owner, false, body),
                    Pass.CALLBACK);
        assertFalse(manager.canPositionTick(chunk));
        assertEquals(Set.of(), tracked);
        assertEquals(2, transitions.stream().filter(s -> s.startsWith("start:")).count());
        assertEquals(2, transitions.stream().filter(s -> s.startsWith("stop:")).count());
        assertTrue(statuses.isEmpty());
    }

    @Test
    void queuedPromotionCannotOvertakeDemotionAndCallbacksBorrowTheExactMainLease() throws Exception {
        IslandRegistry.PIsland owner = owner(713L);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        List<String> events = new ArrayList<>();
        owner.unitClaim.set(true);
        statuses.offer(1L, () -> {
            assertTrue(IslandCommands.mainHolds(owner));
            assertFalse(IslandCommands.mainClaimScoped(owner), "callback borrows, never self-waits");
            events.add("hidden");
            statuses.offer(1L, () -> events.add("tracked"));
        });
        statuses.offer(1L, () -> events.add("ticking"));
        statuses.drain((key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(owner, false, body),
                    Pass.CALLBACK);
        assertEquals(List.of(), events);
        owner.unitClaim.set(false);
        statuses.drain((key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(owner, false, body),
                    Pass.CALLBACK);
        assertEquals(List.of("hidden", "ticking", "tracked"), events);
        assertFalse(owner.unitClaim.get());
        assertFalse(IslandCommands.mainHolds(owner));
    }

    @Test
    void partialStatusFailureReleasesItsClaimAndNeverReplaysTheBodyOrSuccessors() throws Exception {
        IslandRegistry.PIsland owner = owner(714L);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        Error primary = new Error("partial visibility callback");
        List<String> events = new ArrayList<>();
        statuses.offer(1L, () -> { events.add("entered"); throw primary; });
        statuses.offer(1L, () -> events.add("successor"));
        assertSame(primary, assertThrows(Error.class, () -> statuses.drain((key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(owner, false, body),
                    Pass.CALLBACK)));
        assertEquals(List.of("entered"), events);
        assertSame(primary, schedulerField("orphanFatalFailure").get(null));
        assertFalse(owner.unitClaim.get());
        assertFalse(IslandCommands.mainHolds(owner));
        assertTrue(statuses.isEmpty());
    }

    @Test
    void unclaimableOwnerDefersOnlyItsOwnChunksAndKeepsPerChunkOrder() throws Exception {
        IslandRegistry.PIsland busy = owner(715L);
        IslandRegistry.PIsland free = owner(716L);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        List<String> events = new ArrayList<>();
        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Runner runner = (key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(
                        key == 1L ? busy : free, false, body);
        busy.unitClaim.set(true);
        statuses.offer(1L, () -> events.add("busy:hidden"));
        statuses.offer(2L, () -> {
            events.add("free:hidden");
            statuses.offer(2L, () -> events.add("free:tracked"));
        });
        statuses.offer(1L, () -> events.add("busy:tracked"));
        statuses.offer(3L, () -> events.add("free3:hidden"));
        statuses.drain(runner, Pass.TICK_HEAD);
        assertEquals(List.of("free:hidden", "free3:hidden", "free:tracked"), events,
                "a busy island's head must not block other islands' status changes");
        assertTrue(statuses.hasPending(1L));
        assertFalse(statuses.hasPending(2L));
        assertFalse(statuses.isEmpty());
        statuses.offer(1L, () -> events.add("busy:ticking"));
        busy.unitClaim.set(false);
        statuses.drain(runner, Pass.TICK_HEAD);
        assertEquals(List.of("free:hidden", "free3:hidden", "free:tracked",
                "busy:hidden", "busy:tracked", "busy:ticking"), events,
                "deferred entries of one chunk keep their order ahead of later offers");
        assertTrue(statuses.isEmpty());
        assertFalse(busy.unitClaim.get());
        assertFalse(IslandCommands.mainHolds(busy));
    }

    @Test
    void callbackDrainStopsAtTheFirstDeferredEntryAndTheTickHeadPassSkipsPastIt() throws Exception {
        IslandRegistry.PIsland busy = owner(719L);
        IslandRegistry.PIsland free = owner(720L);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        List<String> events = new ArrayList<>();
        int[] attempts = {0};
        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Runner runner = (key, body) -> {
            attempts[0]++;
            return PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(
                    key == 1L ? busy : free, false, body);
        };
        busy.unitClaim.set(true);
        statuses.offer(2L, () -> events.add("free:hidden"));
        statuses.offer(1L, () -> events.add("busy:hidden"));
        statuses.offer(3L, () -> events.add("free3:hidden"));
        statuses.offer(1L, () -> events.add("busy:tracked"));
        statuses.offer(2L, () -> events.add("free:tracked"));

        statuses.drain(runner, Pass.CALLBACK);
        assertEquals(List.of("free:hidden"), events,
                "a status callback drain applies up to the first deferred entry only");
        assertEquals(2, attempts[0], "entries behind the deferred head are not visited");
        assertTrue(statuses.hasPending(1L));
        assertTrue(statuses.hasPending(2L), "the later free-chunk entry stays queued behind the deferral");
        assertTrue(statuses.hasPending(3L));

        statuses.offer(3L, () -> events.add("free3:tracked"));
        statuses.drain(runner, Pass.CALLBACK);
        assertEquals(List.of("free:hidden"), events, "the deferred head still ends the callback pass");
        assertEquals(3, attempts[0]);

        statuses.drainAtTickHead(runner, key -> key == 1L ? busy : free);
        assertEquals(List.of("free:hidden", "free3:hidden", "free:tracked", "free3:tracked"), events,
                "the tick-head pass applies every other chunk in offer order");
        assertTrue(statuses.hasPending(1L));
        assertFalse(statuses.hasPending(2L));
        assertFalse(statuses.hasPending(3L));

        busy.unitClaim.set(false);
        statuses.drain(runner, Pass.CALLBACK);
        assertEquals(List.of("free:hidden", "free3:hidden", "free:tracked", "free3:tracked",
                "busy:hidden", "busy:tracked"), events,
                "the deferred chunk keeps its own order once its owner is free");
        assertTrue(statuses.isEmpty());
        assertFalse(IslandCommands.mainHolds(busy));
    }

    @Test
    void persistentlyClaimedOwnerGetsClaimInterestAfterEscalationPassesAndLosesItOnceApplied() throws Exception {
        IslandRegistry.PIsland busy = owner(717L);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        List<String> events = new ArrayList<>();
        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Runner runner = (key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(busy, false, body);
        int threshold = PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.ESCALATE_AFTER_PASSES;
        busy.unitClaim.set(true);
        statuses.offer(1L, () -> events.add("hidden"));
        statuses.offer(1L, () -> events.add("tracked"));
        for (int pass = 1; pass < threshold; pass++) {
            statuses.drainAtTickHead(runner, key -> busy);
            assertFalse(busy.statusClaimWanted, "pass " + pass + " is below the escalation threshold");
        }
        statuses.drainAtTickHead(runner, key -> busy);
        assertTrue(busy.statusClaimWanted, "pass " + threshold + " announces Main's interest");
        assertEquals(List.of(), events);
        statuses.drainAtTickHead(runner, key -> busy);
        assertTrue(busy.statusClaimWanted, "interest stands while the chunk stays deferred");
        assertFalse(statuses.idle());

        busy.unitClaim.set(false);
        statuses.drainAtTickHead(runner, key -> busy);
        assertEquals(List.of("hidden", "tracked"), events);
        assertFalse(busy.statusClaimWanted, "applied status drops the interest in the same pass");
        assertTrue(statuses.idle());
        assertFalse(busy.unitClaim.get());
        assertFalse(IslandCommands.mainHolds(busy));

        // The counter restarted: a fresh deferral needs the full threshold again.
        busy.unitClaim.set(true);
        statuses.offer(1L, () -> events.add("ticking"));
        for (int pass = 1; pass < threshold; pass++) {
            statuses.drainAtTickHead(runner, key -> busy);
        }
        assertFalse(busy.statusClaimWanted);
        statuses.drainAtTickHead(runner, key -> busy);
        assertTrue(busy.statusClaimWanted);
        busy.unitClaim.set(false);
        statuses.drainAtTickHead(runner, key -> busy);
        assertFalse(busy.statusClaimWanted);
    }

    @Test
    void onlyTheTickHeadPassTouchesClaimInterestAndASiblingChunkKeepsIt() throws Exception {
        IslandRegistry.PIsland busy = owner(718L);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        List<String> events = new ArrayList<>();
        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Runner runner = (key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(busy, false, body);
        int threshold = PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.ESCALATE_AFTER_PASSES;
        busy.unitClaim.set(true);
        statuses.offer(1L, () -> events.add("one"));
        statuses.offer(2L, () -> events.add("two"));
        for (int pass = 0; pass < threshold; pass++) {
            // Status-callback drains between ticks neither count nor escalate.
            statuses.drain(runner, Pass.CALLBACK);
            statuses.drainAtTickHead(runner, key -> busy);
        }
        assertTrue(busy.statusClaimWanted);

        // Chunk 1 settles outside the tick-head pass (a status callback drain
        // while the unit happens to be between claims); chunk 2 is offered a
        // successor first so it stays pending after the same drain.
        statuses.offer(2L, () -> events.add("two-later"));
        busy.unitClaim.set(false);
        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Runner onlyChunkOne = (key, body) ->
                key == 1L && PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(busy, false, body);
        statuses.drain(onlyChunkOne, Pass.CALLBACK);
        assertEquals(List.of("one"), events);
        assertTrue(busy.statusClaimWanted, "a non-tick-head drain never drops the interest");
        busy.unitClaim.set(true);
        statuses.drainAtTickHead(runner, key -> busy);
        assertTrue(busy.statusClaimWanted, "chunk 2 is still escalated on the same owner");
        assertFalse(statuses.idle());

        busy.unitClaim.set(false);
        statuses.drainAtTickHead(runner, key -> busy);
        assertEquals(List.of("one", "two", "two-later"), events);
        assertFalse(busy.statusClaimWanted);
        assertTrue(statuses.idle());
    }

    @Test
    void ownerChangeRestartsTheDeferralStreakAndMovesTheInterest() throws Exception {
        IslandRegistry.PIsland first = owner(719L);
        IslandRegistry.PIsland second = owner(720L);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        List<String> events = new ArrayList<>();
        int threshold = PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.ESCALATE_AFTER_PASSES;
        first.unitClaim.set(true);
        second.unitClaim.set(true);
        statuses.offer(1L, () -> events.add("moved"));

        // Streak starts under `first`, then the chunk moves to `second` one
        // pass short of escalation: the count restarts, nothing is raised.
        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Runner underFirst = (key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(first, false, body);
        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Runner underSecond = (key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(second, false, body);
        for (int pass = 1; pass < threshold; pass++) statuses.drainAtTickHead(underFirst, key -> first);
        for (int pass = 1; pass < threshold; pass++) {
            statuses.drainAtTickHead(underSecond, key -> second);
            assertFalse(second.statusClaimWanted, "pass " + pass + " under the new owner");
        }
        assertFalse(first.statusClaimWanted);
        statuses.drainAtTickHead(underSecond, key -> second);
        assertTrue(second.statusClaimWanted);

        // An escalated chunk that moves again releases the old owner at once.
        statuses.drainAtTickHead(underFirst, key -> first);
        assertFalse(second.statusClaimWanted, "the old owner's interest ends when the chunk moves");
        assertFalse(first.statusClaimWanted, "the new owner needs its own full streak");
        assertEquals(List.of(), events);

        first.unitClaim.set(false);
        statuses.drainAtTickHead(underFirst, key -> first);
        assertEquals(List.of("moved"), events);
        assertTrue(statuses.idle());
    }

    @Test
    void statusInterestIsNotSavedOrRestoredByMainClaimScopes() throws Exception {
        IslandRegistry.PIsland busy = owner(721L);
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.Runner runner = (key, body) ->
                PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.runWithOwner(busy, false, body);
        int threshold = PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions.ESCALATE_AFTER_PASSES;
        busy.unitClaim.set(true);
        // A mainClaim spin's claim waiter ending must not be able to undo the
        // escalation: the two interests never share a writer.
        busy.announceClaimInterest();
        statuses.offer(1L, () -> {});
        for (int pass = 0; pass < threshold; pass++) statuses.drainAtTickHead(runner, key -> busy);
        assertTrue(busy.statusClaimWanted);
        busy.withdrawClaimInterest();
        assertFalse(busy.claimInterestAnnounced());
        assertTrue(busy.statusClaimWanted, "an ended claim waiter leaves the status interest raised");
        busy.unitClaim.set(false);
        statuses.drainAtTickHead(runner, key -> busy);
        assertFalse(busy.statusClaimWanted);
        assertTrue(statuses.idle());
    }

    @Test
    void failedGenerationCancelsUnenteredStatusBodiesWithoutAcknowledgingTheirEffects() {
        var statuses = new PersistentEntityUnloadRetryMixin.FabroliaStatusTransitions();
        List<String> effects = new ArrayList<>();
        statuses.offer(1L, () -> effects.add("hidden"));
        statuses.cancel();
        statuses.drain((key, body) -> { body.run(); return true; }, Pass.FLUSH);
        assertEquals(List.of(), effects);
    }

    @Test
    void diskLookupKeepsItsExactReceiverWhenWorkerRemovesTheLastMember() throws Exception {
        var storage = new EntitySectionStorage<>(TestEntity.class, ignored -> Visibility.TICKING);
        var guard = new DiskSectionAttachments(storage);
        long key = 17;
        TestEntity disk = new TestEntity(1, 16), last = new TestEntity(2, 16);
        var existing = storage.getOrCreateSection(key);
        existing.add(last);
        try (var pin = new DiskSectionAttachments.Pin(disk)) {
            guard.reserve(pin, key);
            var receiver = storage.getOrCreateSection(key);
            pin.bind(receiver);
            var exit = new java.util.concurrent.FutureTask<>(() -> {
                assertTrue(existing.remove(last));
                assertTrue(existing.isEmpty());
                guard.removeIfEmpty(key, existing);
                return null;
            });
            Thread.ofVirtual().start(exit);
            exit.get(3, TimeUnit.SECONDS); // the worker returns before disk add, not blocked behind it
            assertSame(receiver, storage.getSection(key));
            receiver.add(disk);
        }
        assertEquals(List.of(disk), storage.getSection(key).getEntities().toList());
        assertTrue(existing.remove(disk));
        guard.removeIfEmpty(key, existing);
        assertNull(storage.getSection(key), "no pin survives the admission");
    }

    @Test
    void failedDiskAddPrunesOnlyOnRequestAndNeverUndoesAPartialInsert() {
        var storage = new EntitySectionStorage<>(TestEntity.class, ignored -> Visibility.TICKING);
        var guard = new DiskSectionAttachments(storage);
        long key = 23;
        TestEntity disk = new TestEntity(1, 16);
        Error primary = new Error("native add failure");
        for (boolean prune : List.of(false, true)) {
            for (boolean inserted : List.of(false, true)) {
                var receiver = storage.getOrCreateSection(key);
                assertSame(primary, assertThrows(Error.class, () -> {
                    try (var outer = new DiskSectionAttachments.Pin(disk);
                         var inner = new DiskSectionAttachments.Pin(disk)) {
                        guard.reserve(outer, key);
                        outer.bind(receiver);
                        guard.reserve(inner, key);
                        if (prune) guard.removeIfEmpty(key, receiver); // even before lookup returns
                        inner.bind(receiver);
                        inner.close();
                        assertSame(receiver, storage.getSection(key), "outer pin still holds");
                        if (inserted) receiver.add(disk);
                        throw primary;
                    }
                }));
                if (prune && !inserted) assertNull(storage.getSection(key));
                else {
                    assertSame(receiver, storage.getSection(key));
                    assertEquals(inserted ? List.of(disk) : List.of(), receiver.getEntities().toList());
                }
                storage.remove(key);
            }
        }
    }

    @Test
    void staleEmptyObservationCannotDetachAReplacementOrACompletedDiskAdd() {
        long key = 31;
        TestEntity disk = new TestEntity(1, 16);
        // Interpose at the virtual isEmpty(), exactly where a modded predicate could reenter.
        var storage = new EntitySectionStorage<>(TestEntity.class, ignored -> Visibility.TICKING) {
            EntitySection<TestEntity> current;
            @Override public EntitySection<TestEntity> getSection(long pos) { return current; }
            @Override public void remove(long pos) { current = null; }
        };
        var guard = new DiskSectionAttachments(storage);
        storage.current = new EntitySection<>(TestEntity.class, Visibility.TICKING) {
            @Override public boolean isEmpty() {
                assertFalse(Thread.holdsLock(guard));
                if (!super.isEmpty()) return false;
                try (var pin = new DiskSectionAttachments.Pin(disk)) {
                    guard.reserve(pin, key);
                    pin.bind(this);
                    add(disk);
                }
                return true; // the pre-attachment observation
            }
        };
        guard.removeIfEmpty(key, storage.current);
        assertEquals(List.of(disk), storage.current.getEntities().toList());
        var replacement = new EntitySection<>(TestEntity.class, Visibility.TICKING);
        storage.current = new EntitySection<>(TestEntity.class, Visibility.TICKING) {
            @Override public boolean isEmpty() { storage.current = replacement; return true; }
        };
        guard.removeIfEmpty(key, storage.current);
        assertSame(replacement, storage.current);
    }

    @Test
    void finalPruneRespectsListenerEmptinessAndUnrelatedDiskWorkCannotInvalidateIt() {
        long key = 41;
        TestEntity disk = new TestEntity(1, 16);
        var storage = new EntitySectionStorage<>(TestEntity.class, ignored -> Visibility.TICKING) {
            EntitySection<TestEntity> current;
            @Override public EntitySection<TestEntity> getSection(long pos) { return current; }
            @Override public void remove(long pos) { current = null; }
        };
        var guard = new DiskSectionAttachments(storage);
        var section = new EntitySection<>(TestEntity.class, Visibility.TICKING) {
            boolean listener;
            int checks;
            @Override public boolean isEmpty() {
                assertFalse(Thread.holdsLock(guard));
                assertTrue(++checks <= 2, "unrelated loads must not restart the emptiness query");
                try (var unrelated = new DiskSectionAttachments.Pin(disk)) {
                    guard.reserve(unrelated, key + 1);
                }
                return !listener && super.isEmpty();
            }
        };
        storage.current = section;
        try (var pin = new DiskSectionAttachments.Pin(disk)) {
            guard.reserve(pin, key);
            pin.bind(section);
            guard.removeIfEmpty(key, section); // the last listener requested a native prune
            section.listener = true;         // another listener entered before pin release
        }
        assertSame(section, storage.current);
        section.listener = false;
        guard.removeIfEmpty(key, section);
        assertNull(storage.current);
        assertEquals(2, section.checks);
    }

    @Test
    void conditionalCallSiteRunsOnceOnItsCallerEvenWhenPhysicalRetirementIsDeferred() throws Exception {
        class Storage extends EntitySectionStorage<TestEntity> {
            final DiskSectionAttachments guard = new DiskSectionAttachments(this);
            int removals;
            Storage() { super(TestEntity.class, ignored -> Visibility.TICKING); }
            @Override public void remove(long key) {
                guard.remove(key, actual -> { removals++; super.remove(actual); });
            }
        }
        var storage = new Storage();
        long key = 43;
        var section = storage.getOrCreateSection(key);
        List<Thread> callerHooks = new ArrayList<>();
        var pin = new DiskSectionAttachments.Pin(new TestEntity(1, 16));
        storage.guard.reserve(pin, key);
        pin.bind(section);
        var attempt = new java.util.concurrent.FutureTask<>(() -> {
            storage.guard.requestRemoval(key, section, () -> {
                callerHooks.add(Thread.currentThread());
                storage.remove(key);
            });
            return null;
        });
        Thread worker = Thread.ofVirtual().start(attempt);
        try {
            attempt.get(3, TimeUnit.SECONDS);
            assertEquals(List.of(worker), callerHooks);
            assertEquals(0, storage.removals);
        } finally {
            pin.close();
        }
        assertEquals(1, storage.removals);
        assertNull(storage.getSection(key));
        assertEquals(List.of(worker), callerHooks, "releasing thread must never replay the call-site operation");
        var next = storage.getOrCreateSection(key);
        storage.guard.requestRemoval(key, next, () -> { callerHooks.add(Thread.currentThread()); storage.remove(key); });
        assertEquals(2, storage.removals);
        assertEquals(List.of(worker, Thread.currentThread()), callerHooks);
    }

    @Test
    void failingAddAndDeferredPrunePreserveTheOriginalThrowableEvenWhenIdentical() throws Exception {
        var probe = new StatusProbe();
        var slot = new ThreadLocal<DiskSectionAttachments.Pin>();
        var pinField = PersistentEntityUnloadRetryMixin.class.getDeclaredField("fabrolia$diskPin");
        pinField.setAccessible(true);
        pinField.set(probe, slot);
        var finish = PersistentEntityUnloadRetryMixin.class.getDeclaredMethod("fabrolia$finishDiskSectionAdd",
                EntitySection.class, EntityAccess.class, com.llamalad7.mixinextras.injector.wrapoperation.Operation.class,
                EntityAccess.class, boolean.class);
        finish.setAccessible(true);
        var disk = new TestEntity(1, 16);
        for (boolean identical : List.of(false, true)) {
            Error primary = new Error("add threw");
            Error cleanup = identical ? primary : new Error("removal threw");
            var storage = new EntitySectionStorage<>(TestEntity.class, ignored -> Visibility.TICKING) {
                @Override public void remove(long key) { throw cleanup; }
            };
            var guard = new DiskSectionAttachments(storage);
            var section = storage.getOrCreateSection(47);
            var pin = new DiskSectionAttachments.Pin(disk);
            slot.set(pin);
            guard.reserve(pin, 47);
            pin.bind(section);
            guard.removeIfEmpty(47, section);
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> throwing = args -> { throw primary; };
            try {
                var thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                        () -> finish.invoke(probe, section, disk, throwing, disk, true));
                assertSame(primary, thrown.getCause());
                assertEquals(identical ? List.of() : List.of(cleanup), List.of(primary.getSuppressed()));
            } finally {
                slot.remove();
            }
            assertDoesNotThrow(() -> pin.close(), "the disk consumer's outer cleanup cannot replay the prune");
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("interleaving did not advance");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static class Callbacks implements LevelCallback<TestEntity> {
        public void onCreated(TestEntity entity) {}
        public void onDestroyed(TestEntity entity) {}
        public void onTickingStart(TestEntity entity) {}
        public void onTickingEnd(TestEntity entity) {}
        public void onTrackingStart(TestEntity entity) {}
        public void onTrackingEnd(TestEntity entity) {}
        public void onSectionChange(TestEntity entity) {}
    }

    private static class Storage implements EntityPersistentStorage<TestEntity> {
        public CompletableFuture<ChunkEntities<TestEntity>> loadEntities(ChunkPos pos) {
            return CompletableFuture.completedFuture(new ChunkEntities<>(pos, List.of()));
        }
        public void storeEntities(ChunkEntities<TestEntity> entities) {}
        public void flush(boolean flushStorage) {}
    }

    private static final class TestEntity implements EntityAccess {
        final int id;
        final UUID uuid;
        BlockPos pos;
        boolean removed;
        EntityInLevelCallback callback = EntityInLevelCallback.NULL;
        TestEntity(int id, int y) {
            this.id = id;
            this.uuid = new UUID(0, id);
            this.pos = new BlockPos(0, y, 0);
        }
        void moveTo(int y) { pos = new BlockPos(0, y, 0); callback.onMove(); }
        public int getId() { return id; }
        public UUID getUUID() { return uuid; }
        public boolean isRemoved() { return removed; }
        public BlockPos blockPosition() { return pos; }
        public AABB getBoundingBox() { return new AABB(pos); }
        public void setLevelCallback(EntityInLevelCallback callback) { this.callback = callback; }
        public Stream<TestEntity> getSelfAndPassengers() { return Stream.of(this); }
        public Stream<TestEntity> getPassengersAndSelf() { return Stream.of(this); }
        public void setRemoved(Entity.RemovalReason reason) { removed = true; callback.onRemove(reason); }
        public boolean shouldBeSaved() { return true; }
        public boolean isAlwaysTicking() { return false; }
    }
}

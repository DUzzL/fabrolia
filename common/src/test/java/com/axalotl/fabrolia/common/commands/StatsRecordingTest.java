package com.axalotl.fabrolia.common.commands;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.platform.TestMinecraftPlatform;
import com.axalotl.fabrolia.common.regions.EntityTickLease;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.axalotl.fabrolia.common.utils.TickStats;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Window, ownership and delivery of the {@code /fabrolia stats entity <count> <ticks>} recording. */
@Isolated
class StatsRecordingTest {

    private final Map<String, Object> savedScheduler = new HashMap<>();
    private final List<TickStats.Recording> completed = new ArrayList<>();

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TestMinecraftPlatform.install();
    }

    @BeforeEach
    void isolate() throws Exception {
        for (String name : List.of("pool", "transitionPool", "orphanFatalFailure", "mainCurrentLevel")) {
            savedScheduler.put(name, TestUnsafe.get(RegionScheduler.class, null, name));
            TestUnsafe.set(RegionScheduler.class, null, name, null);
        }
        TickStats.discardRecording();
    }

    @AfterEach
    void restore() throws Exception {
        TickStats.discardRecording();
        for (var entry : savedScheduler.entrySet()) {
            TestUnsafe.set(RegionScheduler.class, null, entry.getKey(), entry.getValue());
        }
    }

    @Test
    void aSecondCommandNeitherDisturbsNorReceivesTheRunningRecording() throws Exception {
        Console first = new Console();
        Console second = new Console();

        assertEquals(1, first.run("fabrolia stats entity 5 2"));
        assertEquals(0, second.run("fabrolia stats entity 3 1"), "one recording at a time");
        assertEquals(1, second.messages.size());
        assertTrue(second.messages.getFirst().contains("still running"), second.messages.getFirst());

        ParallelProcessor.onServerTickStart(100);
        TickStats.Recording recording = TickStats.runningOrNull();
        assertNotNull(recording);
        assertEquals(1, second.run("fabrolia stats entity 5"));
        assertSame(recording, TickStats.runningOrNull(), "a count query leaves the recording alone");

        ParallelProcessor.onServerTickStart(101);
        assertEquals(0, first.reports());
        for (int tick = 102; tick <= 105; tick++) ParallelProcessor.onServerTickStart(tick);
        assertEquals(1, first.reports(), "the report arrives once");
        assertEquals(0, second.reports());

        assertEquals(1, second.run("fabrolia stats entity 3 1"), "the finished recording is released");
    }

    @Test
    void levelBatchesDoNotConsumeServerTicks() {
        assertTrue(TickStats.startRecording(2, completed::add));
        assertNull(TickStats.runningOrNull(), "the rest of the command's own tick is not recorded");
        ParallelProcessor.onServerTickStart(7);
        for (int level = 0; level < 3; level++) {
            ParallelProcessor.onEntityTickBatchEnd(System.nanoTime() - 1_000_000L);
        }
        ParallelProcessor.onServerTickStart(8);
        assertNotNull(TickStats.runningOrNull());
        assertTrue(completed.isEmpty());

        ParallelProcessor.onServerTickStart(9);
        assertEquals(2, completed.getFirst().ticks());
        assertTrue(completed.getFirst().entityPhaseNanos() >= 3_000_000L, "all levels count");
    }

    @Test
    void aPausedServerDoesNotAdvanceTheRecording() {
        assertTrue(TickStats.startRecording(1, completed::add));
        for (int loop = 0; loop < 5; loop++) ParallelProcessor.onServerTickStart(40);
        assertTrue(completed.isEmpty());
        ParallelProcessor.onServerTickStart(41);
        assertEquals(1, completed.size());
    }

    @Test
    void anEntityTickThatOutlivesItsWindowReachesNoLaterRecording() throws Exception {
        TickLevel level = allocate(TickLevel.class);
        assertTrue(TickStats.startRecording(1, completed::add));
        ParallelProcessor.onServerTickStart(1);
        level.body = () -> {
            ParallelProcessor.onServerTickStart(2);
            assertTrue(TickStats.startRecording(1, completed::add));
            ParallelProcessor.onServerTickStart(2);
        };
        level.tick(true);
        TickStats.Recording second = TickStats.runningOrNull();
        assertNotNull(second);
        assertEquals(0, completed.getFirst().total().workerTicks(), "a closed recording is final");
        assertEquals(0, second.total().workerTicks());

        level.body = () -> {};
        level.tick(true);
        level.tick(false);
        ParallelProcessor.onServerTickStart(3);
        assertSame(second, completed.getLast());
        assertEquals(1, second.total().workerTicks());
        assertEquals(1, second.total().mainTicks());
    }

    @Test
    void anEntityTickThatBeganBeforeTheWindowIsNotRecorded() throws Exception {
        TickLevel level = allocate(TickLevel.class);
        assertTrue(TickStats.startRecording(1, completed::add));
        level.body = () -> ParallelProcessor.onServerTickStart(1);
        level.tick(true);
        assertNotNull(TickStats.runningOrNull());
        assertEquals(0, TickStats.runningOrNull().total().workerTicks());
    }

    @Test
    void aNestedTicksTimeIsBookedOnce() throws Exception {
        TickLevel level = allocate(TickLevel.class);
        assertTrue(TickStats.startRecording(1, completed::add));
        ParallelProcessor.onServerTickStart(1);
        level.body = () -> {
            level.body = () -> {};
            level.tick(false);
        };
        level.tick(true);
        TickStats.Work total = TickStats.runningOrNull().total();
        assertEquals(1, total.workerTicks());
        assertEquals(1, total.mainTicks());
        assertEquals(0, total.mainNanos(), "it is part of the enclosing tick's time");
    }

    @Test
    void orderedMainPassCountsNestedTicksButNotTheirTimeTwice() throws Exception {
        TickLevel level = allocate(TickLevel.class);
        assertTrue(TickStats.startRecording(1, completed::add));
        ParallelProcessor.onServerTickStart(1);
        var recording = TickStats.runningOrNull();
        var expected = new IllegalStateException("nested tick failed");
        assertSame(expected, assertThrows(IllegalStateException.class,
                () -> recording.measureOrderedMain(() -> { throw expected; })));
        assertFalse(recording.inOrderedMainTick());
        level.body = () -> assertTrue(recording.inOrderedMainTick());
        long elapsed = recording.measureOrderedMain(() -> level.tick(false));
        ParallelProcessor.recordEntityTick(recording, EntityTypes.COW, false, elapsed);
        assertEquals(2L, recording.total().mainTicks());
        assertEquals(0L, recording.nanosOf(EntityTypes.ZOMBIE));
        assertEquals(elapsed, recording.total().mainNanos());
    }

    @Test
    void workIsTheRawSumOverAllThreads() {
        assertTrue(TickStats.startRecording(2, completed::add));
        ParallelProcessor.onServerTickStart(1);
        TickStats.Recording recording = TickStats.runningOrNull();
        ParallelProcessor.recordEntityTick(recording, EntityTypes.ZOMBIE, true, 4_000_000L);
        ParallelProcessor.recordEntityTick(recording, EntityTypes.ZOMBIE, false, 2_000_000L);
        ParallelProcessor.recordEntityTick(recording, EntityTypes.COW, true, 6_000_000L);
        ParallelProcessor.onServerTickStart(3);

        TickStats.Work total = recording.total();
        assertEquals(10_000_000L, total.workerNanos());
        assertEquals(2_000_000L, total.mainNanos());
        assertEquals(3.0, recording.millisPerTick(recording.nanosOf(EntityTypes.ZOMBIE)), 1e-9);
        assertEquals(3.0, recording.millisPerTick(recording.nanosOf(EntityTypes.COW)), 1e-9);
        assertEquals(0L, recording.nanosOf(EntityTypes.PIG));
    }

    @Test
    void serverStopDropsAWaitingOrRunningRecordingWithoutAReply() {
        assertTrue(TickStats.startRecording(1, completed::add));
        TickStats.discardRecording();
        ParallelProcessor.onServerTickStart(1);
        assertNull(TickStats.runningOrNull());

        assertTrue(TickStats.startRecording(1, completed::add));
        ParallelProcessor.onServerTickStart(1);
        TickStats.Recording stopped = TickStats.runningOrNull();
        TickStats.discardRecording();
        ParallelProcessor.recordEntityTick(stopped, EntityTypes.ZOMBIE, true, 1L);
        ParallelProcessor.onServerTickStart(2);
        assertEquals(0, stopped.total().workerTicks());
        assertTrue(completed.isEmpty());
        assertFalse(TickStats.hasRecording());
    }

    @Test
    void aSelectedFailureStopsTheRecordingBeforeItsReply() throws Exception {
        TickLevel level = allocate(TickLevel.class);
        assertTrue(TickStats.startRecording(1, completed::add));
        ParallelProcessor.onServerTickStart(1);
        RuntimeException winner = new RuntimeException("peer W");
        level.body = () -> RegionScheduler.publishFatalFailure(winner);

        assertSame(winner, assertThrows(RuntimeException.class, () -> level.tick(true)));
        assertEquals(0, TickStats.runningOrNull().total().workerTicks());
        assertSame(winner, assertThrows(RuntimeException.class, () -> ParallelProcessor.onServerTickStart(2)));
        assertTrue(completed.isEmpty());
    }

    private static final class Console {
        final List<String> messages = new ArrayList<>();
        private final CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        private final CommandSourceStack source;

        Console() throws Exception {
            dispatcher.register(StatsCommand.registerStatus(Commands.literal("fabrolia")));
            var output = (CommandSource) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{CommandSource.class}, (proxy, method, args) -> {
                        if (method.getReturnType() == boolean.class) return true;
                        messages.add(((Component) args[0]).getString());
                        return null;
                    });
            source = new CommandSourceStack(output, Vec3.ZERO, Vec2.ZERO, null,
                    PermissionSet.ALL_PERMISSIONS, Component.literal("Server"), allocate(EmptyServer.class));
        }

        int run(String command) throws Exception {
            return dispatcher.execute(command, source);
        }

        long reports() {
            return messages.stream().filter(message -> message.contains("Recorded ")).count();
        }
    }

    /** A server without levels whose queue runs at once. */
    private static final class EmptyServer extends DedicatedServer {
        private EmptyServer() { super(null, null, null, null, null, null, null, null, null, null); }
        @Override public Iterable<ServerLevel> getAllLevels() { return List.of(); }
        @Override public void execute(Runnable task) { task.run(); }
    }

    private static final class TickLevel extends ServerLevel {
        Runnable body;
        private TickLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public void tickNonPassenger(Entity entity) { body.run(); }

        void tick(boolean worker) {
            try {
                Subject subject = allocate(Subject.class);
                subject.lease = new EntityTickLease();
                ParallelProcessor.tickEntityVanillaGuarded(this, subject, worker);
            } catch (InstantiationException failure) {
                throw new AssertionError(failure);
            }
        }
    }

    private static final class Subject extends Zombie implements ParallelProcessor.TickGuard {
        EntityTickLease lease;
        private Subject() { super(null); }
        @Override public EntityType<? extends Zombie> getType() { return EntityTypes.ZOMBIE; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte value) {}
    }
}

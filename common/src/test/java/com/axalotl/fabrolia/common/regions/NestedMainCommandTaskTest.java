package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.network.PacketProcessorAccessor;
import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import com.axalotl.fabrolia.common.regions.AsyncIslandPlayerTicks.InboundPacket;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;

/**
 * 3.3.0 pre-release 4, two players: the dead player A sent a chat command and then its respawn.
 * A's command task drained A's FIFO on past its command, so A's respawn ran inside the command
 * task, and the respawn's wait for its spawn chunk ({@code ServerPlayer.adjustSpawnLocation},
 * a vanilla {@code managedBlock}) ran player B's queued command task: "nested A5 Main command
 * task", server stop. Vanilla runs any queued server task inside such a wait, another player's
 * command included, and also inside a command body that waits ({@code /reload}). A command task
 * now nests over another player's task; a command of the same player still waits for the one
 * running further up the stack and runs after it.
 *
 * <p>The server queue is the fixture's {@code pendingRunnables}; {@link Fixture#pump} stands for
 * {@code managedBlock}: it runs the queued tasks and, like {@code BlockableEventLoop.doRunTask},
 * records what a task throws instead of letting it unwind the waiting body.</p>
 */
@Isolated
@Timeout(20)
final class NestedMainCommandTaskTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    /** The pre-release 4 crash: B's command task runs inside A's respawn inside A's command task. */
    @Test
    void anotherPlayersCommandRunsInsideTheRespawnThatACommandTaskDrains() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                long nestedBefore = AsyncIslandPacketContinuations.NESTED_COMMAND_TASKS.sum();

                // A is dead: its chat command, then its respawn, which waits for its spawn chunk.
                f.enqueue(f.a, f.stageOne(f.a, () -> effects.add("A command")));
                f.enqueue(f.a, new InboundPacket(new InProcess(() -> {
                    effects.add("A respawn waits");
                    f.pump(pumped);
                    effects.add("A respawn done");
                }), f.a.connection));
                // A's ingress task runs the command's first stage, which queues the command task.
                f.runNext();
                assertEquals(1, f.mainTasks.size(), "A's command task");
                // B's chat command arrives; its ingress task is queued behind A's command task.
                f.enqueue(f.b, f.stageOne(f.b, () -> effects.add("B command")));

                f.runAll(pumped);

                assertEquals(List.of("A command", "A respawn waits", "B command", "A respawn done"),
                        effects, "B's command runs inside A's respawn wait, as vanilla runs it");
                assertEquals(List.of(), pumped, "no task failed inside the wait");
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                assertEquals(1L, AsyncIslandPacketContinuations.NESTED_COMMAND_TASKS.sum() - nestedBefore);
                f.assertDrained();

                // A later command of either player still runs as a top-level task.
                f.enqueue(f.b, f.stageOne(f.b, () -> effects.add("B later")));
                f.runAll(pumped);
                assertEquals("B later", effects.getLast());
                assertEquals(List.of(), pumped);
                f.assertDrained();
            });
        }
    }

    /** A command body that waits on Main (vanilla {@code /reload}) runs another player's command. */
    @Test
    void anotherPlayersCommandRunsInsideACommandBodyThatWaits() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                f.enqueue(f.a, f.stageOne(f.a, () -> {
                    effects.add("A reload begins");
                    f.pump(pumped);
                    effects.add("A reload ends");
                }));
                f.runNext();
                f.enqueue(f.b, f.stageOne(f.b, () -> effects.add("B command")));

                f.runAll(pumped);

                assertEquals(List.of("A reload begins", "B command", "A reload ends"), effects);
                assertEquals(List.of(), pumped);
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                f.assertDrained();
            });
        }
    }

    /**
     * Two commands of the same player, both queued, the first one's body waits on Main: the second
     * command task is pumped inside the first one. It waits (the pre-release 3 rule for a command
     * pumped under a handler of its listener) and runs once, after the first command.
     */
    @Test
    void aSecondCommandOfTheSamePlayerWaitsForTheCommandRunningAboveIt() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                // A FIFO entry ahead of both markers, as when both first stages ran on the island.
                f.enqueue(f.a, new InboundPacket(new InProcess(() -> effects.add("A packet")),
                        f.a.connection));
                Runnable first = f.publishCommand(f.a, () -> {
                    effects.add("A first begins");
                    f.pump(pumped);
                    effects.add("A first ends");
                });
                Runnable second = f.publishCommand(f.a, () -> effects.add("A second"));
                f.schedule(first);
                f.schedule(second);
                long deferralsBefore = AsyncIslandPlayerTicks.NESTED_COMMAND_DEFERRALS.sum();

                f.runAll(pumped);

                assertEquals(List.of("A packet", "A first begins", "A first ends", "A second"), effects,
                        "the second command runs once, after the first");
                assertEquals(List.of(), pumped);
                assertEquals(1L, AsyncIslandPlayerTicks.NESTED_COMMAND_DEFERRALS.sum() - deferralsBefore);
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                f.assertDrained();
            });
        }
    }

    /**
     * The same as above after A disconnected: both command markers are retained terminally and the
     * first command runs its body directly (no FIFO handler is active). The second command task is
     * pumped inside the first one while it is already the head of the retained FIFO; it still waits
     * and runs once, after the first command, rescheduled when the first one completes.
     */
    @Test
    void aRetainedSecondCommandWaitsForTheCommandRunningAboveItAfterADisconnect() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                // A FIFO entry ahead of both markers; the disconnect drops it, as vanilla drops the
                // packets of a closed connection.
                f.enqueue(f.a, new InboundPacket(new InProcess(() -> effects.add("A packet")),
                        f.a.connection));
                Runnable first = f.publishCommand(f.a, () -> {
                    effects.add("A first begins");
                    f.pump(pumped);
                    effects.add("A first ends");
                });
                Runnable second = f.publishCommand(f.a, () -> effects.add("A second"));
                AsyncIslandPlayerTicks.runPhysicalMainDisconnect(f.a.connection, f.level.getServer(),
                        () -> effects.add("A disconnect"));
                synchronized (f.a.state) {
                    assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED, f.a.state.session.view().phase());
                    assertEquals(2, f.a.state.terminalMainCommands.size(), "both markers retained");
                    assertTrue(f.a.state.mainIngress.isEmpty());
                }
                f.schedule(first);
                f.schedule(second);

                f.runAll(pumped);

                assertEquals(List.of("A disconnect", "A first begins", "A first ends", "A second"), effects,
                        "the retained second command runs once, after the first");
                assertEquals(List.of(), pumped);
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                assertTrue(f.mainTasks.isEmpty());
                synchronized (f.a.state) {
                    assertTrue(f.a.state.terminalMainCommands.isEmpty(), "both retained commands consumed");
                }
            });
        }
    }

    /**
     * Review finding 1: A's respawn runs as a handler of A's Main ingress task (no command task below
     * it), A's command marker is queued behind it, and the respawn's wait for its spawn chunk pumps
     * the server queue. A's command task waits for the handler. Then A disconnects inside the same
     * wait (a mod's synchronous teardown in another queued task); its marker moves to the terminal
     * FIFO and the command task is published again, still inside the wait. It must wait for the
     * handler again, and run once, after the respawn: the drain publishes it on its disconnected
     * return.
     */
    @Test
    void aRetainedCommandWaitsForTheHandlerOfItsListenerAcrossADisconnect() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                f.enqueue(f.a, new InboundPacket(new InProcess(() -> {
                    effects.add("A respawn waits");
                    f.pump(pumped);
                    effects.add("A respawn done");
                }), f.a.connection));
                // The command's first stage ran on A's island after the respawn reached Main's FIFO.
                f.schedule(f.publishCommand(f.a, () -> effects.add("A command")));
                MinecraftServer server = f.level.getServer();
                server.schedule(new TickTask(server.getTickCount(), () ->
                        AsyncIslandPlayerTicks.runPhysicalMainDisconnect(f.a.connection, server,
                                () -> effects.add("A disconnect"))));
                long deferralsBefore = AsyncIslandPlayerTicks.NESTED_COMMAND_DEFERRALS.sum();

                f.runAll(pumped);

                assertEquals(List.of("A respawn waits", "A disconnect", "A respawn done", "A command"),
                        effects, "the retained command runs once, after the respawn");
                assertEquals(List.of(), pumped);
                assertEquals(2L, AsyncIslandPlayerTicks.NESTED_COMMAND_DEFERRALS.sum() - deferralsBefore,
                        "the queued wait and the terminal wait inside the handler");
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                assertTrue(f.mainTasks.isEmpty());
                synchronized (f.a.state) {
                    assertEquals(IslandPlayerTurnSession.Phase.DISCONNECTED, f.a.state.session.view().phase());
                    assertTrue(f.a.state.terminalMainCommands.isEmpty(), "the retained command consumed");
                    assertFalse(f.a.state.mainIngressHandlerActive);
                }
            });
        }
    }

    /**
     * Review finding 2: a Main-owned player's listener tick runs directly on Main under its execution
     * lease (no ingress handler). An End exit inside it waits for the spawn chunk
     * ({@code ServerPlayer.adjustSpawnLocation}, a vanilla managed block). The player's own packets
     * and chat command that arrive meanwhile wait until the tick ended, as vanilla's
     * {@code PacketProcessor} keeps them for the next tick; another player's packets still run inside
     * the wait (vanilla never pumps play packets there; a known deviation of the shared server queue).
     */
    @Test
    void ownPacketsAndCommandsWaitForTheListenersOwnMainTick() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                long handlersBefore = AsyncIslandPlayerTicks.OWN_LEASE_INGRESS_HANDLERS.sum();
                long commandsBefore = AsyncIslandPlayerTicks.OWN_LEASE_COMMAND_TASKS.sum();
                long waitsBefore = AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum();

                f.runDirectListenerTick(f.a, () -> {
                    effects.add("A tick begins");
                    try {
                        f.enqueue(f.a, new InboundPacket(new InProcess(() -> effects.add("A move")),
                                f.a.connection));
                        f.enqueue(f.a, f.stageOne(f.a, () -> effects.add("A command")));
                        f.enqueue(f.b, new InboundPacket(new InProcess(() -> effects.add("B move")),
                                f.b.connection));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                    f.pump(pumped);
                    effects.add("A tick ends");
                });
                f.runAll(pumped);

                assertEquals(List.of("A tick begins", "B move", "A tick ends", "A move", "A command"), effects);
                assertEquals(List.of(), pumped);
                assertEquals(0L, AsyncIslandPlayerTicks.OWN_LEASE_INGRESS_HANDLERS.sum() - handlersBefore);
                assertEquals(0L, AsyncIslandPlayerTicks.OWN_LEASE_COMMAND_TASKS.sum() - commandsBefore);
                assertEquals(1L, AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum() - waitsBefore, "A's drain");
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                f.assertDrained();
            });
        }
    }

    /**
     * The same with A's command marker already published behind a move (for this Main-owned player,
     * Netty's {@code handleChatCommand} publishes the marker and queues the command task while A's
     * tick runs): A's ingress task and A's command task are both pumped inside A's own tick. Both
     * wait; the move and then the command run once, after the tick.
     */
    @Test
    void aPublishedCommandWaitsForTheListenersOwnMainTick() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                long waitsBefore = AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum();
                long deferralsBefore = AsyncIslandPlayerTicks.NESTED_COMMAND_DEFERRALS.sum();

                f.runDirectListenerTick(f.a, () -> {
                    effects.add("A tick begins");
                    try {
                        // A move that arrived first, then the command that Netty's handleChatCommand
                        // published for this Main-owned player.
                        f.enqueue(f.a, new InboundPacket(new InProcess(() -> effects.add("A move")),
                                f.a.connection));
                        f.schedule(f.publishCommand(f.a, () -> effects.add("A command")));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                    f.pump(pumped);
                    effects.add("A tick ends");
                });
                f.runAll(pumped);

                assertEquals(List.of("A tick begins", "A tick ends", "A move", "A command"), effects);
                assertEquals(List.of(), pumped);
                assertEquals(2L, AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum() - waitsBefore,
                        "A's ingress task and A's command task");
                assertEquals(1L, AsyncIslandPlayerTicks.NESTED_COMMAND_DEFERRALS.sum() - deferralsBefore);
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                f.assertDrained();
            });
        }
    }

    /**
     * A disconnect inside the listener's own tick (a synchronous teardown in another queued task)
     * moves the waiting command to the terminal FIFO; the lease's end publishes it and it runs once.
     */
    @Test
    void aCommandWaitingForTheOwnTickRunsAfterADisconnectInsideIt() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                MinecraftServer server = f.level.getServer();

                f.runDirectListenerTick(f.a, () -> {
                    effects.add("A tick begins");
                    try {
                        // A move that arrived first, then the command that Netty's handleChatCommand
                        // published for this Main-owned player.
                        f.enqueue(f.a, new InboundPacket(new InProcess(() -> effects.add("A move")),
                                f.a.connection));
                        f.schedule(f.publishCommand(f.a, () -> effects.add("A command")));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                    server.schedule(new TickTask(server.getTickCount(), () ->
                            AsyncIslandPlayerTicks.runPhysicalMainDisconnect(f.a.connection, server,
                                    () -> effects.add("A disconnect"))));
                    f.pump(pumped);
                    effects.add("A tick ends");
                });
                f.runAll(pumped);

                // The disconnect drops the move, as vanilla drops the packets of a closed connection.
                assertEquals(List.of("A tick begins", "A disconnect", "A tick ends", "A command"), effects);
                assertEquals(List.of(), pumped);
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                assertTrue(f.mainTasks.isEmpty());
                synchronized (f.a.state) {
                    assertTrue(f.a.state.terminalMainCommands.isEmpty(), "the retained command consumed");
                    assertEquals(0, f.a.state.mainExecutionLeases);
                    assertFalse(f.a.state.mainIngressLeaseParked);
                }
            });
        }
    }

    /**
     * Review p5rf nit 4: the last lease ends in MAIN while A's drain marker belongs to an ingress task
     * that is queued but has not run ({@code queuedIngressTask != null}). The resume schedules no
     * second drain; it publishes the parked command, which runs once, after the queued move.
     */
    @Test
    void aParkedCommandIsRepublishedWhileTheIngressTaskIsStillQueued() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                long waitsBefore = AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum();

                f.runDirectListenerTick(f.a, () -> {
                    effects.add("A tick begins");
                    try {
                        f.enqueue(f.a, new InboundPacket(new InProcess(() -> effects.add("A move")),
                                f.a.connection));
                        // The command Netty published for A queues its task behind A's ingress task.
                        f.schedule(f.publishCommand(f.a, () -> effects.add("A command")));
                        // Only the command task is pumped: it waits for A's tick.
                        TickTask ingress = f.mainTasks.poll();
                        f.runNext();
                        f.mainTasks.add(ingress);
                        synchronized (f.a.state) {
                            assertTrue(f.a.state.mainIngressLeaseParked);
                            assertTrue(f.a.state.mainIngressScheduled);
                            assertNotNull(f.a.state.queuedIngressTask, "A's ingress task is still queued");
                        }
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                    effects.add("A tick ends");
                });
                synchronized (f.a.state) {
                    assertFalse(f.a.state.mainIngressLeaseParked);
                    assertEquals(0, f.a.state.mainExecutionLeases);
                }
                assertEquals(2, f.mainTasks.size(), "the queued ingress task and the republished command");
                f.runAll(pumped);

                assertEquals(List.of("A tick begins", "A tick ends", "A move", "A command"), effects);
                assertEquals(List.of(), pumped);
                assertEquals(1L, AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum() - waitsBefore);
                assertDoesNotThrow(RegionScheduler::throwWorkerFailureIfAny);
                f.assertDrained();
            });
        }
    }

    /**
     * Review p5rf nit 4: nested leases 1 -> 2 -> 1 -> 0. A's drain, pumped inside the inner body, waits.
     * The inner lease's end leaves it parked (a lease is still held); only the outer end resumes it.
     */
    @Test
    void parkedWorkResumesOnlyWhenTheOutermostLeaseEnds() throws Exception {
        try (Fixture f = new Fixture()) {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                long waitsBefore = AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum();

                f.runDirectListenerTick(f.a, () -> {
                    effects.add("outer begins");
                    try {
                        f.runLease(f.a, () -> {
                            effects.add("inner begins");
                            try {
                                f.enqueue(f.a, new InboundPacket(
                                        new InProcess(() -> effects.add("A move")), f.a.connection));
                            } catch (Exception failure) {
                                throw new AssertionError(failure);
                            }
                            f.pump(pumped);
                            synchronized (f.a.state) {
                                assertEquals(2, f.a.state.mainExecutionLeases);
                                assertTrue(f.a.state.mainIngressLeaseParked);
                            }
                            effects.add("inner ends");
                        });
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                    synchronized (f.a.state) {
                        assertEquals(1, f.a.state.mainExecutionLeases);
                        assertTrue(f.a.state.mainIngressLeaseParked, "the outer lease still holds it");
                    }
                    assertTrue(f.mainTasks.isEmpty(), "nothing resumed at the inner end");
                    effects.add("outer ends");
                });
                synchronized (f.a.state) {
                    assertEquals(0, f.a.state.mainExecutionLeases);
                    assertFalse(f.a.state.mainIngressLeaseParked);
                }
                f.runAll(pumped);

                assertEquals(List.of("outer begins", "inner begins", "inner ends", "outer ends", "A move"),
                        effects);
                assertEquals(List.of(), pumped);
                assertEquals(1L, AsyncIslandPlayerTicks.OWN_LEASE_WAITS.sum() - waitsBefore);
                f.assertDrained();
            });
        }
    }

    /**
     * Review p5rf nit 4: the listener body fails after A's drain parked behind its lease. The failure
     * is the fail-stop winner; the lease's end clears the park without resuming anything (no task is
     * queued, the move never runs) and the failure propagates. Stopping the pool rethrows it.
     */
    @Test
    void aFailedLeaseBodyResumesNothingAndPropagates() throws Exception {
        Fixture f = new Fixture();
        Throwable[] thrown = new Throwable[1];
        IllegalStateException bodyFailure = new IllegalStateException("A's listener tick failed");
        try {
            f.withIngressMain(() -> {
                List<String> effects = new ArrayList<>();
                List<Throwable> pumped = new ArrayList<>();
                AssertionError failure = assertThrows(AssertionError.class,
                        () -> f.runDirectListenerTick(f.a, () -> {
                            try {
                                f.enqueue(f.a, new InboundPacket(
                                        new InProcess(() -> effects.add("A move")), f.a.connection));
                            } catch (Exception enqueue) {
                                throw new AssertionError(enqueue);
                            }
                            f.pump(pumped);
                            synchronized (f.a.state) {
                                assertTrue(f.a.state.mainIngressLeaseParked);
                            }
                            throw bodyFailure;
                        }));
                thrown[0] = failure.getCause();
                assertSame(bodyFailure, thrown[0], "the body's failure is the winner, unchanged");
                synchronized (f.a.state) {
                    assertEquals(0, f.a.state.mainExecutionLeases);
                    assertFalse(f.a.state.mainIngressLeaseParked);
                }
                assertTrue(f.mainTasks.isEmpty(), "nothing was resumed after the failure");
                assertEquals(List.of(), effects);
                assertEquals(List.of(), pumped);
            });
        } finally {
            Throwable stopped = assertThrows(Throwable.class, f::close);
            if (thrown[0] != null) assertSame(thrown[0], stopped, "the pool stop rethrows the body's fatal");
        }
    }

    /**
     * A broken frame stack (here: the body drops the running task's frame, as a nested task that
     * left without restoring the frame it found would) fails the command task loud. The task still
     * restores the frame it found, so the thread does not keep a stale frame. The failure is the
     * generation's fatal: stopping the fixture's pool rethrows it.
     */
    @Test
    void aCommandTaskThatReturnsOverAFrameItDidNotPushFailsStop() throws Exception {
        Fixture f = new Fixture();
        Throwable[] thrown = new Throwable[1];
        try {
            f.withIngressMain(() -> {
                ThreadLocal<?> frames = (ThreadLocal<?>) get(AsyncIslandPacketContinuations.class, null,
                        "MAIN_COMMAND_TASK");
                f.enqueue(f.a, f.stageOne(f.a, frames::remove));
                f.runNext(); // A's ingress: the first stage queues the command task

                thrown[0] = assertThrows(Throwable.class, f::runNext);

                List<String> messages = new ArrayList<>();
                messages.add(thrown[0].getMessage());
                for (Throwable suppressed : thrown[0].getSuppressed()) messages.add(suppressed.getMessage());
                assertTrue(messages.contains("A5 Main command task returned over a frame it did not push"),
                        messages.toString());
                assertNull(frames.get(), "the frame the task found is current again");
            });
        } finally {
            Throwable stopped = assertThrows(Throwable.class, f::close);
            if (thrown[0] != null) assertSame(thrown[0], stopped, "the pool stop rethrows the task's fatal");
        }
    }

    /** An A5 listener-lane entry whose handler runs {@code body} (a chat first stage, a respawn). */
    record InProcess(Runnable body)
            implements Packet<ServerGamePacketListenerImpl>, InProcessListenerPacket {
        @Override public PacketType<? extends Packet<ServerGamePacketListenerImpl>> type() { return null; }
        @Override public void handle(ServerGamePacketListenerImpl listener) { body.run(); }
    }

    interface CheckedBody { void run() throws Exception; }

    /** Two Main-owned players of one level and the server's task queue; also of {@link RoutedMutationLifetimeTest}. */
    static final class Fixture implements AutoCloseable {
        final RegionWorkerPool pool;
        final IslandRegistry.PIsland island;
        final TestLevel level;
        final RegionizedServer runtime;
        final TestPlayer a;
        final TestPlayer b;
        final Map<ServerLevel, RegionizedServer> levels;
        final ConcurrentLinkedQueue<TickTask> mainTasks = new ConcurrentLinkedQueue<>();
        final Object previousPool = get(RegionScheduler.class, null, "pool");
        final Object previousServer = get(RegionScheduler.class, null, "server");
        final Object previousActive = get(RegionScheduler.class, null, "active");
        final boolean previousThreading = FabroliaConfig.enableRegionThreading;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            assertNull(previousPool);
            MinecraftServer server = (MinecraftServer) unsafe().allocateInstance(TestDedicatedServer.class);
            set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            set(MinecraftServer.class, server, "levels", Map.of());
            set(net.minecraft.util.thread.BlockableEventLoop.class, server, "pendingRunnables", mainTasks);
            pool = new RegionWorkerPool(1);
            level = (TestLevel) unsafe().allocateInstance(TestLevel.class);
            level.server = server;
            runtime = new RegionizedServer(level, new RegionGrid(3));
            runtime.asyncActive = true;
            var cells = new it.unimi.dsi.fastutil.longs.LongArrayList();
            cells.add(runtime.regionizer().grid.keyFor(0, 0));
            runtime.islandRegistry.applyRebuildCells(List.of(cells), 0L);
            island = runtime.islandRegistry.byCell(cells.getLong(0));
            island.level = level;
            Long2ObjectOpenHashMap<EpochDomain> domains = new Long2ObjectOpenHashMap<>();
            domains.put(cells.getLong(0), island.domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", domains);
            a = player("player A", 1L);
            b = player("player B", 2L);
            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, null, "PER_LEVEL");
            pool.start();
            set(RegionScheduler.class, null, "pool", pool);
            set(RegionScheduler.class, null, "server", server);
            set(RegionScheduler.class, null, "active", true);
            FabroliaConfig.enableRegionThreading = true;
            levels.put(level, runtime);
        }

        /** A Main-owned player: its turn session has published MAIN. */
        TestPlayer player(String name, long sequence) throws Exception {
            TestPlayer player = (TestPlayer) unsafe().allocateInstance(TestPlayer.class);
            player.name = name;
            player.localLevel = level;
            set(Entity.class, player, "passengers", ImmutableList.of());
            set(Entity.class, player, "chunkPosition", new ChunkPos(0, 0));
            set(Entity.class, player, "blockPosition", new BlockPos(0, 64, 0));
            player.state = new AsyncIslandPlayerTicks.PlayerState();
            TestListener listener = (TestListener) unsafe().allocateInstance(TestListener.class);
            listener.state = player.state;
            player.connection = listener;
            listener.player = player;
            var owner = new IslandPlayerTurnSession.OwnerStamp(player, listener, island,
                    island.id, island.gen, island.domain, 0L, sequence,
                    IslandPlayerTurnSession.PlayerKind.REAL);
            var session = player.state.session;
            assertTrue(session.attach(owner));
            var handoff = session.beginMainHandoff(owner).orElseThrow();
            assertTrue(session.completeMainHandoff(handoff).orElseThrow().isEmpty());
            assertTrue(session.finishMainHandoff(handoff));
            assertEquals(IslandPlayerTurnSession.Phase.MAIN, session.view().phase());
            synchronized (player.state) {
                player.state.listenerGate = listener;
            }
            return player;
        }

        void withIngressMain(CheckedBody body) throws Exception {
            Object priorMain = get(ParallelProcessor.class, null, "server");
            Object priorEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
            try {
                set(ParallelProcessor.class, null, "server", level.getServer());
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
                body.run();
            } finally {
                set(RegionalPlayerEntityTicksV2.class, null, "enabled", priorEnabled);
                set(ParallelProcessor.class, null, "server", priorMain);
            }
        }

        /** A decoded packet reaching the player's Main ingress (its first one arms the ingress task). */
        void enqueue(TestPlayer player, InboundPacket envelope) throws Exception {
            var method = AsyncIslandPlayerTicks.class.getDeclaredMethod("enqueueMainIngressLocked",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerGamePacketListenerImpl.class,
                    InboundPacket.class);
            method.setAccessible(true);
            synchronized (player.state) {
                method.invoke(null, player.state, player.connection, envelope);
            }
        }

        /** The entity body Main owes the player, at the end of the player's Main ingress. */
        void oweEntityBody(TestPlayer player) throws Exception {
            var marker = AsyncIslandPlayerTicks.class.getDeclaredMethod("newMainEntityOrdinalLocked",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerGamePacketListenerImpl.class,
                    ServerPlayer.class);
            marker.setAccessible(true);
            synchronized (player.state) {
                enqueue(player, (InboundPacket) marker.invoke(null, player.state, player.connection, player));
            }
        }

        /** The listener names its server, as a live one does; the server's packet processor is open. */
        void bindServer(TestPlayer player) throws Exception {
            set(MinecraftServer.class, level.server, "packetProcessor",
                    unsafe().allocateInstance(OpenPacketProcessor.class));
            ((TestListener) player.connection).boundServer = level.server;
        }

        /**
         * A chat command packet: its handler is the first stage, which publishes the command marker
         * and queues the command task in vanilla's {@code server.execute} slot
         * ({@code ServerGamePacketListenerDeferredContinuationMixin}).
         */
        InboundPacket stageOne(TestPlayer player, Runnable command) {
            return new InboundPacket(new InProcess(() -> {
                try {
                    schedule(publishCommand(player, command));
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            }), player.connection);
        }

        /** The real tagged command publication; only the mixin's capture is substituted. */
        Runnable publishCommand(TestPlayer player, Runnable command) throws Exception {
            var capture = AsyncIslandPacketContinuations.ContinuationOwner.class.getDeclaredConstructor(
                    ServerGamePacketListenerImpl.class, ServerPlayer.class,
                    AsyncIslandPlayerTicks.PlayerState.class, ServerLevel.class, RegionizedServer.class,
                    long.class);
            capture.setAccessible(true);
            var owner = capture.newInstance(player.connection, player, player.state, level, runtime,
                    player.fabrolia$playerLifecycleEpoch());
            Runnable task = AsyncIslandPacketContinuations.enqueueMainCommand(
                    owner, "test command", command);
            assertNotNull(task);
            return task;
        }

        /**
         * The player's listener tick run directly on Main under its execution lease, as
         * {@code AsyncIslandPlayerTicks.runMainListenerTick} runs it for a Main-owned player whose ingress
         * is idle (no handler, no command task).
         */
        void runDirectListenerTick(TestPlayer player, Runnable body) throws Exception {
            var begin = AsyncIslandPlayerTicks.class.getDeclaredMethod("runMainListenerLeaseLocked",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerPlayer.class,
                    IslandPlayerTurnSession.Phase.class);
            begin.setAccessible(true);
            Object lease;
            synchronized (player.state) {
                assertFalse(player.state.mainIngressScheduled, "an idle ingress");
                lease = begin.invoke(null, player.state, player, IslandPlayerTurnSession.Phase.MAIN);
            }
            var execute = lease.getClass().getDeclaredMethod("execute", Runnable.class);
            execute.setAccessible(true);
            try {
                execute.invoke(lease, body);
            } catch (java.lang.reflect.InvocationTargetException failure) {
                throw new AssertionError(failure.getCause());
            }
        }

        /** A further Main execution lease of the player inside a running one (a nested body). */
        void runLease(TestPlayer player, Runnable body) throws Exception {
            var begin = AsyncIslandPlayerTicks.class.getDeclaredMethod("runMainListenerLeaseLocked",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerPlayer.class,
                    IslandPlayerTurnSession.Phase.class);
            begin.setAccessible(true);
            Object lease;
            synchronized (player.state) {
                lease = begin.invoke(null, player.state, player, IslandPlayerTurnSession.Phase.MAIN);
            }
            var execute = lease.getClass().getDeclaredMethod("execute", Runnable.class);
            execute.setAccessible(true);
            try {
                execute.invoke(lease, body);
            } catch (java.lang.reflect.InvocationTargetException failure) {
                throw new AssertionError(failure.getCause());
            }
        }

        void schedule(Runnable commandTask) {
            MinecraftServer server = level.getServer();
            server.schedule(new TickTask(server.getTickCount(),
                    () -> RegionScheduler.runSuccessBodyIfHealthy(commandTask)));
        }

        void runNext() {
            mainTasks.remove().run();
        }

        /** The top-level task loop; a failing task fails the test. */
        void runAll(List<Throwable> pumped) {
            for (int i = 0; i < 64; i++) {
                TickTask task = mainTasks.poll();
                if (task == null) return;
                task.run();
                assertEquals(List.of(), pumped, "a pumped task failed");
            }
            fail("the server queue did not drain");
        }

        /** {@code managedBlock}: runs the queued tasks; what one throws is recorded, as vanilla logs it. */
        void pump(List<Throwable> failures) {
            for (TickTask task; (task = mainTasks.poll()) != null;) {
                try {
                    task.run();
                } catch (Throwable thrown) {
                    failures.add(thrown);
                }
            }
        }

        void assertDrained() {
            assertTrue(mainTasks.isEmpty());
            for (TestPlayer player : List.of(a, b)) {
                synchronized (player.state) {
                    assertTrue(player.state.mainIngress.isEmpty(), player.name + " FIFO");
                    assertFalse(player.state.mainIngressScheduled, player.name + " drain marker");
                    assertFalse(player.state.mainIngressHandlerActive, player.name + " handler");
                }
            }
        }

        @Override public void close() throws Exception {
            try {
                withIngressMain(() -> {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    pool.stop(() -> {
                        for (TickTask task; (task = mainTasks.poll()) != null;) {
                            assertTrue(System.nanoTime() < deadline, "fixture Main tasks did not stop");
                            task.run();
                        }
                        assertTrue(System.nanoTime() < deadline, "fixture scheduler obligations did not stop");
                        pool.drainMainSafeAll(true);
                        RegionScheduler.drainMainSyncTicks();
                        IslandCommands.drainRoutedBatch();
                    });
                });
            } finally {
                levels.remove(level, runtime);
                FabroliaConfig.enableRegionThreading = previousThreading;
                set(RegionScheduler.class, null, "active", previousActive);
                set(RegionScheduler.class, null, "server", previousServer);
                set(RegionScheduler.class, null, "pool", previousPool);
            }
        }
    }

    static final class TestLevel extends ServerLevel {
        MinecraftServer server;
        /** Instead of an entity's tick; one that does nothing is a mod that keeps every entity from ticking. */
        java.util.function.Consumer<Entity> entityBody;
        ServerChunkCache chunkSource;
        java.util.function.Function<BlockPos, BlockState> blockState;
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public MinecraftServer getServer() { return server; }
        @Override public ServerChunkCache getChunkSource() {
            return chunkSource == null ? super.getChunkSource() : chunkSource;
        }
        @Override public BlockState getBlockState(BlockPos pos) {
            return blockState == null ? super.getBlockState(pos) : blockState.apply(pos);
        }
        @Override public <T extends Entity> void guardEntityTick(java.util.function.Consumer<T> tick, T entity) {
            if (entityBody == null) super.guardEntityTick(tick, entity);
            else entityBody.accept(entity);
        }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }

    static final class TestPlayer extends ServerPlayer
            implements AsyncIslandPlayerAccess, PlayerTickPhaseStamp, ParallelProcessor.TickGuard, PlayerRemoteState.Access {
        PlayerRemoteState.MenuAnchor anchor;
        @Override public PlayerRemoteState.MenuAnchor fabrolia$menuAnchor() { return anchor; }
        AsyncIslandPlayerTicks.PlayerState state;
        private EntityTickLease lease;
        ServerLevel localLevel;
        String name;
        long lifecycle;
        private TestPlayer() { super(null, null, null, null); }
        @Override public ServerLevel level() { return localLevel; }
        @Override public String getScoreboardName() { return name; }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public long fabrolia$playerLifecycleEpoch() { return lifecycle; }
        @Override public void fabrolia$bumpPlayerLifecycleEpoch() { lifecycle++; }
        @Override public EntityTickLease fabrolia$tickLease() {
            return lease == null ? lease = new EntityTickLease() : lease;
        }
        @Override public byte fabrolia$getSyncCache() { return 0; }
        @Override public void fabrolia$setSyncCache(byte v) { }
    }

    private static final class OpenPacketProcessor extends PacketProcessor implements PacketProcessorAccessor {
        private OpenPacketProcessor() { super(null); }
        @Override public boolean fabrolia$isClosed() { return false; }
    }

    static final class TestListener extends ServerGamePacketListenerImpl
            implements AsyncIslandListenerAccess, ServerCommonPacketListenerAccessor {
        AsyncIslandPlayerTicks.PlayerState state;
        MinecraftServer boundServer;
        java.util.function.Consumer<Packet<?>> onSend;
        private TestListener() { super(null, null, null, null); }
        @Override public void send(Packet<?> packet) {
            if (onSend != null) onSend.accept(packet);
            else super.send(packet);
        }
        @Override public MinecraftServer fabrolia$getServer() { return boundServer; }
        @Override public Connection fabrolia$getConnection() { return null; }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public boolean fabrolia$bindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState candidate) {
            if (state != null) return state == candidate;
            state = candidate;
            return true;
        }
        @Override public boolean fabrolia$unbindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState expected) {
            if (state != expected) return false;
            state = null;
            return true;
        }
    }
}

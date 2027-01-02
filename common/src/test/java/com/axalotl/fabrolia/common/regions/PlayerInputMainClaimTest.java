package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.network.PacketProcessorAccessor;
import com.axalotl.fabrolia.common.mixin.network.ServerCommonPacketListenerAccessor;
import com.axalotl.fabrolia.common.mixin.server.PlayerInteractionOwnerMixin;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.objectweb.asm.Handle;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@code ServerboundPlayerInputPacket} on Main holds the player/vehicle's
 * island claim (both in {@code AsyncIslandPlayerTicks.drainMainIngress} and via
 * {@code PlayerInteractionOwnerMixin} when A5 player ticks are disabled).
 */
@Isolated
@Timeout(15)
final class PlayerInputMainClaimTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void mountedPlayerInputHoldsIslandClaimAndSharesClaimWithVehicleMoves() throws Exception {
        try (Fixture f = new Fixture()) {
            List<Boolean> held = new ArrayList<>();
            f.listener.onMoveVehicle = () -> held.add(IslandCommands.mainHolds(f.island));
            f.listener.onPlayerInput = () -> held.add(IslandCommands.mainHolds(f.island));

            var move = new ServerboundMoveVehiclePacket(null, true);
            var input = new ServerboundPlayerInputPacket(Input.EMPTY);
            synchronized (f.player.state) {
                f.player.state.listenerGate = f.listener;
                f.player.state.mainIngress.add(new AsyncIslandPlayerTicks.InboundPacket(move, f.listener));
                f.player.state.mainIngress.add(new AsyncIslandPlayerTicks.InboundPacket(input, f.listener));
                f.player.state.mainIngress.add(new AsyncIslandPlayerTicks.InboundPacket(move, f.listener));
                f.player.state.mainIngressScheduled = true;
            }
            long claimsBefore = IslandCommands.MAIN_CLAIMS.sum();

            f.drainMainIngress();

            assertEquals(List.of(true, true, true), held,
                    "handlePlayerInput must hold the vehicle/player's island claim on Main");
            assertEquals(1L, IslandCommands.MAIN_CLAIMS.sum() - claimsBefore,
                    "ServerboundPlayerInputPacket must keep the active venue claim across adjacent vehicle moves");
            assertFalse(IslandCommands.mainHolds(f.island));
            assertFalse(f.island.unitClaim.get());
        }
    }

    @Test
    void standaloneMountedPlayerInputClaimsVehicleIsland() throws Exception {
        try (Fixture f = new Fixture()) {
            List<Boolean> held = new ArrayList<>();
            f.listener.onPlayerInput = () -> held.add(IslandCommands.mainHolds(f.island));

            var input = new ServerboundPlayerInputPacket(Input.EMPTY);
            synchronized (f.player.state) {
                f.player.state.listenerGate = f.listener;
                f.player.state.mainIngress.add(new AsyncIslandPlayerTicks.InboundPacket(input, f.listener));
                f.player.state.mainIngressScheduled = true;
            }

            f.drainMainIngress();

            assertEquals(List.of(true), held,
                    "standalone ServerboundPlayerInputPacket on Main must claim the vehicle's island");
            assertFalse(IslandCommands.mainHolds(f.island));
        }
    }

    @Test
    void playerInteractionOwnerMixinWrapsHandlePlayerInputWithVehicleOwner() throws Exception {
        ClassNode owner = TestAsm.readClass(PlayerInteractionOwnerMixin.class);
        MethodNode wrap = null;
        for (MethodNode method : owner.methods) {
            var annotations = new ArrayList<org.objectweb.asm.tree.AnnotationNode>();
            if (method.visibleAnnotations != null) annotations.addAll(method.visibleAnnotations);
            if (method.invisibleAnnotations != null) annotations.addAll(method.invisibleAnnotations);
            for (var ann : annotations) {
                if (ann.desc.endsWith("/WrapMethod;")
                        && ((List<?>) ann.values.get(1)).contains("handlePlayerInput")) {
                    wrap = method;
                }
            }
        }
        assertNotNull(wrap, "PlayerInteractionOwnerMixin must wrap handlePlayerInput for direct Main handling");
        boolean usesVehicleOwner = false;
        for (AbstractInsnNode insn : wrap.instructions) {
            if (insn instanceof InvokeDynamicInsnNode indy) {
                for (Object arg : indy.bsmArgs) {
                    usesVehicleOwner |= arg instanceof Handle h && h.getName().equals("withVehicleOwner");
                }
            }
        }
        assertTrue(usesVehicleOwner, "handlePlayerInput wrapper must claim the root vehicle/player island");
    }

    private static final class ProbeLevel extends ServerLevel {
        MinecraftServer server;
        private ProbeLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public MinecraftServer getServer() { return server; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }

    private static final class ProbePlayer extends ServerPlayer implements AsyncIslandPlayerAccess {
        AsyncIslandPlayerTicks.PlayerState state;
        ServerLevel localLevel;
        private ProbePlayer() { super(null, null, null, null); }
        @Override public ServerLevel level() { return localLevel; }
        @Override public ChunkPos chunkPosition() { return ChunkPos.ZERO; }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
    }

    private static final class ProbeListener extends ServerGamePacketListenerImpl
            implements AsyncIslandListenerAccess, ServerCommonPacketListenerAccessor {
        AsyncIslandPlayerTicks.PlayerState state;
        MinecraftServer testServer;
        Runnable onMoveVehicle = () -> {};
        Runnable onPlayerInput = () -> {};

        private ProbeListener() { super(null, null, null, null); }
        @Override public boolean shouldHandleMessage(Packet<?> packet) { return true; }
        @Override public void handleMoveVehicle(ServerboundMoveVehiclePacket packet) { onMoveVehicle.run(); }
        @Override public void handlePlayerInput(ServerboundPlayerInputPacket packet) { onPlayerInput.run(); }
        @Override public MinecraftServer fabrolia$getServer() { return testServer; }
        @Override public Connection fabrolia$getConnection() { return null; }
        @Override public AsyncIslandPlayerTicks.PlayerState fabrolia$asyncIslandPlayerState() { return state; }
        @Override public boolean fabrolia$bindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState c) {
            state = c;
            return true;
        }
        @Override public boolean fabrolia$unbindAsyncIslandPlayerState(AsyncIslandPlayerTicks.PlayerState e) {
            state = null;
            return true;
        }
    }

    private static final class OpenPacketProcessor extends PacketProcessor implements PacketProcessorAccessor {
        OpenPacketProcessor() { super(Thread.currentThread()); }
        @Override public boolean fabrolia$isClosed() { return false; }
    }

    private static final class Fixture implements AutoCloseable {
        final Object oldPool = get(RegionScheduler.class, null, "pool");
        final Object oldActive = get(RegionScheduler.class, null, "active");
        final Object oldFailure = get(RegionScheduler.class, null, "orphanFatalFailure");
        final Object oldSchedulerServer = get(RegionScheduler.class, null, "server");
        final Object oldServer = get(ParallelProcessor.class, null, "server");
        final Object oldEnabled = get(RegionalPlayerEntityTicksV2.class, null, "enabled");
        final boolean oldThreading = FabroliaConfig.enableRegionThreading;
        final ProbeLevel level;
        final RegionizedServer runtime;
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(1L, 0L);
        final Map<ServerLevel, RegionizedServer> levels;
        final ProbePlayer player;
        final ProbeListener listener;
        final Boat boat;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            assertNull(oldPool);
            MinecraftServer server = (MinecraftServer) unsafe().allocateInstance(TestDedicatedServer.class);
            set(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            set(MinecraftServer.class, server, "levels", Map.of());
            set(MinecraftServer.class, server, "packetProcessor", new OpenPacketProcessor());
            set(ParallelProcessor.class, null, "server", server);
            set(RegionScheduler.class, null, "server", server);
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", true);
            FabroliaConfig.enableRegionThreading = true;

            level = (ProbeLevel) unsafe().allocateInstance(ProbeLevel.class);
            level.server = server;
            set(ServerLevel.class, level, "server", server);
            runtime = new RegionizedServer(level, new RegionGrid(2));
            runtime.asyncActive = true;
            island.level = level;
            var domains = new Long2ObjectOpenHashMap<EpochDomain>();
            domains.put(0L, island.domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", domains);

            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, null, "PER_LEVEL");
            levels.put(level, runtime);
            RegionWorkerPool pool = new RegionWorkerPool(1);
            set(RegionWorkerPool.class, pool, "running", true);
            set(RegionWorkerPool.class, pool, "accepting", true);
            set(RegionScheduler.class, null, "pool", pool);
            set(RegionScheduler.class, null, "active", true);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);

            boat = (Boat) unsafe().allocateInstance(Boat.class);
            set(Entity.class, boat, "level", level);
            set(Entity.class, boat, "chunkPosition", ChunkPos.ZERO);

            player = (ProbePlayer) unsafe().allocateInstance(ProbePlayer.class);
            player.localLevel = level;
            player.state = new AsyncIslandPlayerTicks.PlayerState();
            set(Entity.class, player, "level", level);
            set(Entity.class, player, "chunkPosition", ChunkPos.ZERO);
            set(Entity.class, player, "vehicle", boat);
            set(Entity.class, player, "passengers", ImmutableList.of());
            set(Entity.class, boat, "passengers", ImmutableList.of(player));

            listener = (ProbeListener) unsafe().allocateInstance(ProbeListener.class);
            listener.state = player.state;
            listener.testServer = server;
            listener.player = player;
            player.connection = listener;
            assertEquals(IslandPlayerTurnSession.Phase.MAIN, player.state.session.view().phase());
        }

        void drainMainIngress() throws Exception {
            var drain = AsyncIslandPlayerTicks.class.getDeclaredMethod("drainMainIngress",
                    AsyncIslandPlayerTicks.PlayerState.class, ServerGamePacketListenerImpl.class);
            drain.setAccessible(true);
            drain.invoke(null, player.state, listener);
        }

        @Override
        public void close() throws Exception {
            island.clearClaim();
            island.unitClaim.set(false);
            levels.remove(level, runtime);
            FabroliaConfig.enableRegionThreading = oldThreading;
            set(RegionalPlayerEntityTicksV2.class, null, "enabled", oldEnabled);
            set(RegionScheduler.class, null, "pool", oldPool);
            set(RegionScheduler.class, null, "active", oldActive);
            set(RegionScheduler.class, null, "orphanFatalFailure", oldFailure);
            set(RegionScheduler.class, null, "server", oldSchedulerServer);
            set(ParallelProcessor.class, null, "server", oldServer);
        }
    }
}

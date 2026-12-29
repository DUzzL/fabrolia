package com.axalotl.fabrolia.neoforge.platform;

import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import com.axalotl.fabrolia.common.platform.PearlLanding;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.EventBus;
import net.neoforged.bus.ListenerList;
import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.event.entity.EntityTeleportEvent;
import net.neoforged.neoforge.event.entity.living.MobSpawnEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

public class NeoForgeMinecraftPlatform implements MinecraftPlatform {
    /** NeoForge fires EntityTeleportEvent.EnderPearl at the pearl's hit position (patched onHit). */
    @Override
    public PearlLanding onEnderPearlLand(ServerPlayer player, ThrownEnderpearl pearl, Vec3 hitPosition,
                                         HitResult hitResult, Vec3 previousPosition) {
        EntityTeleportEvent.EnderPearl event = EventHooks.onEnderPearlLand(
                player, hitPosition.x, hitPosition.y, hitPosition.z, pearl, 5.0F, hitResult);
        return new PearlLanding(event.isCanceled(), event.getTarget(), event.getAttackDamage(), true);
    }

    /** NeoForge's sendChunk bundles the chunk's aux light data with the chunk packet. */
    @Override
    public Packet<?> chunkPacket(LevelChunk chunk, ClientboundLevelChunkWithLightPacket packet) {
        return chunk.getAuxLightManager(chunk.getPos()).sendLightDataTo(packet);
    }

    private static final @Nullable MethodHandle LISTENERS = listeners();

    private static @Nullable MethodHandle listeners() {
        try {
            Method method = EventBus.class.getDeclaredMethod("getListenerList", Class.class);
            method.setAccessible(true);
            return MethodHandles.lookup().unreflect(method);
        } catch (ReflectiveOperationException | RuntimeException unknownBus) {
            return null;
        }
    }

    private static boolean listened(Class<? extends Event> event) {
        try {
            return ((ListenerList) LISTENERS.invoke((EventBus) NeoForge.EVENT_BUS, event)).getListeners().length != 0;
        } catch (Throwable unknownBus) {
            return true;
        }
    }

    @Override
    public boolean hooksSpawnAttempts() {
        boolean listened = listened(MobSpawnEvent.SpawnPlacementCheck.class) || listened(LevelEvent.PotentialSpawns.class);
        com.axalotl.fabrolia.common.config.OptimizationStatuses.spawnListeners(listened);
        return listened;
    }

    /** ChunkWatchEvent.Sent (attachment first sync, mods), fired by NeoForge's sendChunk. */
    @Override
    public boolean firesChunkSent() {
        return true;
    }
}

package com.axalotl.fabrolia.neoforge.platform;

import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import com.axalotl.fabrolia.common.platform.PearlLanding;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.event.entity.EntityTeleportEvent;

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
    public net.minecraft.network.protocol.Packet<?> chunkPacket(
            net.minecraft.world.level.chunk.LevelChunk chunk,
            net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket packet) {
        return chunk.getAuxLightManager(chunk.getPos()).sendLightDataTo(packet);
    }

    @Override
    public boolean firesChunkSent() {
        return true;
    }

    /** ChunkWatchEvent.Sent (attachment first sync, mods), as NeoForge's sendChunk fires it. */
    @Override
    public void chunkSent(ServerPlayer player, net.minecraft.world.level.chunk.LevelChunk chunk,
                          net.minecraft.server.level.ServerLevel level) {
        EventHooks.fireChunkSent(player, chunk, level);
    }
}

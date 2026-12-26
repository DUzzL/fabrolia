package com.axalotl.fabrolia.common.platform;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.function.Predicate;

public interface MinecraftPlatform {
    /** Command node requirement for {@code node} or vanilla op {@code level}. */
    default Predicate<CommandSourceStack> commandRequirement(String node, int level) {
        return Commands.hasPermission(new PermissionCheck.Require(
                new Permission.HasCommandLevel(PermissionLevel.byId(level))));
    }

    /** Loader's ender-pearl landing decision when deferred to Main. */
    default PearlLanding onEnderPearlLand(ServerPlayer player, ThrownEnderpearl pearl, Vec3 hitPosition,
                                          HitResult hitResult, Vec3 previousPosition) {
        return PearlLanding.vanilla(previousPosition);
    }

    /** Chunk packet transmitted by {@code PlayerChunkSender#sendChunk} (NeoForge bundles aux light). */
    default Packet<?> chunkPacket(LevelChunk chunk, ClientboundLevelChunkWithLightPacket packet) {
        return packet;
    }

    /**
     * Whether the loader fires post-send work in {@code PlayerChunkSender#sendChunk} (e.g. NeoForge {@code
     * ChunkWatchEvent.Sent}).
     */
    default boolean firesChunkSent() {
        return false;
    }

    /** Whether a mod listens to an event that the loader fires inside natural spawn attempts. */
    default boolean hooksSpawnAttempts() {
        return false;
    }
}

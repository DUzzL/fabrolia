package com.axalotl.fabrolia.common.platform;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.function.Predicate;

public interface MinecraftPlatform {
    boolean hasPermission(CommandSourceStack source, String node, int level);

    /**
     * The requirement of a command node that needs {@code node} or {@code level}. Since 26.4
     * vanilla accepts only a {@code PermissionProviderCheck} as a node requirement (checked when
     * {@code Commands} converts its tree), or a check type its loader's mixins accept. The default
     * is the vanilla level; a loader with a permission API in its command tree overrides it.
     */
    default Predicate<CommandSourceStack> commandRequirement(String node, int level) {
        return Commands.hasPermission(new PermissionCheck.Require(
                new Permission.HasCommandLevel(PermissionLevel.byId(level))));
    }

    /**
     * The loader's landing decision for a pearl whose owner teleport Fabrolia
     * runs later on Main. {@code hitPosition} is the pearl's position when it hit,
     * {@code previousPosition} vanilla's teleport target.
     */
    default PearlLanding onEnderPearlLand(ServerPlayer player, ThrownEnderpearl pearl, Vec3 hitPosition,
                                          HitResult hitResult, Vec3 previousPosition) {
        return PearlLanding.vanilla(previousPosition);
    }

    /** A non-null factory opts out of shared seals: even the block entity NBT can depend on the listener. */
    @FunctionalInterface
    interface RecipientChunkFactory {
        ClientboundLevelChunkWithLightPacket create(ServerGamePacketListenerImpl listener, LevelChunk chunk,
                                                   ServerLevel level);
    }

    default RecipientChunkFactory recipientChunkFactory() {
        return null;
    }

    /** Loader callbacks bypassed when the player has already rebound to another listener. */
    default void removedPairing(Entity entity, ServerGamePacketListenerImpl listener) {
    }

    /**
     * The packet a player's chunk send transmits. NeoForge's patched
     * {@code PlayerChunkSender#sendChunk} bundles the chunk's aux light data with it.
     * Built where the packet is sealed, under the chunk owner.
     */
    default net.minecraft.network.protocol.Packet<?> chunkPacket(LevelChunk chunk,
                                                               ClientboundLevelChunkWithLightPacket packet) {
        return packet;
    }

    /** Whether {@link #chunkSent} does anything. */
    default boolean firesChunkSent() {
        return false;
    }

    /** Main under the owner claim, after the chunk reached the connection. */
    default void chunkSent(ServerPlayer player, LevelChunk chunk, ServerLevel level,
                           ClientboundLevelChunkWithLightPacket original) {
    }
}

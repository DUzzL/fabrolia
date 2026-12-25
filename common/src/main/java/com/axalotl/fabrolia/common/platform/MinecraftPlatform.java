package com.axalotl.fabrolia.common.platform;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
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

    /**
     * The packet a player's chunk send transmits. NeoForge's patched
     * {@code PlayerChunkSender#sendChunk} bundles the chunk's aux light data with it.
     * Built where the packet is sealed, under the chunk owner.
     */
    default net.minecraft.network.protocol.Packet<?> chunkPacket(
            net.minecraft.world.level.chunk.LevelChunk chunk,
            net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket packet) {
        return packet;
    }

    /** Extra unframed payload bytes in the already-built loader packet. Do not query live chunk state. */
    default long chunkPacketExtraPayloadBytes(net.minecraft.network.protocol.Packet<?> packet) {
        return 0;
    }

    /**
     * Whether a loader event listener would hear an entity entering a section. Such listeners must
     * not run on several crowd body threads at once.
     */
    default boolean hasSectionListeners() {
        return false;
    }

    /** The same for a vanilla game event such as a step. */
    default boolean hasGameEventListeners() {
        return false;
    }

    /** Whether {@link #chunkSent} has anything to do now; asked once per completed batch. */
    default boolean firesChunkSent() {
        return false;
    }

    /**
     * The loader's work after a chunk reached the connection: NeoForge's
     * {@code EventHooks.fireChunkSent}, Fabric API's initial attachment sync.
     * Runs on Main under the chunk owner.
     */
    default void chunkSent(ServerPlayer player, net.minecraft.world.level.chunk.LevelChunk chunk,
                           net.minecraft.server.level.ServerLevel level) {
    }
}

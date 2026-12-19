package com.axalotl.fabrolia.fabric.platform;

import com.axalotl.fabrolia.common.FabroliaCommon;
import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.function.Predicate;

public class FabricMinecraftPlatform implements MinecraftPlatform {

    @Override
    public RecipientChunkFactory recipientChunkFactory() {
        return PolymerTracking.CORE ? FabricMinecraftPlatform::createChunkPacket : null;
    }

    private static ClientboundLevelChunkWithLightPacket createChunkPacket(ServerGamePacketListenerImpl listener,
                                                                         LevelChunk chunk, ServerLevel level) {
        return PacketContext.supplyWithContext((PacketContextProvider) listener,
                () -> new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null));
    }

    @Override
    public Packet<?> chunkPacket(LevelChunk chunk, ClientboundLevelChunkWithLightPacket packet) {
        if (!PolymerTracking.CORE) return packet;
        // Polymer retains the live LevelChunk on the world constructor for sendExtra.
        // Only the four immutable payload fields may travel through the EventLoop.
        return new ClientboundLevelChunkWithLightPacket(packet.x(), packet.z(), packet.chunkData(), packet.lightData());
    }

    @Override
    public boolean firesChunkSent() {
        return PolymerTracking.CORE || PolymerTracking.VIRTUAL;
    }

    @Override
    public void chunkSent(ServerPlayer player, LevelChunk chunk, ServerLevel level,
                          ClientboundLevelChunkWithLightPacket original) {
        PolymerTracking.sent(player.connection, original, chunk);
    }

    @Override
    public void removedPairing(Entity entity, ServerGamePacketListenerImpl listener) {
        PolymerTracking.removed(listener, entity);
    }

    @Override
    public boolean hasPermission(CommandSourceStack source, String node, int level) {
        String permission = String.format("%s.%s", FabroliaCommon.MODID, node);
        return Permissions.check(source, permission, PermissionLevel.byId(level));
    }

    /**
     * Fabric API's permission check: a permission mod answering {@code fabrolia:<node>} through
     * Fabric's permission events, otherwise the vanilla level. Fabric's mixins accept it as a node
     * requirement and evaluate it in command, parse and suggestion contexts.
     */
    @Override
    public Predicate<CommandSourceStack> commandRequirement(String node, int level) {
        return PermissionPredicates.require(
                Identifier.fromNamespaceAndPath(FabroliaCommon.MODID, node), PermissionLevel.byId(level));
    }
}
package com.axalotl.fabrolia.neoforge.platform;

import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import com.axalotl.fabrolia.common.platform.PearlLanding;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.EventBus;
import net.neoforged.bus.ListenerList;
import net.neoforged.bus.api.Event;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.event.VanillaGameEvent;
import net.neoforged.neoforge.event.entity.EntityEvent;
import net.neoforged.neoforge.event.entity.EntityTeleportEvent;
import net.neoforged.neoforge.network.payload.AuxiliaryLightDataPayload;
import net.neoforged.neoforge.server.permission.PermissionAPI;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;

import java.util.List;

public class NeoForgeMinecraftPlatform implements MinecraftPlatform {
    // Identifiers are ASCII; network UTF-8 includes the colon and VarInt length.
    private static final int AUX_LIGHT_ID_LENGTH =
            AuxiliaryLightDataPayload.TYPE.id().getNamespace().length() + 1
                    + AuxiliaryLightDataPayload.TYPE.id().getPath().length();

    @Override
    public boolean hasPermission(CommandSourceStack source, String node, int level) {
        if (source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(level)))) {
            return true;
        }

        ServerPlayer player = source.getPlayer();
        PermissionNode<Boolean> permission = NeoForgePermissions.getPermissionNode(node);
        if (player == null || permission == null) {
            return false;
        }

        return PermissionAPI.getPermission(player, permission);
    }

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
    public long chunkPacketExtraPayloadBytes(Packet<?> packet) {
        if (!(packet instanceof BundlePacket<?> bundle)) return 0;

        var parts = bundle.subPackets();
        long bytes = 0;
        // The standard loader bundle uses List.of; no iterator on that path.
        if (parts instanceof List<?> list) {
            for (int i = 0, size = list.size(); i < size; i++) bytes += auxLightPayloadBytes(list.get(i));
        } else {
            for (var part : parts) bytes += auxLightPayloadBytes(part);
        }
        return bytes;
    }

    private static long auxLightPayloadBytes(Object packet) {
        if (packet instanceof ClientboundCustomPayloadPacket custom
                && custom.payload() instanceof AuxiliaryLightDataPayload light) {
            int entries = light.entries().size();
            return VarInt.getByteSize(AUX_LIGHT_ID_LENGTH) + AUX_LIGHT_ID_LENGTH
                    + Long.BYTES /* chunk position */ + VarInt.getByteSize(entries)
                    + (Long.BYTES + 1L) * entries; // packed BlockPos and light byte
        }
        return 0;
    }

    /** The bus's own lists, resolved once; they follow later registrations. Null if unreadable. */
    private static final class Listeners {
        static final ListenerList ENTERING_SECTION = resolve(EntityEvent.EnteringSection.class);
        static final ListenerList GAME_EVENT = resolve(VanillaGameEvent.class);

        private static ListenerList resolve(Class<? extends Event> event) {
            try {
                var lookup = EventBus.class.getDeclaredMethod("getListenerList", Class.class);
                lookup.setAccessible(true);
                return (ListenerList) lookup.invoke(NeoForge.EVENT_BUS, event);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
                return null;
            }
        }

        static boolean present(ListenerList listeners) {
            return listeners == null || listeners.getListeners().length != 0;
        }
    }

    @Override
    public boolean hasSectionListeners() {
        return Listeners.present(Listeners.ENTERING_SECTION);
    }

    @Override
    public boolean hasGameEventListeners() {
        return Listeners.present(Listeners.GAME_EVENT);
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

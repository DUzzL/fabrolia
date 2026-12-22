package com.axalotl.fabrolia.fabric.platform;

import com.axalotl.fabrolia.common.FabroliaCommon;
import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.fabricmc.fabric.impl.attachment.AttachmentRegistryImpl;
import net.fabricmc.fabric.impl.attachment.AttachmentTargetImpl;
import net.fabricmc.fabric.impl.attachment.sync.AttachmentChange;
import net.fabricmc.fabric.impl.attachment.sync.AttachmentSync;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

public class FabricMinecraftPlatform implements MinecraftPlatform {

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

    /** Only synced attachment types need the hook; without one no chunk has anything to send. */
    @Override
    public boolean firesChunkSent() {
        return !AttachmentRegistryImpl.getSyncableAttachments().isEmpty();
    }

    /**
     * The first sync of the chunk's and its block entities' attachments. Fabric API does this in
     * a wrapper around {@code sendChunk} inside {@code PlayerChunkSender#sendNextChunks}, which
     * Fabrolia's sender cancels. It has no public API, so this calls the same internals.
     */
    @Override
    public void chunkSent(ServerPlayer player, LevelChunk chunk, ServerLevel level) {
        List<AttachmentChange> changes = new ArrayList<>();
        ((AttachmentTargetImpl) chunk).fabric_computeInitialSyncChanges(player, changes::add);
        if (!changes.isEmpty()) {
            AttachmentSync.trySync(changes, player);
        }
    }
}
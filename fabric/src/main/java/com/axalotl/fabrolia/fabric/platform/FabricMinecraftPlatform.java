package com.axalotl.fabrolia.fabric.platform;

import com.axalotl.fabrolia.common.FabroliaCommon;
import com.axalotl.fabrolia.common.platform.MinecraftPlatform;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.Identifier;
import net.minecraft.server.permissions.PermissionLevel;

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
}
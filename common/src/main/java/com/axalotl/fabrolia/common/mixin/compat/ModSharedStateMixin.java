package com.axalotl.fabrolia.common.mixin.compat;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/**
 * Names the classes {@link com.axalotl.fabrolia.common.compat.ModSharedState} changes. The
 * mixin is empty: Mixin only asks for it ({@code SynchronisePlugin.shouldApplyMixin}: is
 * the mod there?) and hands over the finished class ({@code postApply}: change it). The
 * target list repeats the owners of that table, because an annotation needs constants;
 * {@code ModSharedStateTest} compares the two.
 */
@Pseudo
@Mixin(targets = {
        "alternate.current.wire.WireHandler",
        "carpet.helpers.HopperCounter",
        "carpet.helpers.OptimizedExplosion",
        "carpet.script.CarpetEventServer",
        "carpet.script.CarpetEventServer$CallbackList",
        "carpet.script.CarpetScriptHost",
        "carpet.script.api.Threading",
        "carpet.utils.CarpetProfiler",
        "com.natamus.collective.fabric.events.CollectiveFabricEvents",
        "com.serilum.collective.fabric.events.CollectiveFabricEvents",
        "com.serilum.collective_common_fabric.features.PlayerPlacedBlocksFeature",
        "com.serilum.collective_common_neoforge.features.PlayerPlacedBlocksFeature",
        "com.serilum.doubledoors_common_fabric.events.DoorEvent",
        "com.serilum.doubledoors_common_neoforge.events.DoorEvent",
        "com.serilum.treeharvester_common_fabric.events.TreeCutEvents",
        "com.serilum.treeharvester_common_neoforge.events.TreeCutEvents",
        "com.tom.storagemod.inventory.InventoryCableNetwork",
        "com.tom.storagemod.inventory.RemoteConnections",
        "com.tom.storagemod.inventory.RemoteConnections$Channel",
        "com.tom.storagemod.util.WorldStates",
        "eu.pb4.polymer.common.impl.entity.InternalEntityHelpers",
        "eu.pb4.polymer.virtualentity.api.ElementHolder",
        "fr.rakambda.fallingtree.fabric.common.FallingTreeCommonsImpl",
        "fr.rakambda.fallingtree.neoforge.common.FallingTreeCommonsImpl",
        "mcjty.incontrol.rules.support.RuleCache",
        "mcjty.incontrol.rules.support.RuleCache$CachePerWorld",
        "net.blay09.mods.waystones.core.WarpPortalManager",
        "net.fabricmc.fabric.api.entity.FakePlayer",
        "net.minecraft.server.MinecraftServer",
        "net.minecraft.server.level.ServerLevel",
        "net.minecraft.server.network.ServerGamePacketListenerImpl",
        "net.minecraft.world.level.Level",
        "net.minecraft.world.level.block.Block",
        "net.minecraft.world.level.block.RedstoneWireBlock",
        "net.minecraft.world.level.entity.PersistentEntitySectionManager",
        "net.neoforged.neoforge.common.util.FakePlayerFactory",
        "net.neoforged.neoforge.common.world.chunk.ForcedChunkManager$TicketTracker",
        "net.neoforged.neoforge.server.timings.TimeTracker",
        "noobanidus.mods.lootr.common.block.entity.BlockEntityTicker",
        "noobanidus.mods.lootr.common.data.DataStorage",
        "noobanidus.mods.lootr.common.data.Section",
        "snownee.snow.SnowAccumulation",
        "snownee.snow.WorldTickHandler",
        "top.theillusivec4.curios.common.CuriosCommonEvents"
}, remap = false)
public abstract class ModSharedStateMixin {
}

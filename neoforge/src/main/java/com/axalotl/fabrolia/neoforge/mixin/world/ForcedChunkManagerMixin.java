package com.axalotl.fabrolia.neoforge.mixin.world;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.neoforged.neoforge.common.world.chunk.ForcedChunkManager;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Map;

/**
 * The save of a level reads the chunks mods force-loaded from plain maps that an island
 * changes when a chunk loader is placed or removed. The changes hold the tracker's monitor
 * ({@code ModSharedState}); the read takes the same one.
 */
@Mixin(ForcedChunkManager.class)
public abstract class ForcedChunkManagerMixin {

    @WrapMethod(method = "gatherTicketsById(Lnet/neoforged/neoforge/common/world/chunk/"
            + "ForcedChunkManager$TicketTracker;ZZ)Ljava/util/Map;")
    private static Map<?, ?> fabrolia$gatherUnderTheTrackersMonitor(
            ForcedChunkManager.TicketTracker<?> tickets, boolean loaded, boolean deactivated,
            Operation<Map<?, ?>> original) {
        synchronized (tickets) {
            return original.call(tickets, loaded, deactivated);
        }
    }
}

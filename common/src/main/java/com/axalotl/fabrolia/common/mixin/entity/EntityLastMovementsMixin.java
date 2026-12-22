package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * An item at rest repeats the block effects of its last movement in three ticks out of four, also
 * after a teleport: vanilla remembers the movement, and a teleport does not clear it. A warp plate
 * that sends an item to another island was run again by the island the item arrived on, and that
 * plate's write stopped the server.
 *
 * <p>Only the owner of those blocks may run their effects, and the item is gone from its island. So
 * the movement is forgotten when it lies on another island than the item. Vanilla repeats it for up
 * to three ticks, until the item moves by itself; on the same island that is unchanged.
 */
@Mixin(Entity.class)
public abstract class EntityLastMovementsMixin {

    @Shadow
    @Final
    private List<?> finalMovementsThisTick;

    @Inject(method = "applyEffectsFromBlocksForLastMovements()V", at = @At("HEAD"), require = 1)
    private void fabrolia$forgetMovementOnAnotherIsland(CallbackInfo ci) {
        if (finalMovementsThisTick.isEmpty()) return;
        Entity self = (Entity) (Object) this;
        long here = self.chunkPosition().pack();
        long start = fabrolia$chunkOf(((EntityMovementAccessor) finalMovementsThisTick.getFirst()).fabrolia$from());
        long end = fabrolia$chunkOf(((EntityMovementAccessor) finalMovementsThisTick.getLast()).fabrolia$to());
        if (start == here && end == here || !(self.level() instanceof ServerLevel level)) return;
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive) return;
        IslandRegistry.PIsland owner = rs.islandOwnerOfChunk(here);
        if (rs.islandOwnerOfChunk(start) != owner || rs.islandOwnerOfChunk(end) != owner) {
            finalMovementsThisTick.clear();
        }
    }

    @Unique
    private static long fabrolia$chunkOf(Vec3 position) {
        return ChunkPos.pack(SectionPos.blockToSectionCoord(position.x), SectionPos.blockToSectionCoord(position.z));
    }
}

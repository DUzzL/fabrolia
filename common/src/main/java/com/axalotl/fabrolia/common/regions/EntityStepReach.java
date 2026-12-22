package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.block.entity.TheEndPortalBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Map;

/**
 * Whole-tick admission for an entity that reaches a foreign place within its next tick. The
 * other checks before an entity's tick only know where it is now. A projectile moves, goes
 * through a portal and hits in one vanilla tick: an ender pearl thrown into a new End gateway
 * builds the exit gateway 1000 blocks away in the tick in which it touches the portal. And a
 * strong push (TNT) moves anything over several islands at once, where it breaks or presses
 * the blocks it hits. Such a tick runs on Main under the global fence.
 */
final class EntityStepReach {

    /** A slower entity stays in the cells its island owns around its own ones. */
    private static final double SLOW = 16.0;

    private EntityStepReach() {
    }

    static boolean needsFence(RegionizedServer runtime, Region region, Entity entity) {
        if (region.domain == null || region.domain.owner == null) return false;
        Vec3 step = entity.getDeltaMovement();
        // Negated, so that a NaN is routed too.
        if (!(Math.abs(step.x) < SLOW && Math.abs(step.z) < SLOW)
                && !TntExplosionFootprint.ownsFootprint(runtime, region.domain.owner,
                entity.getX(), entity.getZ(), step.x, step.z, 0.0F)) {
            return true;
        }
        return usesPortalInTheTickItTouchesIt(entity) && meetsEndPortal(runtime.level, entity, step);
    }

    /** Everything else touches a portal at the end of its tick and uses it at the start of the next one. */
    private static boolean usesPortalInTheTickItTouchesIt(Entity entity) {
        return entity instanceof Projectile || entity instanceof FallingBlockEntity;
    }

    /**
     * The same cases as for an entity that already stands in the portal: a gateway, the exit
     * portal of the End, and any End portal that a spectator's camera would follow through.
     */
    private static boolean meetsEndPortal(ServerLevel level, Entity entity, Vec3 step) {
        AABB path = entity.getBoundingBox().expandTowards(step).inflate(1.0);
        int minX = Mth.floor(path.minX), maxX = Mth.floor(path.maxX);
        int minY = Mth.floor(path.minY), maxY = Mth.floor(path.maxY);
        int minZ = Mth.floor(path.minZ), maxZ = Mth.floor(path.maxZ);
        for (int chunkX = minX >> 4; chunkX <= maxX >> 4; chunkX++) {
            for (int chunkZ = minZ >> 4; chunkZ <= maxZ >> 4; chunkZ++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                if (chunk == null) continue;
                Map<BlockPos, BlockEntity> blockEntities = chunk.getBlockEntities();
                if (blockEntities.isEmpty()) continue;
                for (BlockEntity blockEntity : blockEntities.values()) {
                    if (!(blockEntity instanceof TheEndPortalBlockEntity)) continue;
                    BlockPos pos = blockEntity.getBlockPos();
                    if (pos.getX() >= minX && pos.getX() <= maxX && pos.getY() >= minY && pos.getY() <= maxY
                            && pos.getZ() >= minZ && pos.getZ() <= maxZ
                            && (blockEntity instanceof TheEndGatewayBlockEntity
                            || level.dimension() == Level.END
                            || NetherPortalPlayerAccess.isPublishedCameraTarget(entity))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}

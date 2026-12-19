package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.regions.CollisionShell;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Cursor3D;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(Cursor3D.class)
public abstract class CollisionCursorMixin implements CollisionShell.Cursor {
    @Shadow @Final private int originX;
    @Shadow @Final private int originY;
    @Shadow @Final private int originZ;
    @Shadow @Final private int width;
    @Shadow @Final private int height;
    @Shadow @Final private int depth;
    @Shadow private int index;
    @Shadow private int x;
    @Shadow private int y;
    @Shadow private int z;

    @Override
    public void fabrolia$skipShell(LevelChunk chunk, BlockPos last) {
        if (index != 2 && x != width - 2) return;
        if (width < 3 || height < 3 || depth < 3 || height > 16
                || width > 16 - (originX & 15) || depth > 16 - (originZ & 15)) return;
        int next = CollisionShell.nextIndex(index, x, y, z, width, height, depth);
        if (next == index || (originX >> 4) != chunk.getPos().x() || (originZ >> 4) != chunk.getPos().z()
                || (last.getX() >> 4) != (originX >> 4) || (last.getZ() >> 4) != (originZ >> 4)) return;
        if (CollisionShell.canSkip(chunk, last, originY, originY + height - 1)) index = next;
    }
}

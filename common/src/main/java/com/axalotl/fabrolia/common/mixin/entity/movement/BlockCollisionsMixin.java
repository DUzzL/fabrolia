package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.regions.CollisionShell;
import com.axalotl.fabrolia.common.utils.IslandReadGuards;
import com.llamalad7.mixinextras.injector.ModifyReceiver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Cursor3D;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(BlockCollisions.class)
public abstract class BlockCollisionsMixin {
    @Shadow @Final private BlockPos.MutableBlockPos pos;
    @Shadow @Final private CollisionGetter collisionGetter;
    @Shadow @Final private boolean onlySuffocatingBlocks;
    @Shadow private BlockGetter cachedBlockGetter;

    // The first getChunk stays in the original loop. Never load a neighbour to prove a skip.
    @ModifyReceiver(method = "computeNext", at = @At(value = "INVOKE", target = "Lnet/minecraft/core/Cursor3D;advance()Z"),
            require = 0, expect = 0)
    private Cursor3D fabrolia$advanceCollisionCursor(Cursor3D cursor) {
        if (!onlySuffocatingBlocks && cachedBlockGetter instanceof LevelChunk chunk
                && cursor.getClass() == Cursor3D.class && cursor instanceof CollisionShell.Cursor shell
                && chunk.getClass() == LevelChunk.class && IslandReadGuards.nativeCollisionReads()
                && chunk.getLevel() == collisionGetter) {
            shell.fabrolia$skipShell(chunk, pos);
        }
        return cursor;
    }
}

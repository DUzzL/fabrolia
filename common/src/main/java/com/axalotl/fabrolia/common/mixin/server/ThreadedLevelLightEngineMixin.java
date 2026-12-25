package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.compat.ScalableLuxTickets;
import com.axalotl.fabrolia.common.regions.OwedLight;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ChunkTaskPriorityQueue;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.IntSupplier;

@Mixin(ThreadedLevelLightEngine.class)
public abstract class ThreadedLevelLightEngineMixin extends LevelLightEngine implements OwedLight.Starter {

    @Shadow
    @Final
    private ChunkTaskDispatcher taskDispatcher;

    private ThreadedLevelLightEngineMixin() {
        super(null, false, false);
    }

    @Shadow
    public abstract void tryScheduleUpdate();

    @Shadow
    private void addTask(int chunkX, int chunkZ, IntSupplier level, ThreadedLevelLightEngine.TaskType type, Runnable task) {
        throw new AssertionError();
    }

    /**
     * Vanilla's own engine gets the changes of a chunk in one task. Vanilla queues one for each change and works in
     * batches of 1000: a section that is empty now would lose its light with one batch, and the lamps that were in it
     * come with a later one. Their light stays around it. The queue keeps the order of the tasks of one chunk only.
     */
    @Override
    public void fabrolia$hear(long chunkKey, OwedLight.Changes changes) {
        if (((Object) this).getClass() == ThreadedLevelLightEngine.class) {
            addTask(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey), () -> 0,
                    ThreadedLevelLightEngine.TaskType.PRE_UPDATE,
                    () -> changes.tell(super::updateSectionStatus, super::checkBlock));
        } else {
            changes.tell(this::updateSectionStatus, this::checkBlock);
        }
    }

    @Override
    public boolean fabrolia$hearsEverywhere() {
        return ((Object) this).getClass() == ThreadedLevelLightEngine.class || ScalableLuxTickets.ON_ANY_THREAD;
    }

    /** The dispatcher passes on the chunks with the most urgent level first, so this one goes behind all others. */
    @Override
    public void fabrolia$startBehindQueue(long chunkKey) {
        taskDispatcher.submit(this::tryScheduleUpdate, chunkKey, () -> ChunkTaskPriorityQueue.PRIORITY_LEVEL_COUNT - 1);
    }

    /** If the engine heard of a filled section only after it forgot the chunk, it would keep light for it for good. */
    @Inject(method = "updateChunkStatus", at = @At("HEAD"))
    private void fabrolia$tellOfTheChunkFirst(ChunkPos pos, CallbackInfo ci) {
        OwedLight.tellOfChunk(levelHeightAccessor, pos.pack());
    }
}

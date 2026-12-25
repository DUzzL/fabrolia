package com.axalotl.fabrolia.common.mixin.timer;

import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Timer clock fix: when a parrot sat down on the shoulder ({@code TimerClocks}). */
@Mixin(ServerPlayer.class)
public interface ServerPlayerTimerAccessor {
    @Accessor("timeEntitySatOnShoulder")
    long fabrolia$timeEntitySatOnShoulder();

    @Accessor("timeEntitySatOnShoulder")
    void fabrolia$setTimeEntitySatOnShoulder(long value);
}

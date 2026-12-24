package com.axalotl.fabrolia.common.utils;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;

import java.util.Set;

/**
 * One brain's own copy of a behaviour that vanilla shares between the brains of all mobs of a kind.
 *
 * <p>A one-shot behaviour runs from the moment its brain starts it until the same brain stops it a few lines later,
 * and a brain passes over a behaviour that already runs. A shared one shows that short moment to a mob on another
 * thread too, which then leaves its own turn out. Between two brain ticks the behaviour never runs, so a mob cannot
 * tell its own copy from the shared one.
 */
public final class OwnOneShot<E extends LivingEntity> extends OneShot<E> {

    private final OneShot<E> shared;

    public OwnOneShot(OneShot<E> shared) {
        this.shared = shared;
    }

    @Override
    public boolean trigger(ServerLevel level, E body, long timestamp) {
        return shared.trigger(level, body, timestamp);
    }

    @Override
    public Set<MemoryModuleType<?>> getRequiredMemories() {
        return shared.getRequiredMemories();
    }

    @Override
    public String debugString() {
        return shared.debugString();
    }

    @Override
    public String toString() {
        return shared.toString();
    }
}

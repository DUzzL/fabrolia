package com.axalotl.fabrolia.fabric.spawn;

import com.axalotl.fabrolia.common.parallelised.utils.AreaCaps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;

/** A synchronous pack can nest via a mod callback. Only a candidate that
 * actually went through the SpawnState predicate participates in quotas. */
public final class SpawnAttempt implements AutoCloseable {
    private static final ThreadLocal<SpawnAttempt> CURRENT = new ThreadLocal<>();
    private final SpawnAttempt outer;
    private final AreaCaps<ServerPlayer, Entity> caps;
    private boolean checked;
    private Mob booked;

    public SpawnAttempt(ServerLevel level) {
        outer = CURRENT.get();
        caps = PerPlayerCounts.of(level).caps;
        CURRENT.set(this);
    }

    /** A veto later in vanilla's predicate or a failed position check can
     * skip admit entirely. Never lend its permission to another predicate. */
    public static void beginCandidate() {
        CURRENT.get().release();
    }

    public static void checked(AreaCaps<ServerPlayer, Entity> caps) {
        SpawnAttempt current = CURRENT.get();
        if (current != null && current.caps == caps) current.checked = true;
    }

    public static boolean admit(Mob mob) {
        SpawnAttempt current = CURRENT.get();
        if (current == null || !current.checked) return true;
        current.checked = false;
        MobCategory category = mob.getType().getCategory();
        if (!current.caps.reserve(mob, ChunkPos.pack(mob.blockPosition()),
                category.ordinal(), category.getMaxInstancesPerChunk())) return false;
        current.booked = mob;
        return true;
    }

    public static void inserted(Entity entity) {
        SpawnAttempt current = CURRENT.get();
        if (current != null && current.booked == entity) current.release();
    }

    private void release() {
        if (booked != null) {
            caps.release(booked);
            booked = null;
        }
        checked = false;
    }

    @Override public void close() {
        try {
            release();
        } finally {
            CURRENT.set(outer);
        }
    }
}

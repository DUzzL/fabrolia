package com.axalotl.fabrolia.fabric.spawn;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;

/** A synchronous pack can nest via a mod callback. Each natural candidate
 * competes for a slot even if its caller supplied a non-vanilla predicate.
 * That last point is a deliberate difference from Per Player Spawns 3.2.2, which
 * gates only through vanilla's own predicate. Mods that spawn with a custom
 * predicate therefore see fewer spawns than with the addon alone. */
public final class SpawnAttempt implements AutoCloseable {
    private static final ThreadLocal<SpawnAttempt> CURRENT = new ThreadLocal<>();
    private final SpawnAttempt outer;
    private final ServerLevel level;
    private final PerPlayerCounts counts;
    private EntityType<?> predicateType;
    private long predicateChunk;
    private PerPlayerCounts.StateView view;
    private Mob booked;

    /** Vanilla's explicit /debug mobspawning overload deliberately supplies no cap predicate. */
    public record DebugPredicate(NaturalSpawner.SpawnPredicate original) implements NaturalSpawner.SpawnPredicate {
        @Override public boolean test(EntityType<?> type, ServerLevel level, BlockPos pos, ChunkAccess chunk) {
            return original.test(type, level, pos, chunk);
        }
    }

    public SpawnAttempt(ServerLevel level, NaturalSpawner.SpawnPredicate predicate) {
        outer = CURRENT.get();
        this.level = level;
        counts = predicate instanceof DebugPredicate ? null : PerPlayerCounts.of(level);
        CURRENT.set(this);
    }

    public static SpawnAttempt current() {
        SpawnAttempt current = CURRENT.get();
        if (current == null) throw new IllegalStateException("Natural spawn candidate entered outside its quota scope");
        return current;
    }

    /** Never lend a previous candidate's optional state-specific count view or
     * reservation to a later predicate, even when a mod skips the insert call. */
    public void beginPredicate(EntityType<?> type, long chunk) {
        release();
        view = null;
        predicateType = type;
        predicateChunk = chunk;
    }

    public void endPredicate() {
        predicateType = null;
    }

    public static void checked(Level level, EntityType<?> type, long chunk, PerPlayerCounts.StateView view) {
        SpawnAttempt current = CURRENT.get();
        if (current != null && current.level == level && current.predicateType == type && current.predicateChunk == chunk) {
            current.view = view;
        }
    }

    public boolean admit(Mob mob) {
        if (counts == null) return true;
        MobCategory category = mob.getType().getCategory();
        // Deliberate difference from Per Player Spawns 3.2.2 (within one tick): the
        // slot is charged at the mob's own chunk. Stock afterSpawn charges the players
        // covering the ticked chunk. The difference ends at the addon's next-tick recount.
        long key = ChunkPos.pack(mob.blockPosition());
        boolean reserved = view == null
                ? counts.caps.reserve(mob, key, category.ordinal(), category.getMaxInstancesPerChunk())
                : view.reserve(counts, mob, key, category);
        if (reserved) booked = mob;
        return reserved;
    }

    /** Deliberate difference from Per Player Spawns 3.2.2 (within one tick): a spawn
     * that is persistent at insertion is not countable, so its slot is released at
     * once. The stock addon counts it until its next-tick recount. */
    public void inserted(Entity entity) {
        if (booked == entity) release();
    }

    private void release() {
        if (booked != null) {
            counts.caps.release(booked);
            booked = null;
        }
    }

    @Override public void close() {
        try {
            release();
        } finally {
            if (outer == null) CURRENT.remove();
            else CURRENT.set(outer);
        }
    }
}

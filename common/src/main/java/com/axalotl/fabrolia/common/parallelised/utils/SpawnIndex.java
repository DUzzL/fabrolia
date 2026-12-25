package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RestingEntities;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Per-{@link ServerLevel} set of visible entities (accessible sections + always-ticking),
 * mirroring {@code PersistentEntitySectionManager.visibleEntityStorage} via {@code startTracking}/{@code stopTracking}.
 */
public final class SpawnIndex {

    private SpawnIndex() {}

    /** Bind tracking callbacks to the manager's level when ServerLevel creates it. */
    public interface ManagerBinding {
        void fabrolia$bindSpawnIndex(ServerLevel level);
    }

    private static final Map<ServerLevel, Set<Entity>> VISIBLE_PER_LEVEL = new ConcurrentHashMap<>();

    // Membership and census-ledger owning level change atomically under the entity's census lock.
    private static Object transactionLock(Entity entity) {
        return entity instanceof SpawnCensus.Ledger led ? led.fabrolia$censusLock() : entity;
    }

    public static void onTrackingStart(ServerLevel level, Entity entity) {
        synchronized (transactionLock(entity)) {
            if (entity.level() == level && !entity.isRemoved()) {
                track(level, entity);
            }
        }
    }

    private static void track(ServerLevel level, Entity entity) {
        if (entity instanceof SpawnCensus.Ledger led) {
            ServerLevel previous = led.fabrolia$censusLevel();
            if (previous != null && previous != level) {
                onTrackingEnd(previous, entity);
            }
        }
        VISIBLE_PER_LEVEL.computeIfAbsent(level, k -> ConcurrentHashMap.newKeySet()).add(entity);
        SpawnCensus.update(level, entity, true);
    }

    private static boolean contains(ServerLevel level, Entity entity) {
        Set<Entity> set = VISIBLE_PER_LEVEL.get(level);
        return set != null && set.contains(entity);
    }

    public static void onTrackingEnd(ServerLevel level, Entity entity) {
        synchronized (transactionLock(entity)) {
            Set<Entity> set = VISIBLE_PER_LEVEL.get(level);
            if (set != null) {
                set.remove(entity);
            }
            clearStrike(level, entity);
            SpawnCensus.update(level, entity, false);
        }
    }

    public static boolean purge(ServerLevel level, Entity entity, Predicate<Entity> stillGone) {
        synchronized (transactionLock(entity)) {
            Set<Entity> set = VISIBLE_PER_LEVEL.get(level);
            clearStrike(level, entity);
            if (set == null || !set.contains(entity) || !stillGone.test(entity)) {
                return false;
            }
            set.remove(entity);
            SpawnCensus.update(level, entity, false);
            RestingEntities.update(level, entity, false);
            return true;
        }
    }

    // Two-strike purge ledger so a single transient race with a section move never purges a live entity.
    private static final Map<ServerLevel, Set<Entity>> PENDING_PURGE = new ConcurrentHashMap<>();

    /** Returns true on the second consecutive failed membership sighting. */
    public static boolean strikeForPurge(ServerLevel level, Entity entity) {
        Set<Entity> s = PENDING_PURGE.computeIfAbsent(level, k -> ConcurrentHashMap.newKeySet());
        if (s.add(entity)) {
            // Re-check membership after adding the strike so a racing onTrackingEnd cannot leave a stale strike.
            Set<Entity> visible = VISIBLE_PER_LEVEL.get(level);
            if (visible == null || !visible.contains(entity)) {
                s.remove(entity);
            }
            return false;
        }
        s.remove(entity);
        return true;
    }

    public static void clearStrike(ServerLevel level, Entity entity) {
        Set<Entity> s = PENDING_PURGE.get(level);
        if (s != null && !s.isEmpty()) {
            s.remove(entity);
        }
    }

    /** Heal membership on an accessible section add (rechecked under the transaction lock). */
    public static void ensurePresent(ServerLevel level, Entity entity) {
        synchronized (transactionLock(entity)) {
            if (!contains(level, entity) && entity.level() == level && !entity.isRemoved()) {
                track(level, entity);
            }
        }
    }

    static void auditEntry(ServerLevel level, EntitySectionStorage<?> storage, Entity entity) {
        synchronized (transactionLock(entity)) {
            if (!contains(level, entity)) return;
            if (inVisibleSectionTolerant(level, storage, entity)) {
                clearStrike(level, entity);
                SpawnCensus.update(level, entity, null);
            } else if (strikeForPurge(level, entity)) {
                purge(level, entity, e -> !inVisibleSectionTolerant(level, storage, e));
            }
        }
    }

    private static boolean inVisibleSectionTolerant(ServerLevel level, EntitySectionStorage<?> storage, Entity entity) {
        if (inVisibleSection(level, storage, entity)) return true;
        Thread.onSpinWait();
        return inVisibleSection(level, storage, entity);
    }

    private static boolean inVisibleSection(ServerLevel level, EntitySectionStorage<?> storage, Entity entity) {
        if (entity.level() != level || entity.isRemoved()) return false;
        long key = SectionPos.asLong(entity.blockPosition());
        var section = storage.getSection(key);
        if (section == null || !isAccessible(section, entity)) return false;
        // Recheck section and effective visibility after scanning a potentially snapshotted collection.
        return section.getEntities().anyMatch(candidate -> candidate == entity)
                && storage.getSection(key) == section
                && SectionPos.asLong(entity.blockPosition()) == key
                && isAccessible(section, entity)
                && entity.level() == level && !entity.isRemoved();
    }

    private static boolean isAccessible(EntitySection<?> section, Entity entity) {
        return section.getStatus().isAccessible() || entity.isAlwaysTicking();
    }

    /** Periodic section-storage sweep that re-adds any accessible live entity missing from the index. */
    public static int reconcile(ServerLevel level, EntitySectionStorage<EntityAccess> storage) {
        int[] healed = new int[1];
        var chunkKeys = storage.getAllChunksWithExistingSections();
        for (var itc = chunkKeys.iterator(); itc.hasNext(); ) {
            long chunkKey = itc.nextLong();
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                for (var section : storage.getExistingSectionsInChunk(chunkKey).toList()) {
                    boolean accessible = section.getStatus().isAccessible();
                    section.getEntities().forEach(ea ->
                            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                                if (!(ea instanceof Entity e) || e.isRemoved()) return;
                                if (!accessible && !ea.isAlwaysTicking()) return;
                                if (contains(level, e)) return;
                                synchronized (transactionLock(e)) {
                                    if (!contains(level, e) && inVisibleSectionTolerant(level, storage, e)) {
                                        track(level, e);
                                        healed[0]++;
                                    }
                                }
                            }));
                }
            });
        }
        RegionScheduler.commitSuccessIfHealthy(() -> { });
        return healed[0];
    }

    /** Weakly-consistent live view of currently visible entities for {@code level}. */
    public static Collection<Entity> getEntities(ServerLevel level) {
        Set<Entity> set = VISIBLE_PER_LEVEL.get(level);
        return set != null ? set : Collections.emptySet();
    }

    public static void clearLevel(ServerLevel level) {
        VISIBLE_PER_LEVEL.remove(level);
        PENDING_PURGE.remove(level);
        RestingEntities.clearLevel(level);
    }
}

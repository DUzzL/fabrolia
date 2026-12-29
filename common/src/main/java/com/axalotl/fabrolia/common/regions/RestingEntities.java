package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Loaded, non-ticking entities ({@code Visibility.TRACKED}) that selectors still find.
 * Indexed by region cell for {@link FunctionPartition}; callbacks for a given entity never overlap.
 */
public final class RestingEntities {

    private static final RegionGrid CELLS = new RegionGrid(RegionGrid.DEFAULT_SHIFT);

    private static final Map<ServerLevel, Map<Long, Set<Entity>>> LEVELS = new ConcurrentHashMap<>();

    public record Spot(Map<Long, Set<Entity>> cells, long cell) {}

    /** Entity duck: null while ticking or untrackable. */
    public interface Rests {
        Spot fabrolia$restingSpot();

        void fabrolia$restingSpot(Spot spot);

        /** Follows the entity through a cell change or wake-up, unlike its current spot. */
        long fabrolia$restingHead();

        void fabrolia$restingHead(long tick);
    }

    public interface Manager {
        void fabrolia$restingEntityMoved(Entity entity);
    }

    private RestingEntities() {}

    public static void update(ServerLevel level, Entity entity, boolean rests) {
        Rests member = (Rests) entity;
        Spot before = member.fabrolia$restingSpot();
        if (before == null && !rests) return;
        Spot now = null;
        if (rests) {
            now = new Spot(LEVELS.computeIfAbsent(level, l -> new ConcurrentHashMap<>()),
                    CELLS.keyFor(entity.chunkPosition()));
            if (before != null && before.cells() == now.cells() && before.cell() == now.cell()) return;
        }
        member.fabrolia$restingSpot(now);
        if (before != null) {
            before.cells().computeIfPresent(before.cell(), (cell, there) -> {
                there.remove(entity);
                return there.isEmpty() ? null : there;
            });
            if (now == null && entity instanceof FunctionPassMark mark) mark.fabrolia$restingEnds();
        }
        if (now != null) {
            now.cells().compute(now.cell(), (cell, there) -> {
                Set<Entity> set = there == null ? ConcurrentHashMap.newKeySet() : there;
                set.add(entity);
                return set;
            });
        }
    }

    public static boolean holds(Entity entity) {
        return entity instanceof Rests member && member.fabrolia$restingSpot() != null;
    }

    /** Whether {@code entity} rests in a cell of {@code island}. */
    static boolean restsOn(Entity entity, RegionizedServer rs, IslandRegistry.PIsland island) {
        Spot spot = entity instanceof Rests member ? member.fabrolia$restingSpot() : null;
        return spot != null && rs.islandOwnerOfCell(spot.cell()) == island;
    }

    static void forEach(ServerLevel level, long cell, Consumer<Entity> action) {
        Map<Long, Set<Entity>> cells = LEVELS.get(level);
        Set<Entity> there = cells == null ? null : cells.get(cell);
        if (there != null) there.forEach(action);
    }

    static void forEach(ServerLevel level, Consumer<Entity> action) {
        Map<Long, Set<Entity>> cells = LEVELS.get(level);
        if (cells != null) cells.values().forEach(there -> there.forEach(action));
    }

    public static void clearLevel(ServerLevel level) {
        LEVELS.remove(level);
    }
}

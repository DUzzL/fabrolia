package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * The entities that selectors find although nobody ticks them: those of loaded chunks outside the simulation
 * distance, among them the ring around it and around forced chunks ({@code Visibility.TRACKED}). Vanilla runs the
 * per-tick functions for them as for any other entity. No tick set holds them, so they are filed here by region
 * cell, and the function head of the island that owns the cell takes them from here ({@link FunctionPartition}).
 *
 * <p>Fed by the callbacks of the level's entity manager. Those of one entity never overlap: its island runs them,
 * or Main under the island's claim.
 */
public final class RestingEntities {

    private static final RegionGrid CELLS = new RegionGrid(RegionGrid.DEFAULT_SHIFT);

    private static final Map<ServerLevel, Map<Long, Set<Entity>>> LEVELS = new ConcurrentHashMap<>();

    /** Where an entity is filed. */
    public record Spot(Map<Long, Set<Entity>> cells, long cell) {}

    /** Every entity: its spot, null while it ticks or no selector finds it. */
    public interface Rests {
        Spot fabrolia$restingSpot();

        void fabrolia$restingSpot(Spot spot);
    }

    /** The level's entity manager. */
    public interface Manager {
        /** A resting entity came into another section with the same status. */
        void fabrolia$restingEntityMoved(Entity entity);
    }

    private RestingEntities() {}

    /** File {@code entity} in the cell it stands in, or take it out. */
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

package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.parallelised.utils.PathPoiOrder;
import com.axalotl.fabrolia.common.parallelised.utils.PathSearchCompatibility;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * {@code PoiManager.getInRange} as a loop, for callers that consume the whole result at once: the
 * same {@code getOrLoad} calls, predicate calls and record order as vanilla's stream, without
 * building a stream per column and section.
 */
public final class PoiSearch {

    /** {@code SectionStorage.getOrLoad}. */
    @FunctionalInterface
    public interface Loader {
        Optional<?> getOrLoad(long sectionKey);
    }

    /** Implemented on SectionStorage by an accessor mixin. */
    public interface Storage {
        Optional<?> fabrolia$getOrLoad(long sectionKey);

        LevelHeightAccessor fabrolia$heights();
    }

    private PoiSearch() {}

    /** No other mod patched anything between {@code getInRange} and the section lookups. */
    public static boolean supports(PoiManager manager) {
        return PathSearchCompatibility.nativePoiColumns() && manager.getClass() == PoiManager.class;
    }

    /** {@code findAllWithType}, already traversed. */
    public static Stream<Pair<Holder<PoiType>, BlockPos>> findAllWithType(PoiManager manager,
            Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter, BlockPos center, int radius,
            PoiManager.Occupancy occupancy) {
        return candidates(search(manager, type, center, radius, occupancy), filter).stream();
    }

    /** {@code findAllClosestFirstWithType}, already traversed and sorted. */
    public static Stream<Pair<Holder<PoiType>, BlockPos>> findAllClosestFirstWithType(PoiManager manager,
            Predicate<Holder<PoiType>> type, Predicate<BlockPos> filter, BlockPos center, int radius,
            PoiManager.Occupancy occupancy) {
        return closestFirst(candidates(search(manager, type, center, radius, occupancy), filter), center);
    }

    /** {@code findClosest} without a position filter: the first of the nearest records. */
    public static Optional<BlockPos> findClosest(PoiManager manager, Predicate<Holder<PoiType>> type,
            BlockPos center, int radius, PoiManager.Occupancy occupancy) {
        return closest(search(manager, type, center, radius, occupancy), center);
    }

    /** The records of one search, pushed to the action in vanilla's order. */
    private static Consumer<Consumer<PoiRecord>> search(PoiManager manager, Predicate<Holder<PoiType>> type,
            BlockPos center, int radius, PoiManager.Occupancy occupancy) {
        return action -> {
            Storage storage = (Storage) manager;
            LevelHeightAccessor heights = storage.fabrolia$heights();
            walk(storage::fabrolia$getOrLoad, (PoiChunkLoadFence.ColumnView) manager,
                    heights.getMinSectionY(), heights.getMaxSectionY(), type, center, radius, occupancy, action);
        };
    }

    static List<Pair<Holder<PoiType>, BlockPos>> candidates(Consumer<Consumer<PoiRecord>> search,
            Predicate<BlockPos> filter) {
        List<Pair<Holder<PoiType>, BlockPos>> found = new ArrayList<>();
        search.accept(record -> {
            if (filter.test(record.getPos())) found.add(Pair.of(record.getPoiType(), record.getPos()));
        });
        return found;
    }

    static Stream<Pair<Holder<PoiType>, BlockPos>> closestFirst(List<Pair<Holder<PoiType>, BlockPos>> found,
            BlockPos center) {
        Comparator<Pair<Holder<PoiType>, BlockPos>> closest =
                Comparator.comparingDouble(pair -> pair.getSecond().distSqr(center));
        // The same choice as PathPoiOrderMixin: a huge candidate list is ranked on the path workers.
        if (center.getClass() == BlockPos.class
                && Thread.currentThread() instanceof RegionWorkerThread worker && worker.canSharePathCalculations()) {
            return PathPoiOrder.closestFirst(found.stream(), closest, center, worker);
        }
        found.sort(closest);
        return found.stream();
    }

    static Optional<BlockPos> closest(Consumer<Consumer<PoiRecord>> search, BlockPos center) {
        Nearest nearest = new Nearest(center);
        search.accept(nearest);
        return Optional.ofNullable(nearest.pos);
    }

    private static final class Nearest implements Consumer<PoiRecord> {
        private final BlockPos center;
        private BlockPos pos;
        private double distance;

        private Nearest(BlockPos center) {
            this.center = center;
        }

        @Override
        public void accept(PoiRecord record) {
            BlockPos next = record.getPos();
            double nextDistance = next.distSqr(center);
            if (pos == null || Double.compare(nextDistance, distance) < 0) {
                pos = next;
                distance = nextDistance;
            }
        }
    }

    /**
     * {@code ChunkPos.rangeClosed} order (x fastest), each column from the bottom up. A column or
     * height {@code columns} proves empty is passed over, as PathPoiOrderMixin does in the stream.
     */
    static void walk(Loader loader, PoiChunkLoadFence.ColumnView columns, int minSectionY, int maxSectionY,
            Predicate<Holder<PoiType>> type, BlockPos center, int radius, PoiManager.Occupancy occupancy,
            Consumer<PoiRecord> action) {
        int reach = Math.floorDiv(radius, 16) + 1;
        int centerX = SectionPos.blockToSectionCoord(center.getX());
        int centerZ = SectionPos.blockToSectionCoord(center.getZ());
        Consumer<PoiRecord> inRange = record -> {
            BlockPos pos = record.getPos();
            if (Math.abs(pos.getX() - center.getX()) <= radius && Math.abs(pos.getZ() - center.getZ()) <= radius
                    && pos.distSqr(center) <= radius * radius) {
                action.accept(record);
            }
        };
        boolean snapshots = BrainCompatibility.nativePoiSections();
        for (int z = centerZ - reach; z <= centerZ + reach; z++) {
            for (int x = centerX - reach; x <= centerX + reach; x++) {
                PoiChunkLoadFence.Presence known = columns.fabrolia$poiColumn(new ChunkPos(x, z));
                if (known != null && known.empty()) continue;
                for (int y = minSectionY; y <= maxSectionY; y++) {
                    if (known != null) {
                        y = known.next(y);
                        if (y > maxSectionY) break;
                    }
                    Optional<?> section = loader.getOrLoad(SectionPos.asLong(x, y, z));
                    if (section.isPresent()) {
                        records((PoiSection) section.get(), snapshots, type, occupancy, inRange);
                    }
                }
            }
        }
    }

    private static void records(PoiSection section, boolean snapshots, Predicate<Holder<PoiType>> type,
            PoiManager.Occupancy occupancy, Consumer<PoiRecord> action) {
        if (snapshots && section instanceof FabroliaPoiSectionReadAccess access) {
            // What Fabrolia's getRecords streams over.
            var groups = access.fabrolia$poiReadSnapshot().groupedRecords().groups();
            Predicate<? super PoiRecord> wanted = occupancy.getTest();
            for (int i = 0, size = groups.size(); i < size; i++) {
                var group = groups.get(i);
                if (!type.test(group.key())) continue;
                List<PoiRecord> records = group.values();
                for (int j = 0, count = records.size(); j < count; j++) {
                    PoiRecord record = records.get(j);
                    if (wanted.test(record)) action.accept(record);
                }
            }
        } else {
            section.getRecords(type, occupancy).forEach(action);
        }
    }
}

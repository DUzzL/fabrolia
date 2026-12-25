package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.api.fastutil.LockedLong2ObjectMap;
import com.mojang.datafixers.util.Pair;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The loop search against vanilla's own stream pipelines over the same POI store. */
class PoiSearchTest {
    private static final int MIN_Y = -4;
    private static final int MAX_Y = 19;
    private static List<Holder<PoiType>> types;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        types = List.of(PoiTypes.HOME, PoiTypes.FARMER, PoiTypes.MEETING);
    }

    @Test
    void loopVisitsAndAnswersLikeTheStreamForRandomStores() throws Exception {
        Random random = new Random(11);
        for (int round = 0; round < 60; round++) {
            boolean snapshots = round % 2 == 0;
            boolean columns = round % 3 == 0;
            BlockPos center = new BlockPos(random.nextInt(64) - 32, random.nextInt(40), random.nextInt(64) - 32);
            int radius = round % 4 == 0 ? 8 : 48;
            World world = new World(random, center, radius, snapshots);
            PoiManager.Occupancy occupancy = PoiManager.Occupancy.values()[random.nextInt(3)];
            Set<Holder<PoiType>> wanted = Set.copyOf(types.subList(0, 1 + random.nextInt(3)));

            List<Object> expectedCalls = new ArrayList<>();
            List<PoiRecord> expected = world.manager.getInRange(
                    logged(wanted::contains, expectedCalls), center, radius, occupancy).toList();
            List<Long> expectedLoads = world.takeLoads();

            List<Object> calls = new ArrayList<>();
            List<PoiRecord> found = new ArrayList<>();
            world.walked.clear();
            world.search(columns, logged(wanted::contains, calls), center, radius, occupancy).accept(found::add);
            List<Long> walked = List.copyOf(world.walked);

            assertEquals(expected, found, "round " + round);
            assertEquals(expectedCalls, calls, "round " + round);
            // Proven-empty columns pass over only the lookups that had nothing to give.
            assertEquals(columns ? expectedLoads.stream().filter(world.occupied::contains).toList() : expectedLoads,
                    columns ? walked.stream().filter(world.occupied::contains).toList() : walked, "round " + round);
            world.takeLoads();

            // A stateful filter like the retry markers: the same positions in the same order.
            List<Object> expectedTested = new ArrayList<>();
            List<Pair<Holder<PoiType>, BlockPos>> expectedClosest = world.manager.findAllClosestFirstWithType(
                    wanted::contains, everyOther(expectedTested), center, radius, occupancy).toList();
            List<Object> tested = new ArrayList<>();
            List<Pair<Holder<PoiType>, BlockPos>> closest = PoiSearch.closestFirst(PoiSearch.candidates(
                    world.search(columns, wanted::contains, center, radius, occupancy), everyOther(tested)),
                    center).toList();
            assertEquals(expectedTested, tested);
            assertEquals(expectedClosest, closest);

            assertEquals(
                    world.manager.findAllWithType(wanted::contains, pos -> true, center, radius, occupancy).toList(),
                    PoiSearch.candidates(world.search(columns, wanted::contains, center, radius, occupancy),
                            pos -> true));
            assertEquals(
                    world.manager.findClosest(wanted::contains, center, radius, occupancy),
                    PoiSearch.closest(world.search(columns, wanted::contains, center, radius, occupancy), center));
        }
    }

    private static Predicate<Holder<PoiType>> logged(Predicate<Holder<PoiType>> test, List<Object> calls) {
        return type -> {
            calls.add(type);
            return test.test(type);
        };
    }

    private static Predicate<BlockPos> everyOther(List<Object> tested) {
        return pos -> {
            tested.add(pos);
            return tested.size() % 2 == 1;
        };
    }

    /** A vanilla PoiManager whose whole searched square is resident. */
    private static final class World {
        final PoiManager manager;
        /** Lookups of vanilla's stream, seen at the table. */
        private final List<Long> loads = new ArrayList<>();
        /** Lookups of the loop, seen at its loader. */
        final List<Long> walked = new ArrayList<>();
        final Set<Long> occupied = new HashSet<>();
        private final LockedLong2ObjectMap<Optional<PoiSection>> sections;
        private final PoiChunkLoadFence fence = new PoiChunkLoadFence();
        private final Method getOrLoad;

        World(Random random, BlockPos center, int radius, boolean snapshots) throws Exception {
            var table = new Long2ObjectOpenHashMap<Optional<PoiSection>>() {
                @Override
                public Optional<PoiSection> get(long key) {
                    loads.add(key);
                    return super.get(key);
                }
            };
            sections = new LockedLong2ObjectMap<>(table);
            manager = allocate(PoiManager.class);
            set("storage", sections);
            set("levelHeightAccessor", LevelHeightAccessor.create(MIN_Y << 4, (MAX_Y - MIN_Y + 1) << 4));
            getOrLoad = SectionStorage.class.getDeclaredMethod("getOrLoad", long.class);
            getOrLoad.setAccessible(true);

            int reach = radius / 16 + 1;
            int centerX = center.getX() >> 4;
            int centerZ = center.getZ() >> 4;
            for (int x = centerX - reach; x <= centerX + reach; x++) {
                for (int z = centerZ - reach; z <= centerZ + reach; z++) {
                    boolean barren = random.nextInt(3) == 0;
                    for (int y = MIN_Y; y <= MAX_Y; y++) {
                        Optional<PoiSection> section = barren || random.nextInt(8) != 0
                                ? Optional.empty() : Optional.of(section(random, x, y, z, snapshots));
                        sections.put(SectionPos.asLong(x, y, z), section);
                        if (section.isPresent()) occupied.add(SectionPos.asLong(x, y, z));
                    }
                    fence.publishResidency(new Object(), ChunkPos.pack(x, z), key -> true);
                }
            }
        }

        private static PoiSection section(Random random, int x, int y, int z, boolean snapshots) throws Exception {
            PoiSection section = snapshots ? new SnapshotSection() : new PoiSection(() -> {});
            for (int i = random.nextInt(6); i > 0; i--) {
                // Positions on a coarse grid give many equal distances.
                BlockPos pos = new BlockPos((x << 4) + 4 * random.nextInt(4), (y << 4) + 4 * random.nextInt(4),
                        (z << 4) + 4 * random.nextInt(4));
                if (section.getType(pos).isPresent()) continue;
                PoiRecord record = section.add(pos, types.get(random.nextInt(types.size())));
                if (random.nextBoolean()) {
                    Field tickets = PoiRecord.class.getDeclaredField("freeTickets");
                    tickets.setAccessible(true);
                    tickets.setInt(record, random.nextBoolean() ? 0 : tickets.getInt(record) - 1);
                }
            }
            return section;
        }

        private void set(String name, Object value) throws Exception {
            Field field = SectionStorage.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(manager, value);
        }

        Consumer<Consumer<PoiRecord>> search(boolean columns, Predicate<Holder<PoiType>> type, BlockPos center,
                int radius, PoiManager.Occupancy occupancy) {
            PoiChunkLoadFence.ColumnView view = columns
                    ? pos -> fence.column(pos, sections, MIN_Y, MAX_Y) : pos -> null;
            return action -> PoiSearch.walk(key -> {
                walked.add(key);
                try {
                    return (Optional<?>) getOrLoad.invoke(manager, key);
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError(failure);
                }
            }, view, MIN_Y, MAX_Y, type, center, radius, occupancy, action);
        }

        List<Long> takeLoads() {
            List<Long> taken = new ArrayList<>(loads);
            loads.clear();
            return taken;
        }
    }

    /** What PoiSectionMixin adds to a section: the published read view. */
    private static final class SnapshotSection extends PoiSection implements FabroliaPoiSectionReadAccess {
        SnapshotSection() {
            super(() -> {});
        }

        @Override
        @SuppressWarnings("unchecked")
        public PoiSectionReadSnapshot fabrolia$poiReadSnapshot() {
            try {
                Field byType = PoiSection.class.getDeclaredField("byType");
                byType.setAccessible(true);
                Field records = PoiSection.class.getDeclaredField("records");
                records.setAccessible(true);
                return PoiSectionReadSnapshot.capture(this,
                        (Map<Holder<PoiType>, Set<PoiRecord>>) byType.get(this),
                        (it.unimi.dsi.fastutil.shorts.Short2ObjectMap<PoiRecord>) records.get(this), true);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }
    }
}

package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.api.fastutil.Int2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.common.regions.crowd.CrowdSpatialTransform;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.mojang.brigadier.StringReader;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An indexed selector returns exactly what walking the lookup returns, in the same order. */
@org.junit.jupiter.api.parallel.Isolated
class SelectorIndexTest {

    private static final String[] TAGS = {"index_a", "index_b", "index_c"};

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        CrowdSpatialTransform.after(TestAsm.readClass(Entity.class), true);
        SelectorNameTransform.after(TestAsm.readClass(Entity.class), true);
        TestUnsafe.setStatic(SelectorIndex.class, "closed", false);
    }

    @Test
    void tagCandidatesMatchTheWalkThroughAnyHistory() throws Exception {
        Random random = new Random(1);
        World world = new World();
        List<List<Predicate<Entity>>> selectors = new ArrayList<>();
        for (String tag : TAGS) {
            selectors.add(List.of(alive(), option("tag", tag)));
            selectors.add(List.of(alive(), option("type", "!minecraft:item"), option("tag", tag)));
            selectors.add(List.of(alive(), option("tag", "!index_a"), option("tag", tag)));
        }
        for (int i = 0; i < 64; i++) world.add(spawn(random, i + 1));
        int indexed = 0;
        for (int step = 0; step < 4000; step++) {
            mutate(world, random);
            List<Predicate<Entity>> selector = selectors.get(random.nextInt(selectors.size()));
            if (world.query(selector, null) != null) indexed++;
            assertEquals(world.walk(selector), world.indexed(selector, null), "step " + step);
        }
        assertTrue(indexed > 400, "the index was hardly ever used: " + indexed);
        assertEquals(0, world.query(List.of(alive(), option("tag", "index_nobody")), null).length);
    }

    @Test
    void scoreCandidatesMatchTheWalkIncludingOwnNames() throws Exception {
        Random random = new Random(2);
        World world = new World();
        Board board = new Board();
        Objective first = board.objective("index_first");
        Objective second = board.objective("index_second");
        for (int i = 0; i < 200; i++) world.add(spawn(random, i + 1));
        Named named = TestUnsafe.allocate(Named.class);
        initialize(named, random, 1000);
        world.add(named);
        List<Predicate<Entity>> selector = List.of(alive(), scores(board, first), scores(board, second));
        board.set(named, first);
        board.set(named, second);
        board.set("%fake", first);
        board.set("%fake", second);
        for (int step = 0; step < 200; step++) {
            Entity entity = world.random(random);
            if (random.nextBoolean() && board.fabrolia$holderCount() < 30) {
                board.set(entity, first);
                if (random.nextBoolean()) board.set(entity, second);
            } else if (entity != named) {
                board.resetSinglePlayerScore(holder(entity), random.nextBoolean() ? first : second);
            }
            assertNotNull(world.query(selector, board), "step " + step);
            List<Entity> expected = world.walk(selector);
            assertTrue(expected.contains(named));
            assertEquals(expected, world.indexed(selector, board), "step " + step);
        }
    }

    @Test
    void aRenamedMemberIsStillFoundByScore() throws Exception {
        Random random = new Random(3);
        World world = new World();
        Board board = new Board();
        Objective objective = board.objective("index_renamed");
        for (int i = 0; i < 16; i++) world.add(spawn(random, i + 1));
        Entity entity = world.random(random);
        SelectorIndex.renamed(entity.entityTags());
        rename(entity, new UUID(random.nextLong(), random.nextLong()));
        board.set(entity, objective);
        List<Predicate<Entity>> selector = List.of(alive(), scores(board, objective));
        assertEquals(List.of(entity), world.indexed(selector, board));
        assertNotNull(world.query(selector, board));
    }

    @Test
    void ownersMayChangeTheirEntitiesConcurrently() throws Exception {
        World world = new World();
        List<Thread> owners = new ArrayList<>();
        ConcurrentHashMap<Integer, Throwable> failures = new ConcurrentHashMap<>();
        for (int owner = 0; owner < 4; owner++) {
            Random random = new Random(100 + owner);
            int base = 1 + owner * 1000;
            List<Entity> own = new ArrayList<>();
            for (int i = 0; i < 100; i++) own.add(spawn(random, base + i));
            int key = owner;
            owners.add(new Thread(() -> {
                try {
                    for (int step = 0; step < 3000; step++) {
                        Entity entity = own.get(random.nextInt(own.size()));
                        String tag = TAGS[random.nextInt(TAGS.length)];
                        switch (random.nextInt(4)) {
                            case 0 -> world.add(entity);
                            case 1 -> world.remove(entity);
                            case 2 -> entity.entityTags().add(tag);
                            default -> entity.entityTags().remove(tag);
                        }
                    }
                } catch (Throwable failure) {
                    failures.put(key, failure);
                }
            }));
        }
        owners.forEach(Thread::start);
        for (Thread thread : owners) thread.join();
        assertEquals(Map.of(), failures);
        for (String tag : TAGS) {
            List<Predicate<Entity>> selector = List.of(alive(), option("tag", tag));
            assertEquals(world.walk(selector), world.indexed(selector, null));
        }
    }

    private static void mutate(World world, Random random) throws Exception {
        Entity entity = world.random(random);
        var tags = entity.entityTags();
        String tag = TAGS[random.nextInt(TAGS.length)];
        // index_c stays rare enough to be looked up, index_a common enough to be walked.
        switch (random.nextInt(12)) {
            case 0 -> world.add(spawn(random, 1 + random.nextInt(100)));
            case 1 -> world.remove(entity);
            case 2 -> tags.add("index_a");
            case 3 -> {
                if (random.nextInt(4) == 0) tags.add(tag);
            }
            case 4, 5 -> tags.remove(tag);
            case 6 -> {
                if (random.nextInt(8) == 0) tags.clear();
            }
            case 7 -> tags.removeIf(tag::equals);
            case 8 -> tags.retainAll(List.of(tag));
            case 9 -> {
                // A copy is nobody's tag set.
                @SuppressWarnings("unchecked")
                var copy = (java.util.Set<String>) ((SmallMembershipSet<String>) tags).clone();
                copy.add("index_nobody");
                copy.clear();
            }
            default -> {
                world.remove(entity);
                if (random.nextInt(8) == 0) tags.add(tag);
                world.add(entity);
            }
        }
    }

    /** One lookup as the mixin keeps it: a linked id map and its index. */
    private static final class World {
        private final Int2ObjectConcurrentHashMap<Entity> byId =
                Int2ObjectConcurrentHashMap.withClassifiedSnapshots(entity -> -1L);
        private final Map<UUID, Entity> byUuid = new ConcurrentHashMap<>();
        private final SelectorIndex index = new SelectorIndex();

        void add(Entity entity) {
            // A replaced id takes over its predecessor's place.
            Entity previous = this.byId.get(entity.getId());
            if (previous != null && previous != entity) this.byUuid.remove(previous.getUUID(), previous);
            this.byUuid.compute(entity.getUUID(), (ignored, existing) -> {
                if (existing != null && existing.getId() != entity.getId()) return existing;
                this.index.put(this.byId, entity.getId(), entity);
                return entity;
            });
        }

        void remove(Entity entity) {
            this.byUuid.computeIfPresent(entity.getUUID(), (ignored, existing) -> {
                if (existing.getId() != entity.getId()) return existing;
                this.index.remove(this.byId, entity.getId());
                return null;
            });
        }

        Entity random(Random random) throws Exception {
            if (this.byId.isEmpty()) add(spawn(random, 1));
            List<Entity> all = new ArrayList<>(this.byId.values());
            return all.get(random.nextInt(all.size()));
        }

        Entity[] query(List<Predicate<Entity>> selector, Scoreboard scoreboard) {
            return this.index.candidates(new SelectorIndex.Query<>(
                    EntityTypeTest.forClass(Entity.class), selector, scoreboard), this.byUuid::get);
        }

        List<Entity> walk(List<Predicate<Entity>> selector) {
            return matching(this.byId.values(), selector);
        }

        List<Entity> indexed(List<Predicate<Entity>> selector, Scoreboard scoreboard) {
            Entity[] candidates = query(selector, scoreboard);
            return candidates == null ? walk(selector) : matching(List.of(candidates), selector);
        }

        private static List<Entity> matching(Iterable<Entity> entities, List<Predicate<Entity>> selector) {
            List<Entity> result = new ArrayList<>();
            for (Entity entity : entities) {
                if (selector.stream().allMatch(predicate -> predicate.test(entity))) result.add(entity);
            }
            return result;
        }
    }

    private static final class Board extends Scoreboard implements SelectorIndex.Holders {
        @Override public int fabrolia$holderCount() {
            return getTrackedPlayers().size();
        }

        Objective objective(String name) {
            return addObjective(name, ObjectiveCriteria.DUMMY, Component.literal(name),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
        }

        void set(Entity entity, Objective objective) {
            getOrCreatePlayerScore(holder(entity), objective).set(1);
        }

        void set(String name, Objective objective) {
            getOrCreatePlayerScore(ScoreHolder.forNameOnly(name), objective).set(1);
        }
    }

    private static ScoreHolder holder(Entity entity) {
        return ScoreHolder.forNameOnly(entity.getScoreboardName());
    }

    /** Stands for players and modded holders, whose name is not their UUID. */
    static class Named extends Marker {
        Named() {
            super(EntityTypes.MARKER, null);
        }

        @Override public String getScoreboardName() {
            return "Steve";
        }
    }

    private static Entity spawn(Random random, int id) throws Exception {
        Marker entity = TestUnsafe.allocate(Marker.class);
        initialize(entity, random, id);
        return entity;
    }

    private static void initialize(Entity entity, Random random, int id) throws Exception {
        EntityType<?> type = random.nextInt(4) == 0 ? EntityTypes.ITEM : EntityTypes.MARKER;
        TestUnsafe.set(Entity.class, entity, "type", type);
        TestUnsafe.set(Entity.class, entity, "id", id);
        TestUnsafe.set(Entity.class, entity, "tags", new SmallMembershipSet<String>());
        rename(entity, new UUID(random.nextLong(), random.nextLong()));
    }

    private static void rename(Entity entity, UUID uuid) throws Exception {
        TestUnsafe.set(Entity.class, entity, "uuid", uuid);
        TestUnsafe.set(Entity.class, entity, "stringUUID", uuid.toString());
    }

    /** As {@link SelectorAbsence} records the vanilla scores predicate, without a level to ask. */
    private static Predicate<Entity> scores(Scoreboard scoreboard, Objective objective) {
        return new SelectorAbsence.Gate(entity -> scoreboard.getPlayerScoreInfo(entity, objective) != null,
                null, null, List.of(objective.getName()));
    }

    private static Predicate<Entity> alive() throws Exception {
        EntitySelectorParser parser = new EntitySelectorParser(new StringReader("@e"), true);
        parser.parse();
        return SelectorAbsence.parserPredicate(predicates(parser).getFirst());
    }

    private static Predicate<Entity> option(String name, String value) throws Exception {
        EntitySelectorParser parser = new EntitySelectorParser(new StringReader(value), true);
        List<Predicate<Entity>> predicates = predicates(parser);
        SelectorAbsence.describing(name, EntitySelectorOptions.get(parser, name, 0), ignored -> predicates)
                .handle(parser);
        return predicates.getFirst();
    }

    @SuppressWarnings("unchecked")
    private static List<Predicate<Entity>> predicates(EntitySelectorParser parser) throws Exception {
        Field field = EntitySelectorParser.class.getDeclaredField("predicates");
        field.setAccessible(true);
        return (List<Predicate<Entity>>) field.get(parser);
    }
}

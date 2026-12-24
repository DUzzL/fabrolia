package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.regions.crowd.CrowdSpatialTransform;
import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A scan may be skipped only when no entity could pass; every doubt must keep the scan. */
@org.junit.jupiter.api.parallel.Isolated
class SelectorAbsenceTest {

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        CrowdSpatialTransform.after(TestAsm.readClass(Entity.class), true);
    }

    @Test
    void positiveTagProvesAbsenceUntilSomeSetHoldsIt() throws Exception {
        List<Predicate<Entity>> selector = List.of(option("tag", "absence_positive"));
        assertTrue(SelectorAbsence.matchesNothing(selector, null));

        new SmallMembershipSet<String>().add("absence_positive");

        assertFalse(SelectorAbsence.matchesNothing(selector, null));

        // Loading an entity adds its saved tags in bulk.
        List<Predicate<Entity>> loaded = List.of(option("tag", "absence_loaded"));
        new SmallMembershipSet<String>().addAll(List.of("absence_loaded"));
        assertFalse(SelectorAbsence.matchesNothing(loaded, null));
    }

    @Test
    void foreignTagStorageOrAccessClosesTheTagProof() throws Exception {
        assertTrue(SelectorAbsence.tracked(Marker.class, new SmallMembershipSet<>()));
        assertFalse(SelectorAbsence.tracked(Marker.class, new HashSet<>()));

        List<Predicate<Entity>> selector = List.of(option("tag", "absence_foreign_access"));
        try {
            ClassNode written = TestAsm.readClass(Entity.class);
            MethodNode setter = new MethodNode(Opcodes.ACC_PUBLIC, "setTags", "()V", null, null);
            setter.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD,
                    "net/minecraft/world/entity/Entity", "tags", "Ljava/util/Set;"));
            written.methods.add(setter);
            CrowdSpatialTransform.after(written, true);
            assertFalse(SelectorAbsence.matchesNothing(selector, null));

            ClassNode wrapped = TestAsm.readClass(Entity.class);
            wrapped.methods.stream().filter(method -> method.name.equals("entityTags"))
                    .findFirst().orElseThrow().instructions.insert(new InsnNode(Opcodes.NOP));
            CrowdSpatialTransform.after(wrapped, true);
            assertFalse(SelectorAbsence.matchesNothing(selector, null));
        } finally {
            CrowdSpatialTransform.after(TestAsm.readClass(Entity.class), true);
        }
        assertTrue(SelectorAbsence.matchesNothing(selector, null));
    }

    @Test
    void foreignPredicatesCannotLoseResultsToAlreadyParsedHints() throws Exception {
        var missing = option("tag", "absence_peer_alias");
        var types = option("type", "#minecraft:impact_projectiles");
        var scores = option("scores", "{peer_score=0}");
        var scoreboard = new Scoreboard();
        var hooks = SelectorAbsence.Hooks.class;
        var optionsBefore = TestUnsafe.get(hooks, null, "nativeOptions");
        var tagsBefore = TestUnsafe.get(hooks, null, "nativeTypeTags");
        var scoresBefore = TestUnsafe.get(hooks, null, "nativeScores");
        try {
            assertTrue(SelectorAbsence.matchesNothing(List.of(missing), null));
            assertTrue(SelectorAbsence.matchesNothing(List.of(scores), scoreboard));
            assertEquals(EntityTypeTags.IMPACT_PROJECTILES, SelectorAbsence.requiredTypes(List.of(types)));
            SelectorAbsence.Hooks.observeTargets(List.of("net.minecraft.core.Holder$Reference"), "peer.ExtraTypes");
            assertNull(SelectorAbsence.requiredTypes(List.of(types)));
            assertFalse(SelectorAbsence.matchesNothing(List.of(types, missing), null));
            SelectorAbsence.Hooks.observeTargets(List.of("net.minecraft.world.scores.Scoreboard"), "peer.VirtualScores");
            assertFalse(SelectorAbsence.matchesNothing(List.of(scores), scoreboard));
            assertTrue(SelectorAbsence.matchesNothing(List.of(missing), null));
            SelectorAbsence.Hooks.observeTargets(List.of(EntitySelectorOptions.class.getName()), "peer.TagAliases");
            assertFalse(SelectorAbsence.matchesNothing(List.of(missing), null));
            assertFalse(SelectorAbsence.matchesNothing(List.of(option("tag", "absence_new_alias")), null));
        } finally {
            TestUnsafe.set(hooks, null, "nativeOptions", optionsBefore);
            TestUnsafe.set(hooks, null, "nativeTypeTags", tagsBefore);
            TestUnsafe.set(hooks, null, "nativeScores", scoresBefore);
        }
    }

    @Test
    void negatedAndEmptyTagsNeverProveAbsence() throws Exception {
        assertFalse(SelectorAbsence.matchesNothing(List.of(option("tag", "!absence_negated")), null));
        assertFalse(SelectorAbsence.matchesNothing(List.of(option("tag", "")), null));
    }

    @Test
    void onlyReadOnlyPredicatesMayPrecedeTheProof() throws Exception {
        Predicate<Entity> absent = option("tag", "absence_ordered");
        Predicate<Entity> alive = SelectorAbsence.parserPredicate(
                predicates(parse(new EntitySelectorParser(new StringReader("@e"), true))).getFirst());
        assertTrue(SelectorAbsence.matchesNothing(
                List.of(alive, option("tag", "!absence_other"), absent), null));

        // An unknown predicate (nbt, loot condition, another mod's) must still see the entities.
        Predicate<Entity> unknown = entity -> true;
        assertFalse(SelectorAbsence.matchesNothing(List.of(unknown, absent), null));
    }

    @Test
    void scoresProveAbsenceOnlyWithoutAnyHolder() throws Exception {
        Scoreboard scoreboard = new Scoreboard();
        assertTrue(SelectorAbsence.matchesNothing(List.of(option("scores", "{missing=1..}")), scoreboard));

        Objective used = objective(scoreboard, "used");
        objective(scoreboard, "unused");
        assertTrue(SelectorAbsence.matchesNothing(List.of(option("scores", "{used=1..}")), scoreboard));

        scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("holder"), used).set(0);

        // A holder outside the range still means the entities have to be asked.
        assertFalse(SelectorAbsence.matchesNothing(List.of(option("scores", "{used=1..}")), scoreboard));
        assertTrue(SelectorAbsence.matchesNothing(
                List.of(option("scores", "{used=1.., unused=..5}")), scoreboard));
        assertFalse(SelectorAbsence.matchesNothing(List.of(option("scores", "{missing=1..}")), null));
    }

    @Test
    void onlyAPositiveTypeTagNarrowsTheScan() throws Exception {
        assertEquals(EntityTypeTags.IMPACT_PROJECTILES, SelectorAbsence.requiredTypes(
                List.of(option("type", "#minecraft:impact_projectiles"))));
        assertNull(SelectorAbsence.requiredTypes(List.of(option("type", "!#minecraft:impact_projectiles"))));
        assertNull(SelectorAbsence.requiredTypes(List.of(option("type", "!minecraft:marker"))));
    }

    private static Objective objective(Scoreboard scoreboard, String name) {
        return scoreboard.addObjective(name, ObjectiveCriteria.DUMMY, Component.literal(name),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
    }

    /** The predicate vanilla's handler adds for {@code name=value}, as the option mixin records it. */
    private static Predicate<Entity> option(String name, String value) throws Exception {
        EntitySelectorParser parser = new EntitySelectorParser(new StringReader(value), true);
        List<Predicate<Entity>> predicates = predicates(parser);
        SelectorAbsence.describing(name, EntitySelectorOptions.get(parser, name, 0), ignored -> predicates)
                .handle(parser);
        return predicates.getFirst();
    }

    private static EntitySelectorParser parse(EntitySelectorParser parser) throws CommandSyntaxException {
        parser.parse();
        return parser;
    }

    @SuppressWarnings("unchecked")
    private static List<Predicate<Entity>> predicates(EntitySelectorParser parser) throws Exception {
        Field field = EntitySelectorParser.class.getDeclaredField("predicates");
        field.setAccessible(true);
        return (List<Predicate<Entity>>) field.get(parser);
    }
}

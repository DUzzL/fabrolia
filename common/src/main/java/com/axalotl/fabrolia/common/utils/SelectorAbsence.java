package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.regions.crowd.CrowdSpatialTransform;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Scoreboard;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Proves that no entity can pass a selector, so its scan can be skipped.
 *
 * <p>A selector tests its predicates in order and stops at the first that fails. The proofs look
 * only at the leading run of {@link Gate}s: vanilla predicates that only read. When one of them is
 * false for every entity, nothing after it runs and the result is empty, exactly as after a scan.
 *
 * <p>The tag proof starts closed: it needs the composed {@code Entity} class to be verified and
 * closes for good once any entity keeps its tags in a set that does not report to this class.
 */
public final class SelectorAbsence {
    /**
     * Bloom filter over every tag any entity tag set ever took: 8 KiB however many tags a world
     * invents. Bits are never cleared, so a clear bit proves a tag was never held, and a collision
     * only costs a scan.
     */
    private static final AtomicLongArray TAGGED = new AtomicLongArray(1024);
    /** Set once an entity keeps tags where {@link #TAGGED} does not see them. */
    private static volatile boolean untrackedTags;
    private static final ClassValue<Boolean> VANILLA_TAGS = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("entityTags").getDeclaringClass() == Entity.class;
            } catch (ReflectiveOperationException | LinkageError | SecurityException unavailable) {
                return false;
            }
        }
    };
    /** Evaluations to scan without asking the scoreboard again after it reported a score. */
    private static final int SCORE_PROBE_PAUSE = 63;

    private SelectorAbsence() {}

    /** Called during mixin selection. Do not resolve Minecraft classes on this path. */
    public static final class Hooks {
        private static volatile boolean nativeOptions = true;
        private static volatile boolean nativeTypeTags = true;
        private static volatile boolean nativeScores = true;
        private static volatile boolean nativeLookups = true;

        private Hooks() {}

        public static void observeTargets(List<String> targets, String mixin) {
            if (mixin.startsWith("com.axalotl.fabrolia.common.mixin.")) return;
            for (String target : targets) {
                switch (target) {
                    case "net.minecraft.commands.arguments.selector.options.EntitySelectorOptions",
                            "net.minecraft.commands.arguments.selector.EntitySelectorParser",
                            "net.minecraft.commands.arguments.selector.EntitySelector" -> {
                        // Fabric's invoker and custom flag storage do not replace vanilla filters.
                        if (!mixin.equals("net.fabricmc.fabric.mixin.command.EntitySelectorOptionsAccessor")
                                && !mixin.equals("net.fabricmc.fabric.mixin.command.EntitySelectorParserMixin")) {
                            nativeOptions = false;
                        }
                    }
                    case "net.minecraft.core.Holder$Reference", "net.minecraft.core.Holder",
                            "net.minecraft.core.TypedInstance" -> {
                        // The two Wover accessors expose bindTags and bindValue, not is(tag).
                        if (!mixin.equals("org.betterx.wover.biome.mixin.HolderReferenceAccessor")
                                && !mixin.equals("org.betterx.wover.recipe.mixin.HolderReferenceInvoker")) {
                            nativeTypeTags = false;
                        }
                    }
                    case "net.minecraft.world.level.entity.EntityLookup",
                            "net.minecraft.world.level.entity.LevelEntityGetterAdapter" -> nativeLookups = false;
                    case "net.minecraft.world.scores.Scoreboard", "net.minecraft.server.ServerScoreboard" -> {
                        // Auto HUD observes writes; it doesn't supply synthetic scores on reads.
                        if (!mixin.equals("mod.crend.autohud.mixin.ScoreboardMixin")) nativeScores = false;
                    }
                }
            }
        }
    }

    /** Duck for the parser's predicate list. */
    public interface Parser {
        List<Predicate<Entity>> fabrolia$predicates();
    }

    /** Called by {@link SmallMembershipSet} for every string it takes. */
    static void tagAdded(String tag) {
        int hash = spread(tag);
        setBit(hash & 0xFFFF);
        setBit(hash >>> 16);
    }

    private static boolean neverTagged(String tag) {
        int hash = spread(tag);
        return !bit(hash & 0xFFFF) || !bit(hash >>> 16);
    }

    private static int spread(String tag) {
        int hash = tag.hashCode() * 0x9E3779B9;
        return hash ^ hash >>> 15;
    }

    private static boolean bit(int index) {
        return (TAGGED.get(index >>> 6) & 1L << index) != 0;
    }

    private static void setBit(int index) {
        if (!bit(index)) TAGGED.getAndAccumulate(index >>> 6, 1L << index, (bits, added) -> bits | added);
    }

    /** Called once per constructed entity: tags outside a tracked set close the tag proof. */
    public static void observeEntity(Class<? extends Entity> type, Set<String> tags) {
        if (!untrackedTags && !tracked(type, tags)) untrackedTags = true;
    }

    static boolean tracked(Class<? extends Entity> type, Set<String> tags) {
        return tags.getClass() == SmallMembershipSet.class && VANILLA_TAGS.get(type);
    }

    /** Whether lookups and selector predicates are vanilla's, so a member may be left unvisited. */
    static boolean nativeLookups() {
        return Hooks.nativeLookups && Hooks.nativeOptions;
    }

    /** Whether every entity's tag changes reach its {@link SmallMembershipSet}. */
    static boolean tagsTracked() {
        return !untrackedTags && CrowdSpatialTransform.nativeTagAccess();
    }

    /** The tag set of {@code entity} if it reports to us, or {@code null}. */
    @SuppressWarnings("unchecked")
    static SmallMembershipSet<String> trackedTags(Entity entity) {
        // The class is checked first: another getter must not be called where vanilla would not.
        return CrowdSpatialTransform.nativeTagAccess() && VANILLA_TAGS.get(entity.getClass())
                && entity.entityTags() instanceof SmallMembershipSet<?> tags
                ? (SmallMembershipSet<String>) tags : null;
    }

    /** The predicate at {@code index} if it and every one before it is a gate that only reads. */
    static Gate gateAt(List<Predicate<Entity>> predicates, int index) {
        if (index >= predicates.size() || !(predicates.get(index) instanceof Gate gate)) return null;
        if (gate.types != null && !Hooks.nativeTypeTags || gate.objectives != null && !Hooks.nativeScores) return null;
        return gate;
    }

    /** A vanilla read-only predicate, with what is needed to prove that nothing passes it. */
    public static final class Gate implements Predicate<Entity> {
        private final Predicate<Entity> test;
        /** A tag every match holds, or {@code null}. */
        final String tag;
        private final TagKey<EntityType<?>> types;
        /** Objectives every match has a score in, or {@code null}. */
        final List<String> objectives;
        private int probePause;

        Gate(Predicate<Entity> test, String tag, TagKey<EntityType<?>> types, List<String> objectives) {
            this.test = test;
            this.tag = tag;
            this.types = types;
            this.objectives = objectives;
        }

        @Override
        public boolean test(Entity entity) {
            return this.test.test(entity);
        }

        /** True when a required objective is missing or nobody has a score in it. */
        private boolean noScores(Scoreboard scoreboard) {
            if (this.probePause > 0) {
                this.probePause--;
                return false;
            }
            for (String name : this.objectives) {
                Objective objective = scoreboard.getObjective(name);
                if (objective == null || scoreboard.listPlayerScores(objective).isEmpty()) return true;
            }
            // Listing a used objective copies its scores; skipping the question only costs a scan.
            this.probePause = SCORE_PROBE_PAUSE;
            return false;
        }
    }

    /** The predicate {@code @e} adds itself, which may precede every option. */
    public static Predicate<Entity> parserPredicate(Predicate<Entity> predicate) {
        return isLambdaOf(predicate, EntitySelectorParser.class)
                ? new Gate(predicate, null, null, null) : predicate;
    }

    /**
     * Wraps the handler of a selector option so the predicate it adds is described. Options other
     * than {@code tag}, {@code type} and {@code scores} are returned unchanged.
     */
    public static EntitySelectorOptions.Modifier describing(
            String option, EntitySelectorOptions.Modifier modifier,
            Function<EntitySelectorParser, List<Predicate<Entity>>> predicates) {
        if (!Hooks.nativeOptions || !option.equals("tag") && !option.equals("type") && !option.equals("scores")) {
            return modifier;
        }
        return parser -> {
            List<Predicate<Entity>> list = predicates.apply(parser);
            int before = list.size();
            int start = parser.getReader().getCursor();
            modifier.handle(parser);
            if (list.size() != before + 1) return;
            Predicate<Entity> added = list.get(before);
            if (!isLambdaOf(added, EntitySelectorOptions.class)) return;
            String argument = parser.getReader().getString()
                    .substring(start, parser.getReader().getCursor()).strip();
            list.set(before, gate(option, argument, added));
        };
    }

    private static Gate gate(String option, String argument, Predicate<Entity> test) {
        String tag = null;
        TagKey<EntityType<?>> types = null;
        List<String> objectives = null;
        switch (option) {
            case "tag" -> {
                // "tag=" matches the untagged, "tag=!x" everything without x: neither has an absence proof.
                if (!argument.isEmpty() && argument.charAt(0) != '!') tag = argument;
            }
            case "type" -> {
                if (argument.startsWith("#")) {
                    types = TagKey.create(Registries.ENTITY_TYPE, Identifier.parse(argument.substring(1).strip()));
                }
            }
            default -> {
                List<String> names = new ArrayList<>();
                for (String entry : argument.split(",")) {
                    int equals = entry.indexOf('=');
                    if (equals >= 0) names.add(entry.substring(0, equals).replace("{", "").strip());
                }
                if (!names.isEmpty()) objectives = names;
            }
        }
        return new Gate(test, tag, types, objectives);
    }

    private static boolean isLambdaOf(Predicate<Entity> predicate, Class<?> owner) {
        return predicate.getClass().getName().startsWith(owner.getName() + "$$Lambda");
    }

    /**
     * True when no entity can pass {@code predicates}.
     *
     * @param scoreboard the scoreboard to ask, or {@code null} to skip score proofs: asking walks
     *                   every score holder, which only pays for itself before a whole-level scan.
     */
    public static boolean matchesNothing(List<Predicate<Entity>> predicates, Scoreboard scoreboard) {
        // A transformed lambda can keep its vanilla owner and name but accept different entities.
        if (!Hooks.nativeOptions) return false;
        for (int i = 0, size = predicates.size(); i < size; i++) {
            if (!(predicates.get(i) instanceof Gate gate)) return false;
            if (gate.tag != null && !untrackedTags && CrowdSpatialTransform.nativeTagAccess()
                    && neverTagged(gate.tag)) return true;
            if (gate.objectives != null) {
                if (!Hooks.nativeScores) return false;
                if (scoreboard != null && gate.noScores(scoreboard)) return true;
            }
            if (gate.types != null && !Hooks.nativeTypeTags) return false;
        }
        return false;
    }

    /** The entity type tag every match must carry, or {@code null}. */
    public static TagKey<EntityType<?>> requiredTypes(List<Predicate<Entity>> predicates) {
        if (!Hooks.nativeOptions || !Hooks.nativeTypeTags) return null;
        for (int i = 0, size = predicates.size(); i < size; i++) {
            if (!(predicates.get(i) instanceof Gate gate)) return null;
            if (gate.objectives != null && !Hooks.nativeScores) return null;
            if (gate.types != null) return gate.types;
        }
        return null;
    }
}

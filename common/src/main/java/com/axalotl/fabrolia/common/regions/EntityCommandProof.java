package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongPredicate;

/**
 * A command-block command whose only world access is a bounded set of non-living entities in the
 * core cells of its own island runs inline on the island coordinator, like {@code setblock} and
 * {@code summon} ({@link IslandCommands#isIslandLocal}), instead of on Main under the all-island
 * fence. The block's envelope (once-per-tick guard, success count, comparator, chain) is the same
 * vanilla body either way; the world effects read the island's L instead of W, as for every inline
 * root.
 *
 * <p>Static proof, on vanilla's own parse ({@link Commands#parseBox()}, the parse
 * {@code performPrefixedCommand} runs): one executable stage {@code kill <targets>}; the selector is
 * {@code @e} or {@code @n} with exactly one positive {@code type} from {@link #TYPES}, a bounding box
 * ({@code distance=..r} or {@code dx/dy/dz}), no name, UUID or self target, and only the options of
 * {@link #OPTIONS}. The parse is cached per command text and parse box (a reload replaces the box).
 *
 * <p>Per execution, before vanilla's dispatch (whose exception handler would turn a later abort into
 * a failed command with partial effects): every chunk column of the selector's absolute box,
 * widened by vanilla's section search margin, lies in a core cell of the island; the selector is
 * resolved once and every selected entity's riding tree holds no player (riders tick elsewhere) and
 * stands in core cells. Vanilla resolves the selector again in the body; the island owns the whole
 * read set, so both resolutions see the same entities. Anything else routes as before.
 *
 * <p>The feedback text names the target with its team format ({@code Entity.getDisplayName}); the
 * team map is a concurrent map ({@code ScoreboardMixin}) and {@code team} changes run on Main under
 * the fence, as for every island entity that reads its team.
 */
final class EntityCommandProof {

    private EntityCommandProof() {}

    /** Command-block commands run inline by this proof. */
    static final LongAdder INLINE = new LongAdder();
    /** Proven commands routed because their selection left the core cells or carried a player. */
    static final LongAdder SELECTION_ROUTED = new LongAdder();

    /**
     * Non-living types whose {@code kill} is {@code Entity.kill}: {@code remove(KILLED)} plus one
     * {@code ENTITY_DIE} game event, no death handling, loot or level-global state. Living types
     * reach raids, POI, gossip, boss bars and kill credit on death; each needs its own audit.
     */
    static final Set<Identifier> TYPES = Set.of(
            Identifier.withDefaultNamespace("marker"),
            Identifier.withDefaultNamespace("item"),
            Identifier.withDefaultNamespace("experience_orb"),
            Identifier.withDefaultNamespace("block_display"),
            Identifier.withDefaultNamespace("item_display"),
            Identifier.withDefaultNamespace("text_display"),
            Identifier.withDefaultNamespace("interaction"),
            Identifier.withDefaultNamespace("area_effect_cloud"));

    /**
     * Selector options that read only the candidate entity, its position or the result order.
     * {@code scores}, {@code team}, {@code predicate}, {@code nbt}, {@code advancements},
     * {@code level} and {@code gamemode} read other state; {@code sort=random} draws a shuffle
     * that differs between the check and the body.
     */
    static final Set<String> OPTIONS = Set.of("type", "tag", "name", "distance", "x", "y", "z",
            "dx", "dy", "dz", "limit", "sort", "x_rotation", "y_rotation");

    /** {@code EntitySectionStorage.forEachAccessibleNonEmptySection} widens the box by 2 blocks in x and z. */
    static final double SEARCH_MARGIN = 2.0;

    private static final int CACHE_LIMIT = 4096;
    /** Chunk columns per axis beyond which the box check gives up (four 8-chunk cells). */
    static final int MAX_COLUMN_SPAN = 32;
    private static final Object UNPROVABLE = new Object();

    /** The proven form: {@code kill <targets>}. */
    record Shape(EntitySelector targets) {}

    private record Cache(ParseBox box, ConcurrentHashMap<String, Object> shapes) {}

    private static volatile Cache cache;

    private static final Field POSITION;
    private static final Field AABB_FIELD;
    private static final Field TYPE;
    private static final Field PLAYER_NAME;
    private static final Field ENTITY_UUID;
    private static final Method ABSOLUTE_AABB;

    static {
        try {
            POSITION = field("position");
            AABB_FIELD = field("aabb");
            TYPE = field("type");
            PLAYER_NAME = field("playerName");
            ENTITY_UUID = field("entityUUID");
            ABSOLUTE_AABB = EntitySelector.class.getDeclaredMethod("getAbsoluteAabb", Vec3.class);
            ABSOLUTE_AABB.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field f = EntitySelector.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /** Cheap text filter before any parse. */
    static boolean mayMatch(String command) {
        String t = Commands.trimOptionalPrefix(command);
        return t.startsWith("kill ") && t.indexOf('@') >= 0;
    }

    /**
     * On the island coordinator, from {@link IslandCommands#routeCommandBlock}: runs the envelope
     * inline and returns its result when the command is proven local, else null (route).
     */
    static Boolean tryInline(String command, CommandSourceStack source, ServerLevel level,
                             RegionizedServer rs, IslandRegistry.PIsland owner, BooleanSupplier original) {
        if (!mayMatch(command)) return null;
        Commands commands = level.getServer().getCommands();
        if (commands == null) return null;
        Shape shape = shapeOf(commands.parseBox(), command, source);
        if (shape == null) return null;
        ThreadedRegionizer reg = rs.regionizer();
        LongPredicate coreCell = cell -> owner.cells.contains(cell);
        if (!selectionLocal(shape.targets(), source, reg.grid, coreCell)) {
            SELECTION_ROUTED.increment();
            return null;
        }
        return RegionScheduler.callSuccessBooleanIfHealthy(() -> {
            INLINE.increment();
            return original.getAsBoolean();
        });
    }

    /** The cached proof of {@code command}, or null when it is not of a proven form. */
    static Shape shapeOf(ParseBox box, String command, CommandSourceStack source) {
        Cache c = cache;
        if (c == null || c.box() != box) {
            c = new Cache(box, new ConcurrentHashMap<>());
            cache = c;
        }
        Object hit = c.shapes().get(command);
        if (hit == null) {
            Shape parsed = parse(box, command, ParseContext.of(source));
            hit = parsed != null ? parsed : UNPROVABLE;
            if (c.shapes().size() >= CACHE_LIMIT) c.shapes().clear();
            c.shapes().put(command, hit);
        }
        return hit instanceof Shape s ? s : null;
    }

    /** Uncached proof: vanilla's parse, then the shape rules of the class comment. */
    static Shape parse(ParseBox box, String command, ParseContext context) {
        ContextChain<CommandSourceStack> chain;
        try {
            chain = box.parse(Commands.trimOptionalPrefix(command), context).unpack();
        } catch (CommandSyntaxException e) {
            return null;   // vanilla fails the same way on either path; keep it routed
        }
        List<FunctionIR.Stage> stages = FunctionIR.stagesOf(chain);
        if (stages.size() != 1) return null;
        FunctionIR.Stage stage = stages.getFirst();
        List<FunctionIR.Node> nodes = stage.nodes();
        if (!stage.executable() || stage.forked() || nodes.size() != 2
                || !nodes.get(0).literal() || !"kill".equals(nodes.get(0).name())) {
            return null;
        }
        FunctionIR.Node targets = nodes.get(1);
        if (targets.literal() || !"targets".equals(targets.name())) return null;
        EntitySelector selector = FunctionIR.selectorOf(targets);
        if (selector == null || !boundedNonLiving(selector, targets.text())) return null;
        return new Shape(selector);
    }

    /** Selector rules: kind, options, type, box, no name/UUID/self target. */
    static boolean boundedNonLiving(EntitySelector selector, String text) {
        FunctionSelectorOptions opts;
        try {
            opts = FunctionSelectorOptions.parse(text);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (opts.kind() != 'e' && opts.kind() != 'n') return false;
        int types = 0;
        for (FunctionSelectorOptions.Option o : opts.options()) {
            if (!OPTIONS.contains(o.key())) return false;
            switch (o.key()) {
                case "type" -> {
                    if (o.negated() || o.value().startsWith("#")) return false;
                    types++;
                }
                case "sort" -> {
                    if (o.negated() || "random".equals(o.value())) return false;
                }
                default -> { }
            }
        }
        if (types != 1) return false;
        try {
            if (!selector.includesEntities() || selector.isSelfSelector() || !selector.isWorldLimited()
                    || PLAYER_NAME.get(selector) != null || ENTITY_UUID.get(selector) != null
                    || AABB_FIELD.get(selector) == null) {
                return false;
            }
            if (!(TYPE.get(selector) instanceof EntityType<?> type)) return false;
            return TYPES.contains(BuiltInRegistries.ENTITY_TYPE.getKey(type));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("EntitySelector fields not readable", e);
        }
    }

    /**
     * Per execution: the widened search box lies in core cells, and every selected entity's riding
     * tree holds no player and stands in core cells.
     */
    static boolean selectionLocal(EntitySelector selector, CommandSourceStack source, RegionGrid grid,
                                  LongPredicate coreCell) {
        AABB box = absoluteBox(selector, source);
        if (!columnsInCore(box, grid, coreCell)) return false;
        List<? extends Entity> selected;
        try {
            selected = selector.findEntities(source);
        } catch (CommandSyntaxException e) {
            return false;
        }
        for (Entity entity : selected) {
            Entity root = entity.getRootVehicle();
            if (!treeMemberLocal(root, grid, coreCell)) return false;
            for (Entity passenger : root.getIndirectPassengers()) {
                if (!treeMemberLocal(passenger, grid, coreCell)) return false;
            }
        }
        return true;
    }

    private static boolean treeMemberLocal(Entity member, RegionGrid grid, LongPredicate coreCell) {
        if (member instanceof Player) return false;
        return coreCell.test(grid.keyFor(SectionPos.blockToSectionCoord(member.getBlockX()),
                SectionPos.blockToSectionCoord(member.getBlockZ())));
    }

    /** Vanilla's absolute box of this source: {@code getAbsoluteAabb(position.apply(sourcePos))}. */
    @SuppressWarnings("unchecked")
    static AABB absoluteBox(EntitySelector selector, CommandSourceStack source) {
        try {
            Vec3 pos = ((Function<Vec3, Vec3>) POSITION.get(selector)).apply(source.getPosition());
            return (AABB) ABSOLUTE_AABB.invoke(selector, pos);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("EntitySelector box not readable", e);
        }
    }

    /** Every chunk column the section search visits for {@code box} lies in a core cell. */
    static boolean columnsInCore(AABB box, RegionGrid grid, LongPredicate coreCell) {
        int minX = SectionPos.posToSectionCoord(box.minX - SEARCH_MARGIN);
        int maxX = SectionPos.posToSectionCoord(box.maxX + SEARCH_MARGIN);
        int minZ = SectionPos.posToSectionCoord(box.minZ - SEARCH_MARGIN);
        int maxZ = SectionPos.posToSectionCoord(box.maxZ + SEARCH_MARGIN);
        // A box wider than a few cells cannot lie in one island's core; do not walk it.
        if (maxX - minX > MAX_COLUMN_SPAN || maxZ - minZ > MAX_COLUMN_SPAN) return false;
        for (int cx = minX; cx <= maxX; cx++) {
            for (int cz = minZ; cz <= maxZ; cz++) {
                if (!coreCell.test(grid.keyFor(cx, cz))) return false;
            }
        }
        return true;
    }
}

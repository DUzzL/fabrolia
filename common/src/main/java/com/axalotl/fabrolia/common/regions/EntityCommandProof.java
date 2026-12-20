package com.axalotl.fabrolia.common.regions;

import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.core.BlockPos;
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
import java.util.ArrayList;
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
 * {@code performPrefixedCommand} runs): {@code kill <targets>} or {@code tp|teleport <targets>
 * <location> [<rotation>]}, alone or after an {@code execute} chain of {@code positioned <pos>} and
 * {@code if|unless block <pos> <predicate>} ending in {@code run}; the selector is
 * {@code @e} or {@code @n} with exactly one positive {@code type} from {@link #TYPES}, a bounding box
 * ({@code distance=..r} or {@code dx/dy/dz}), no name, UUID or self target, and only the options of
 * {@link #OPTIONS}. The parse is cached per command text and parse box (a reload replaces the box).
 *
 * <p>Per execution, before vanilla's dispatch (whose exception handler would turn a later abort into
 * a failed command with partial effects): the chain's positions are applied as vanilla applies them;
 * every tested block and the teleport destination lie in a core cell of the island (the destination
 * with {@link #DESTINATION_REACH}); every chunk column of the selector's absolute box,
 * widened by vanilla's section search margin, lies in a core cell of the island; the selector is
 * resolved once and every member of each selected entity's riding tree is of a type from
 * {@link #TYPES} (no player, whose tick runs elsewhere, and no other type whose ride, removal or move
 * overrides were not audited: {@code kill} dismounts riders, {@code tp} carries them) and stands in
 * core cells. Vanilla resolves the selector again in the body; the island owns the whole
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
    /** Proven commands routed because a tested block, the destination or the selection left the core
     *  cells, or a selected riding tree held a type outside {@link #TYPES}. */
    static final LongAdder SELECTION_ROUTED = new LongAdder();

    /**
     * Non-living types whose {@code kill} is {@code Entity.kill}: {@code remove(KILLED)} plus one
     * {@code ENTITY_DIE} game event, no death handling, loot or level-global state; and whose
     * teleport is {@code Entity}'s (the item merges with neighbouring items afterwards, the display
     * updates its culling box). Living types reach raids, POI, gossip, boss bars and kill credit on
     * death; each needs its own audit.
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
    /**
     * Blocks around a teleport landing that the move reaches besides the search margin: an item
     * merges with items within half its width plus 0.5 ({@code ItemEntity.mergeWithNeighbours}, a
     * search that adds {@link #SEARCH_MARGIN}). Each passenger has its own landing
     * ({@link #landsInCore}).
     */
    static final double DESTINATION_REACH = 1.0;

    /** Chunk columns per axis beyond which the box check gives up (four 8-chunk cells). */
    static final int MAX_COLUMN_SPAN = 32;
    private static final Object UNPROVABLE = new Object();

    /**
     * The proven form: the {@code execute} steps in order, the targets, and the teleport location
     * ({@code null} for {@code kill}).
     */
    record Shape(List<Step> steps, EntitySelector targets, Coordinates destination) {}

    /** One {@code execute} step: {@code positioned <pos>} ({@code moves}) or {@code if|unless block <pos>}. */
    record Step(boolean moves, Coordinates pos) {}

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

    /** Cheap text filter before any parse: a proven root and an {@code @e[}/{@code @n[} selector (the box needs options). */
    static boolean mayMatch(String command) {
        String t = Commands.trimOptionalPrefix(command);
        return (t.contains("@e[") || t.contains("@n[")) && (t.startsWith("kill ") || t.startsWith("tp ")
                || t.startsWith("teleport ") || t.startsWith("execute "));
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
        CommandSourceStack target = positionsLocal(shape, source, reg.grid, coreCell);
        if (target == null || !selectionLocal(shape.targets(), target, reg.grid, coreCell,
                shape.destination() == null ? null : shape.destination().getPosition(target))) {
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
        if (stages.isEmpty()) return null;
        List<Step> steps = new ArrayList<>();
        int next = 0;
        if (isLiteral(stages.getFirst().nodes(), 0, "execute")) {
            boolean ran = false;
            while (!ran && next < stages.size()) {
                FunctionIR.Stage stage = stages.get(next);
                if (stage.executable()) return null;   // execute without run, or a terminal condition
                List<FunctionIR.Node> nodes = stage.nodes();
                List<FunctionIR.Node> modifier = nodes.subList(next == 0 ? 1 : 0, nodes.size());
                next++;
                if (modifier.isEmpty()) continue;
                if (modifier.size() == 1 && isLiteral(modifier, 0, "run")) {
                    ran = true;
                    continue;
                }
                Step step = step(modifier, stage.forked());
                if (step == null) return null;
                steps.add(step);
            }
            if (!ran) return null;
        }
        return root(stages.subList(next, stages.size()), steps);
    }

    /** {@code positioned <pos>} or {@code if|unless block <pos> <predicate>}; anything else null. */
    private static Step step(List<FunctionIR.Node> m, boolean forked) {
        if (m.size() == 2 && !forked && isLiteral(m, 0, "positioned")
                && coordinates(m.get(1), "pos") != null) {
            return new Step(true, coordinates(m.get(1), "pos"));
        }
        if (m.size() == 4 && (isLiteral(m, 0, "if") || isLiteral(m, 0, "unless")) && isLiteral(m, 1, "block")
                && coordinates(m.get(2), "pos") != null
                && !m.get(3).literal() && "block".equals(m.get(3).name())) {
            return new Step(false, coordinates(m.get(2), "pos"));
        }
        return null;
    }

    /**
     * {@code kill <targets>}, {@code teleport <targets> <location> [<rotation>]} (one stage), or the
     * {@code tp} redirect (a literal stage, then the arguments).
     */
    private static Shape root(List<FunctionIR.Stage> stages, List<Step> steps) {
        List<FunctionIR.Node> args;
        boolean kill;
        if (stages.size() == 1) {
            FunctionIR.Stage stage = stages.getFirst();
            if (!stage.executable() || stage.forked()) return null;
            List<FunctionIR.Node> nodes = stage.nodes();
            kill = isLiteral(nodes, 0, "kill");
            if (!kill && !isLiteral(nodes, 0, "teleport")) return null;
            args = nodes.subList(1, nodes.size());
        } else if (stages.size() == 2) {
            FunctionIR.Stage literal = stages.get(0);
            FunctionIR.Stage stage = stages.get(1);
            if (literal.executable() || literal.forked() || literal.nodes().size() != 1
                    || !isLiteral(literal.nodes(), 0, "tp") || !stage.executable() || stage.forked()) {
                return null;
            }
            kill = false;
            args = stage.nodes();
        } else {
            return null;
        }
        if (args.isEmpty() || args.getFirst().literal() || !"targets".equals(args.getFirst().name())) return null;
        FunctionIR.Node targets = args.getFirst();
        Coordinates destination = null;
        if (kill) {
            if (args.size() != 1) return null;
        } else {
            // location form only: no entity destination, no facing
            if (args.size() < 2 || args.size() > 3) return null;
            destination = coordinates(args.get(1), "location");
            if (destination == null || (args.size() == 3 && coordinates(args.get(2), "rotation") == null)) {
                return null;
            }
        }
        EntitySelector selector = FunctionIR.selectorOf(targets);
        if (selector == null || !boundedNonLiving(selector, targets.text())) return null;
        return new Shape(List.copyOf(steps), selector, destination);
    }

    private static boolean isLiteral(List<FunctionIR.Node> nodes, int i, String name) {
        return nodes.size() > i && nodes.get(i).literal() && name.equals(nodes.get(i).name());
    }

    private static Coordinates coordinates(FunctionIR.Node node, String name) {
        return !node.literal() && name.equals(node.name()) && node.value() instanceof Coordinates c ? c : null;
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
     * Per execution, the chain's positions: applies each {@code positioned} as vanilla does
     * ({@code withPosition(...).withAnchor(FEET)}), and requires every tested block and the teleport
     * destination (widened by {@link #DESTINATION_REACH} and the search margin) to lie in core cells.
     * Returns the source the root command runs with, or null when a position leaves the core.
     */
    static CommandSourceStack positionsLocal(Shape shape, CommandSourceStack source, RegionGrid grid,
                                             LongPredicate coreCell) {
        CommandSourceStack s = source;
        for (Step step : shape.steps()) {
            if (step.moves()) {
                s = s.withPosition(step.pos().getPosition(s)).withAnchor(EntityAnchorArgument.Anchor.FEET);
            } else {
                BlockPos tested = step.pos().getBlockPos(s);
                if (!coreCell.test(grid.keyFor(SectionPos.blockToSectionCoord(tested.getX()),
                        SectionPos.blockToSectionCoord(tested.getZ())))) {
                    return null;
                }
            }
        }
        if (shape.destination() != null) {
            Vec3 d = shape.destination().getPosition(s);
            AABB reach = new AABB(d, d).inflate(DESTINATION_REACH, 0.0, DESTINATION_REACH);
            if (!columnsInCore(reach, grid, coreCell)) return null;
        }
        return s;
    }

    /**
     * Per execution: the widened search box lies in core cells, and every member of each selected
     * entity's riding tree is of a type from {@link #TYPES} and stands in core cells. For a teleport
     * to {@code destination}, every passenger of a selected entity also lands in core cells.
     */
    static boolean selectionLocal(EntitySelector selector, CommandSourceStack source, RegionGrid grid,
                                  LongPredicate coreCell, Vec3 destination) {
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
            if (destination == null) continue;
            for (Entity passenger : entity.getIndirectPassengers()) {
                if (!landsInCore(destination, entity.position(), passenger.position(), grid, coreCell)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * A teleport carries each passenger of the moved entity along at its offset from that entity
     * ({@code Entity.calculatePassengerTransition}). A passenger mounted this tick ({@code /ride}
     * does not position it) can stand far from its vehicle until the entity phase, so its landing
     * is not the destination.
     */
    static boolean landsInCore(Vec3 destination, Vec3 moved, Vec3 passenger, RegionGrid grid,
                               LongPredicate coreCell) {
        Vec3 landing = destination.add(passenger.subtract(moved));
        return columnsInCore(new AABB(landing, landing).inflate(DESTINATION_REACH, 0.0, DESTINATION_REACH),
                grid, coreCell);
    }

    private static boolean treeMemberLocal(Entity member, RegionGrid grid, LongPredicate coreCell) {
        if (member instanceof Player || !TYPES.contains(BuiltInRegistries.ENTITY_TYPE.getKey(member.getType()))) {
            return false;
        }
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

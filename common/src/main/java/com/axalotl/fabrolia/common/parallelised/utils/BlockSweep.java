package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Position;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Vanilla's block walks around a moving mob, without what they allocate and without the cells that
 * cannot contribute: {@code Entity.collide}'s {@code BlockCollisions} pass,
 * {@code findSupportingBlock} and the inside-block pass.
 *
 * <p>The colliders are those of vanilla's iterator, in its order. A full cube is kept as its cell
 * and resolved with the arithmetic of {@code VoxelShape.collideX} on a moved {@code Shapes.block()};
 * every other shape is asked of the block and resolved by vanilla's own code. The outer layer of
 * the walk only admits blocks with a large collision shape or a moving piston, so it is not read
 * in a section whose palette holds neither. Nothing survives a call.
 *
 * <p>Anything unexpected declines and leaves the whole query to vanilla: a chunk that is not a
 * loaded {@code LevelChunk}, entity colliders, the world border, a foreign mixin on a method that
 * is bypassed here, or Lithium.
 */
public final class BlockSweep {
    private static final int UNRESOLVED = 0;
    /** All air, or outside the build height. */
    private static final int EMPTY = 1;
    /** Only the walk's inner cells can contribute. */
    static final int INNER = 2;
    /** The outer layer must be read too. */
    static final int OUTER = 3;
    private static final int DECLINE = 4;
    private static final int MAX_SECTIONS = 8;
    private static final int MAX_INSIDE_CELLS = 64;

    /** A null state is a torn read; read the cell and let the walk see it, as vanilla does. */
    static final Predicate<BlockState> REACHES_OUT = state -> state == null
            || state.hasLargeCollisionShape() || state.is(Blocks.MOVING_PISTON);

    private static final ThreadLocal<Sweep> SWEEPS = ThreadLocal.withInitial(Sweep::new);

    private BlockSweep() {}

    /** The sections of a chunk column, or null to leave the query to vanilla. */
    @FunctionalInterface
    interface Columns {
        LevelChunkSection @Nullable [] column(int chunkX, int chunkZ);
    }

    /** One thread's colliders of the running query. */
    static final class Sweep implements Columns {
        private final LevelChunkSection[] sections = new LevelChunkSection[MAX_SECTIONS];
        private final int[] kinds = new int[MAX_SECTIONS];
        private int[] cells = new int[48];
        private VoxelShape[] shapes = new VoxelShape[16];
        private int count;
        private Level level;
        private boolean busy;

        @Override
        public LevelChunkSection @Nullable [] column(int chunkX, int chunkZ) {
            BlockGetter chunk = level.getChunkForCollisions(chunkX, chunkZ);
            return chunk != null && chunk.getClass() == LevelChunk.class ? ((LevelChunk) chunk).getSections() : null;
        }

        /** {@code shape} is null for a full cube. */
        private void add(int x, int y, int z, @Nullable VoxelShape shape) {
            if (count == shapes.length) {
                shapes = Arrays.copyOf(shapes, count * 2);
                cells = Arrays.copyOf(cells, count * 6);
            }
            cells[count * 3] = x;
            cells[count * 3 + 1] = y;
            cells[count * 3 + 2] = z;
            shapes[count++] = shape;
        }

        int count() {
            return count;
        }

        private void release() {
            Arrays.fill(shapes, 0, count, null);
            Arrays.fill(sections, null);
            count = 0;
            level = null;
            busy = false;
        }
    }

    /** Vanilla {@code Entity.collideBoundingBox}, or null to run it. */
    public static @Nullable Vec3 collide(Entity source, Vec3 movement, AABB box, Level level,
                                         List<VoxelShape> entityColliders) {
        if (!entityColliders.isEmpty() || !applies(source, level)) return null;
        AABB area = box.expandTowards(movement);
        if (level.getWorldBorder().isInsideCloseToBorder(source, area)) return null;
        Sweep sweep = SWEEPS.get();
        if (sweep.busy) return null;
        sweep.busy = true;
        sweep.level = level;
        try {
            return gather(sweep, sweep, level.getMinSectionY(), level, source, null, area)
                    ? resolve(sweep, movement, box) : null;
        } finally {
            sweep.release();
        }
    }

    /** Vanilla {@code Level.findSupportingBlock}, or null to run it. */
    public static @Nullable Optional<BlockPos> findSupportingBlock(Level level, Entity source, AABB box) {
        if (!applies(source, level)) return null;
        Sweep sweep = SWEEPS.get();
        if (sweep.busy) return null;
        sweep.busy = true;
        sweep.level = level;
        try {
            return gather(sweep, sweep, level.getMinSectionY(), level, source, null, box)
                    ? supporting(sweep, source.position()) : null;
        } finally {
            sweep.release();
        }
    }

    private static boolean applies(Entity source, Level level) {
        return source instanceof Mob && level.getClass() == ServerLevel.class
                && !FabroliaConfig.disabled && Rules.COLLISIONS;
    }

    /**
     * {@code new BlockCollisions<>(level, source, box, false, ...)}: the same cells in the same
     * order and the same tests. The context is built only when a block has to be asked for its
     * shape.
     */
    static boolean gather(Sweep sweep, Columns columns, int minSectionY, CollisionGetter level,
                          @Nullable Entity source, @Nullable CollisionContext context, AABB box) {
        int x0 = Mth.floor(box.minX - 1.0E-7) - 1;
        int x1 = Mth.floor(box.maxX + 1.0E-7) + 1;
        int y0 = Mth.floor(box.minY - 1.0E-7) - 1;
        int y1 = Mth.floor(box.maxY + 1.0E-7) + 1;
        int z0 = Mth.floor(box.minZ - 1.0E-7) - 1;
        int z1 = Mth.floor(box.maxZ + 1.0E-7) + 1;
        int sx = x0 >> 4, sy = y0 >> 4, sz = z0 >> 4;
        int nx = (x1 >> 4) - sx + 1, ny = (y1 >> 4) - sy + 1, nz = (z1 >> 4) - sz + 1;
        if (nx > MAX_SECTIONS || ny > MAX_SECTIONS || nz > MAX_SECTIONS || nx * ny * nz > MAX_SECTIONS) return false;
        int[] kinds = sweep.kinds;
        Arrays.fill(kinds, UNRESOLVED);
        BlockPos.MutableBlockPos pos = null;
        VoxelShape entityShape = null;
        for (int z = z0; z <= z1; z++) {
            int zEdge = z == z0 || z == z1 ? 1 : 0;
            for (int y = y0; y <= y1; y++) {
                int yzEdge = zEdge + (y == y0 || y == y1 ? 1 : 0);
                int row = (((z >> 4) - sz) + ((y >> 4) - sy) * nz) * nx - sx;
                for (int x = x0; x <= x1; x++) {
                    int type = yzEdge + (x == x0 || x == x1 ? 1 : 0);
                    if (type == 3) continue;
                    int slot = row + (x >> 4);
                    int kind = kinds[slot];
                    if (kind == UNRESOLVED) {
                        kind = resolveSection(sweep, slot, columns, x >> 4, (y >> 4) - minSectionY, z >> 4);
                        if (kind == DECLINE) return false;
                    }
                    if (kind == EMPTY || type != 0 && kind != OUTER) continue;
                    BlockState state = sweep.sections[slot].getBlockState(x & 15, y & 15, z & 15);
                    if (type == 1 && !state.hasLargeCollisionShape()) continue;
                    if (type == 2 && !state.is(Blocks.MOVING_PISTON)) continue;
                    Block block = state.getBlock();
                    if (block.getClass() == AirBlock.class) continue;
                    if (Classes.PLAIN_SHAPE.get(block.getClass())) {
                        // Both shape methods are BlockBehaviour's: a constant cube, or nothing.
                        VoxelShape constant = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                        if (constant == Shapes.empty()) continue;
                        if (constant == Shapes.block()) {
                            if (box.intersects(x, y, z, x + 1.0, y + 1.0, z + 1.0)) sweep.add(x, y, z, null);
                            continue;
                        }
                    }
                    if (context == null) context = CollisionContext.of(source);
                    if (pos == null) pos = new BlockPos.MutableBlockPos();
                    pos.set(x, y, z);
                    VoxelShape shape = context.getCollisionShape(state, level, pos);
                    if (shape == Shapes.block()) {
                        if (box.intersects(x, y, z, x + 1.0, y + 1.0, z + 1.0)) sweep.add(x, y, z, null);
                        continue;
                    }
                    VoxelShape moved = shape.move(pos);
                    if (moved.isEmpty()) continue;
                    if (entityShape == null) entityShape = Shapes.create(box);
                    if (Shapes.joinIsNotEmpty(moved, entityShape, BooleanOp.AND)) sweep.add(x, y, z, moved);
                }
            }
        }
        return true;
    }

    private static int resolveSection(Sweep sweep, int slot, Columns columns, int chunkX, int index, int chunkZ) {
        LevelChunkSection[] column = columns.column(chunkX, chunkZ);
        if (column == null) return DECLINE;
        int kind = EMPTY;
        if (index >= 0 && index < column.length && !column[index].hasOnlyAir()) {
            LevelChunkSection section = column[index];
            sweep.sections[slot] = section;
            kind = reach(section.getStates());
        }
        return sweep.kinds[slot] = kind;
    }

    /** The palette's verdict, remembered until a write into the container can change it. */
    private static int reach(PalettedContainer<BlockState> states) {
        if ((Object) states instanceof WalkTypeCache.Container tracked
                && PathSearchCompatibility.nativeContainerWrites()) {
            int known = tracked.fabrolia$reach();
            if (known == 0) {
                known = states.maybeHas(REACHES_OUT) ? OUTER : INNER;
                tracked.fabrolia$reach(known);
            }
            return known;
        }
        return states.maybeHas(REACHES_OUT) ? OUTER : INNER;
    }

    /** {@code Entity.collideWithShapes} over the gathered colliders. */
    static Vec3 resolve(Sweep sweep, Vec3 movement, AABB box) {
        if (sweep.count == 0) return movement;
        double x = 0.0, y = 0.0, z = 0.0;
        List<Direction.Axis> order = Direction.axisStepOrder(movement);
        for (int i = 0; i < 3; i++) {
            Direction.Axis axis = order.get(i);
            double distance = movement.get(axis);
            if (distance == 0.0) continue;
            double collided = along(sweep, axis, box, x, y, z, distance);
            switch (axis) {
                case X -> x = collided;
                case Y -> y = collided;
                case Z -> z = collided;
            }
        }
        return new Vec3(x, y, z);
    }

    /** {@code Shapes.collide} on {@code box.move(x, y, z)}. */
    private static double along(Sweep sweep, Direction.Axis axis, AABB box, double x, double y, double z,
                                double distance) {
        double minA, maxA, minB, maxB, minC, maxC;
        int a, b, c;
        switch (axis) {
            case X -> {
                minA = box.minX + x; maxA = box.maxX + x; a = 0;
                minB = box.minY + y; maxB = box.maxY + y; b = 1;
                minC = box.minZ + z; maxC = box.maxZ + z; c = 2;
            }
            case Y -> {
                minA = box.minY + y; maxA = box.maxY + y; a = 1;
                minB = box.minX + x; maxB = box.maxX + x; b = 0;
                minC = box.minZ + z; maxC = box.maxZ + z; c = 2;
            }
            default -> {
                minA = box.minZ + z; maxA = box.maxZ + z; a = 2;
                minB = box.minX + x; maxB = box.maxX + x; b = 0;
                minC = box.minY + y; maxC = box.maxY + y; c = 1;
            }
        }
        AABB moving = null;
        int[] cells = sweep.cells;
        for (int i = 0, count = sweep.count; i < count; i++) {
            if (Math.abs(distance) < 1.0E-7) return 0.0;
            VoxelShape shape = sweep.shapes[i];
            if (shape != null) {
                if (moving == null) {
                    moving = new AABB(box.minX + x, box.minY + y, box.minZ + z,
                            box.maxX + x, box.maxY + y, box.maxZ + z);
                }
                distance = shape.collide(axis, moving, distance);
                continue;
            }
            // The moved cube's points are cell and 1.0 + cell, exactly as OffsetDoubleList gives them.
            double lowB = cells[i * 3 + b];
            double lowC = cells[i * 3 + c];
            if (!(minB + 1.0E-7 < 1.0 + lowB) || maxB - 1.0E-7 < lowB
                    || !(minC + 1.0E-7 < 1.0 + lowC) || maxC - 1.0E-7 < lowC) continue;
            double lowA = cells[i * 3 + a];
            if (distance > 0.0) {
                if (maxA - 1.0E-7 < lowA) {
                    double gap = lowA - maxA;
                    if (gap >= -1.0E-7) distance = Math.min(distance, gap);
                }
            } else if (distance < 0.0 && !(minA + 1.0E-7 < 1.0 + lowA)) {
                double gap = 1.0 + lowA - minA;
                if (gap <= 1.0E-7) distance = Math.max(distance, gap);
            }
        }
        return distance;
    }

    /** {@code CollisionGetter.findSupportingBlock}'s choice: nearest, then the greatest position. */
    static Optional<BlockPos> supporting(Sweep sweep, Position position) {
        if (sweep.count == 0) return Optional.empty();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int i = 0; i < sweep.count; i++) {
            pos.set(sweep.cells[i * 3], sweep.cells[i * 3 + 1], sweep.cells[i * 3 + 2]);
            double distance = pos.distToCenterSqr(position);
            if (distance < bestDistance || distance == bestDistance && (best == null || best.compareTo(pos) < 0)) {
                best = pos.immutable();
                bestDistance = distance;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Whether {@link #insideIsNoOp} may answer for this entity at all. */
    public static boolean maySkipInsideBlocks(Entity source) {
        return source instanceof Mob && source.level() instanceof ServerLevel level
                && level.getClass() == ServerLevel.class && !FabroliaConfig.disabled && Rules.INSIDE
                && Classes.PLAIN_ENTITY.get(source.getClass())
                && !level.getServer().debugSubscribers()
                        .hasAnySubscriberFor(DebugSubscriptions.ENTITY_BLOCK_INTERSECTIONS);
    }

    /**
     * Whether vanilla's inside-block pass of one movement can do nothing: every block it could
     * visit is air or has neither an {@code entityInside} nor a fluid. {@code target} is the
     * body's undeflated box at {@code to}. The cells are a superset of vanilla's walk: vanilla
     * deflates that box by 1e-5 and clamps its corner by as much, so the whole box at both ends
     * and between covers it. An unloaded chunk answers false, so vanilla still loads it.
     */
    public static boolean insideIsNoOp(CollisionGetter level, AABB target, Vec3 from, Vec3 to) {
        double dx = from.x - to.x, dy = from.y - to.y, dz = from.z - to.z;
        int x0 = Mth.floor(target.minX + Math.min(dx, 0.0) - 1.0E-6);
        int y0 = Mth.floor(target.minY + Math.min(dy, 0.0) - 1.0E-6);
        int z0 = Mth.floor(target.minZ + Math.min(dz, 0.0) - 1.0E-6);
        int x1 = Mth.floor(target.maxX + Math.max(dx, 0.0) + 1.0E-6);
        int y1 = Mth.floor(target.maxY + Math.max(dy, 0.0) + 1.0E-6);
        int z1 = Mth.floor(target.maxZ + Math.max(dz, 0.0) + 1.0E-6);
        long nx = (long) x1 - x0 + 1, ny = (long) y1 - y0 + 1, nz = (long) z1 - z0 + 1;
        if (nx > MAX_INSIDE_CELLS || ny > MAX_INSIDE_CELLS || nz > MAX_INSIDE_CELLS
                || nx * ny * nz > MAX_INSIDE_CELLS) return false;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                if (level.getChunkForCollisions(x >> 4, z >> 4) == null) return false;
                for (int y = y0; y <= y1; y++) {
                    BlockState state = level.getBlockState(pos.set(x, y, z));
                    if (state.isAir()) continue;
                    if (!Classes.PLAIN_INSIDE.get(state.getBlock().getClass()) || !state.getFluidState().isEmpty()
                            || state.is(BlockTags.FALL_DAMAGE_RESETTING)) return false;
                }
            }
        }
        return true;
    }

    /** Which vanilla defaults a class keeps. */
    private static final class Classes {
        static final ClassValue<Boolean> PLAIN_SHAPE = inherits(BlockBehaviour.class,
                new Method("getCollisionShape", BlockState.class, BlockGetter.class, BlockPos.class,
                        CollisionContext.class),
                new Method("getShape", BlockState.class, BlockGetter.class, BlockPos.class, CollisionContext.class));
        static final ClassValue<Boolean> PLAIN_INSIDE = inherits(BlockBehaviour.class,
                new Method("entityInside", BlockState.class, Level.class, BlockPos.class, Entity.class,
                        InsideBlockEffectApplier.class, boolean.class));
        static final ClassValue<Boolean> PLAIN_ENTITY = inherits(Entity.class,
                new Method("onInsideBlock", BlockState.class, BooleanSupplier.class));

        private record Method(String name, Class<?>... parameters) {}

        /** True when no class below {@code root} declares any of the methods. */
        private static ClassValue<Boolean> inherits(Class<?> root, Method... methods) {
            return new ClassValue<>() {
                @Override
                protected Boolean computeValue(Class<?> type) {
                    for (Class<?> current = type; current != root; current = current.getSuperclass()) {
                        if (current == null) return false;
                        for (Method method : methods) {
                            try {
                                current.getDeclaredMethod(method.name, method.parameters);
                                return false;
                            } catch (NoSuchMethodException inherited) {
                                // Look further up.
                            } catch (LinkageError | SecurityException unknown) {
                                return false;
                            }
                        }
                    }
                    return true;
                }
            };
        }
    }

    /**
     * Read on the first query: the class literals load every target, so its foreign mixins are
     * known. Lithium replaces parts of these walks itself.
     */
    private static final class Rules {
        static final boolean COLLISIONS;
        static final boolean INSIDE;

        static {
            boolean lithium = PlatformUtils.isModLoaded("lithium");
            String[] queries = {"findSupportingBlock", "getBlockCollisions", "getChunkForCollisions"};
            COLLISIONS = !lithium
                    && untouched(Entity.class, "collideBoundingBox", "collectColliders", "collideWithShapes")
                    && untouched(BlockCollisions.class, "<init>", "computeNext")
                    && untouched(CollisionGetter.class, queries)
                    && untouched(Level.class, queries)
                    && untouched(ServerLevel.class, queries)
                    && untouched(CollisionContext.class, "getCollisionShape")
                    && untouched(EntityCollisionContext.class, "getCollisionShape")
                    && untouched(BlockBehaviour.BlockStateBase.class, "getCollisionShape", "hasLargeCollisionShape")
                    && untouched(BlockBehaviour.class, "getCollisionShape", "getShape")
                    && untouched(Block.class, "getCollisionShape", "getShape")
                    && untouched(LevelChunk.class, "getBlockState")
                    && untouched(Shapes.class, "collide", "joinIsNotEmpty")
                    && untouched(VoxelShape.class, "collide", "findIndex");
            INSIDE = !lithium
                    && untouched(Entity.class, "checkInsideBlocks", "onInsideBlock")
                    && untouched(LivingEntity.class, "checkInsideBlocks", "onInsideBlock")
                    && untouched(BlockBehaviour.BlockStateBase.class, "entityInside")
                    && untouched(BlockBehaviour.class, "entityInside")
                    && untouched(Block.class, "entityInside");
        }

        private static boolean untouched(Class<?> target, String... methods) {
            return HardColliderIndex.untouched(target.getName(), methods);
        }
    }
}

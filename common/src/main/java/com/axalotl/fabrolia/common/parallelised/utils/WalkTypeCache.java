package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.entity.movement.PathfindingContextAccessor;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.jetbrains.annotations.Nullable;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code WalkNodeEvaluator.getPathTypeStatic} of a position, shared between searches and mobs.
 * Vanilla keeps the answer only for one search; behind it every node reads up to 26 positions.
 *
 * <p>The answer is a function of the 3x3x3 blocks around the position. It is kept per block
 * section (one byte a position) with the stamps of the 27 containers it may read. A write that
 * changes how a block classifies gives its container a new stamp; a search compares the stamps
 * when it first enters a section, and again after any such write.
 *
 * <p>Vanilla computes through a per-position cache that a write without a client update, or a
 * tag reload, leaves stale. A missing answer is therefore computed as vanilla would and also from
 * the blocks alone, and it is kept only when both agree. A kept answer is so always what the
 * blocks say, and a stale one is used once, exactly as vanilla uses it.
 *
 * <p>Only for a mob whose classification is vanilla's function of the block states: a registered
 * Fabric path type provider, Passable Foliage's Leaf Walker (it depends on the mob's height),
 * NeoForge's position hooks and unknown mixins keep the vanilla computation.
 */
public final class WalkTypeCache {
    /** What a block state container carries for the caches derived from its blocks. */
    public interface Container {
        /**
         * Zero until an answer depends on this container; until then writes need no counting.
         * Afterwards a number no other container or earlier state of this one has had.
         */
        long fabrolia$stamp();

        void fabrolia$stamp(long stamp);

        @Nullable Types fabrolia$types();

        void fabrolia$types(@Nullable Types types);

        /** {@link BlockSweep}'s palette verdict; zero while unknown. */
        int fabrolia$reach();

        void fabrolia$reach(int reach);
    }

    /**
     * The answers of one section and the stamps of everything they were computed from. It holds no
     * reference to a neighbour, so an unloaded one is not kept alive.
     */
    public static final class Types {
        private final byte[] types = new byte[4096];
        private final long[] stamps = new long[27];
        private final int epoch;

        private Types(Container[] around, int epoch) {
            this.epoch = epoch;
            for (int i = 0; i < 27; i++) {
                Container container = around[i];
                if (container == null) continue;
                if (container.fabrolia$stamp() == 0) container.fabrolia$stamp(STAMPS.incrementAndGet());
                stamps[i] = container.fabrolia$stamp();
            }
        }

        private boolean current(Container[] now, int epochNow) {
            if (epoch != epochNow) return false;
            for (int i = 0; i < 27; i++) {
                if (stamps[i] != (now[i] == null ? 0 : now[i].fabrolia$stamp())) return false;
            }
            return true;
        }
    }

    private static final PathType[] VALUES = PathType.values();
    private static final ConcurrentHashMap<BlockState, PathType> CLASSES = new ConcurrentHashMap<>();
    private static final ThreadLocal<Session> SESSIONS = ThreadLocal.withInitial(Session::new);
    private static final AtomicLong STAMPS = new AtomicLong();
    private static volatile int writes;
    private static volatile int epoch;

    private WalkTypeCache() {}

    /** The shared answer, or null when the evaluator must compute its own. */
    public static @Nullable PathType lookup(PathfindingContext context, Mob mob, int x, int y, int z) {
        Session session = SESSIONS.get();
        if (session.context != context) session.begin(context, mob);
        return session.columns == null ? null : session.get(context, x, y, z);
    }

    /** One thread's view for the running search: the sections already compared. */
    static final class Session implements BlockSweep.Columns {
        private static final int SECTIONS = 32;
        private final long[] keys = new long[SECTIONS];
        private final Types[] found = new Types[SECTIONS];
        private final Container[] around = new Container[27];
        private PathfindingContext context;
        private Mob mob;
        /** The search's context without vanilla's per-position cache; built at the first miss. */
        PathfindingContext fresh;
        private CollisionGetter level;
        private BlockSweep.Columns columns;
        private int minSectionY;
        private int seen;
        private int size;
        private int next;
        private int last;

        private void begin(PathfindingContext search, Mob searcher) {
            this.context = search;
            this.mob = searcher;
            this.fresh = null;
            CollisionGetter getter = search.level();
            if (FabroliaConfig.disabled || getter.getClass() != PathNavigationRegion.class || !Rules.applies(searcher)) {
                start(null, 0);
                return;
            }
            this.level = getter;
            start(this, getter.getMinY() >> 4);
        }

        void start(BlockSweep.@Nullable Columns source, int minSection) {
            this.columns = source;
            this.minSectionY = minSection;
            this.seen = writes;
            this.size = 0;
            this.next = 0;
            this.last = 0;
            Arrays.fill(found, null);
        }

        @Override
        public LevelChunkSection @Nullable [] column(int chunkX, int chunkZ) {
            BlockGetter chunk = level.getChunkForCollisions(chunkX, chunkZ);
            return chunk != null && chunk.getClass() == LevelChunk.class ? ((LevelChunk) chunk).getSections() : null;
        }

        @Nullable PathType get(PathfindingContext search, int x, int y, int z) {
            if (seen != writes) start(columns, minSectionY);
            Types types = section(x >> 4, y >> 4, z >> 4);
            if (types == null) return null;
            int index = (y & 15) << 8 | (z & 15) << 4 | x & 15;
            int known = types.types[index] & 0xFF;
            if (known != 0) return VALUES[known - 1];
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
            PathType type = WalkNodeEvaluator.getPathTypeStatic(search, pos);
            // Racing searches store the same value; a byte cannot tear.
            if (type == WalkNodeEvaluator.getPathTypeStatic(fresh(), pos)) {
                types.types[index] = (byte) (type.ordinal() + 1);
            }
            return type;
        }

        private PathfindingContext fresh() {
            if (fresh == null) {
                fresh = new PathfindingContext(level, mob);
                ((PathfindingContextAccessor) fresh).fabrolia$cache(null);
            }
            return fresh;
        }

        private @Nullable Types section(int x, int y, int z) {
            long key = SectionPos.asLong(x, y, z);
            if (last < size && keys[last] == key) return found[last];
            for (int i = 0; i < size; i++) {
                if (keys[i] == key) {
                    last = i;
                    return found[i];
                }
            }
            Types types = validate(x, y - minSectionY, z);
            int slot = size < SECTIONS ? size++ : next++ % SECTIONS;
            keys[slot] = key;
            found[slot] = types;
            last = slot;
            return types;
        }

        /** Null when a neighbour chunk is not a loaded one, or the position is outside the world. */
        private @Nullable Types validate(int sectionX, int index, int sectionZ) {
            LevelChunkSection[] home = columns.column(sectionX, sectionZ);
            if (home == null || index < 0 || index >= home.length
                    || !((Object) home[index].getStates() instanceof Container center)) return null;
            Types types = null;
            if (surround(home, sectionX, index, sectionZ)) {
                int now = epoch;
                types = center.fabrolia$types();
                if (types == null || !types.current(around, now)) types = new Types(around, now);
            }
            // A section that cannot be validated keeps nothing.
            center.fabrolia$types(types);
            Arrays.fill(around, null);
            return types;
        }

        private boolean surround(LevelChunkSection[] home, int sectionX, int index, int sectionZ) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    LevelChunkSection[] column = dx == 0 && dz == 0 ? home
                            : columns.column(sectionX + dx, sectionZ + dz);
                    if (column == null) return false;
                    for (int dy = -1; dy <= 1; dy++) {
                        Container container = null;
                        if (index + dy >= 0 && index + dy < column.length) {
                            if (!((Object) column[index + dy].getStates() instanceof Container tracked)) return false;
                            container = tracked;
                        }
                        around[(dx + 1) * 9 + (dz + 1) * 3 + dy + 1] = container;
                    }
                }
            }
            return true;
        }
    }

    /** After a write of one block into a container; {@code previous} may be null if unwatched. */
    public static void written(Container container, @Nullable Object previous, Object value) {
        if (!(value instanceof BlockState state)) return;
        if (container.fabrolia$reach() == BlockSweep.INNER && BlockSweep.REACHES_OUT.test(state)) {
            container.fabrolia$reach(BlockSweep.OUTER);
        }
        if (previous == state || container.fabrolia$stamp() == 0) return;
        if (previous instanceof BlockState old) {
            PathType after = classify(state);
            // Two leaf states may differ for Passable Foliage, which asks the state itself.
            if (classify(old) == after && after != PathType.LEAVES) return;
        }
        invalidate(container);
    }

    /** After a bulk rewrite of a container. */
    public static void rewritten(Container container) {
        container.fabrolia$reach(0);
        if (container.fabrolia$stamp() != 0) invalidate(container);
    }

    private static void invalidate(Container container) {
        container.fabrolia$stamp(STAMPS.incrementAndGet());
        writes++;
    }

    /** Tags or a classification option changed: every answer and class is gone. */
    public static synchronized void reload() {
        CLASSES.clear();
        epoch++;
        writes++;
    }

    static PathType classify(BlockState state) {
        PathType type = CLASSES.get(state);
        if (type == null) {
            type = Classifier.of(state);
            CLASSES.put(state, type);
        }
        return type;
    }

    /** Vanilla's block classification, with every mixin on it, for a state on its own. */
    private static final class Classifier extends WalkNodeEvaluator {
        static PathType of(BlockState state) {
            return getPathTypeFromState(new BlockGetter() {
                @Override public BlockState getBlockState(BlockPos pos) {
                    return pos.equals(BlockPos.ZERO) ? state : Blocks.AIR.defaultBlockState();
                }

                @Override public FluidState getFluidState(BlockPos pos) {
                    return getBlockState(pos).getFluidState();
                }

                @Override public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
                    return null;
                }

                @Override public int getHeight() {
                    return 1;
                }

                @Override public int getMinY() {
                    return 0;
                }
            }, BlockPos.ZERO);
        }
    }

    /** What the installed mods allow. Read on the first search, after every target was transformed. */
    private static final class Rules {
        private static final boolean FABRIC = PlatformUtils.isModLoaded("fabricloader");
        private static final MethodHandle NO_PROVIDERS = find(
                "net.fabricmc.fabric.impl.content.registry.LandPathTypeRegistryImpl", "isEmpty",
                MethodType.methodType(boolean.class));
        private static final boolean FOLIAGE = PlatformUtils.isModLoaded("passablefoliage");
        private static final MethodHandle LEAF_WALKER = find("snownee.passablefoliage.PassableFoliage",
                "hasLeafWalker", MethodType.methodType(boolean.class, LivingEntity.class));
        private static final MethodHandle PLAYER_ONLY = flag("playerOnly");
        private static final MethodHandle MODIFY = flag("modifyPathFinding");
        private static volatile int options = -1;

        static {
            LoggerFactory.getLogger(WalkTypeCache.class).info("Shared walk path types: {}",
                    FABRIC && PathSearchCompatibility.nativeClassification()
                            && PathSearchCompatibility.nativeContainerWrites()
                            ? "on" : "off, the loader or another mod hooks classification or block containers");
        }

        static boolean applies(Mob mob) {
            if (!FABRIC || !PathSearchCompatibility.nativeClassification()
                    || !PathSearchCompatibility.nativeContainerWrites()) return false;
            try {
                if (NO_PROVIDERS != null && !(boolean) NO_PROVIDERS.invokeExact()) return false;
                if (!FOLIAGE) return true;
                if (LEAF_WALKER == null || PLAYER_ONLY == null || MODIFY == null
                        || (boolean) LEAF_WALKER.invokeExact((LivingEntity) mob)) return false;
                int now = ((boolean) PLAYER_ONLY.invokeExact() ? 1 : 0) | ((boolean) MODIFY.invokeExact() ? 2 : 0);
                if (now != options) {
                    reload();
                    options = now;
                }
                return true;
            } catch (Throwable unknown) {
                if (unknown instanceof Error error) throw error;
                return false;
            }
        }

        private static @Nullable MethodHandle find(String owner, String name, MethodType type) {
            try {
                return MethodHandles.publicLookup()
                        .findStatic(Class.forName(owner, false, WalkTypeCache.class.getClassLoader()), name, type);
            } catch (ReflectiveOperationException | LinkageError absent) {
                return null;
            }
        }

        private static @Nullable MethodHandle flag(String name) {
            try {
                return MethodHandles.publicLookup().findStaticGetter(Class.forName(
                        "snownee.passablefoliage.PassableFoliageCommonConfig", false,
                        WalkTypeCache.class.getClassLoader()), name, boolean.class);
            } catch (ReflectiveOperationException | LinkageError absent) {
                return null;
            }
        }
    }
}

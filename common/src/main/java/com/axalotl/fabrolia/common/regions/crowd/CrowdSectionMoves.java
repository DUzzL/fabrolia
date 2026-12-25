package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.api.utils.ConcurrentList;
import com.axalotl.fabrolia.api.utils.ConcurrentList.SnapshotIterator;
import com.axalotl.fabrolia.common.mixin.entity.EntityLevelCallbackAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.HardColliderIndex;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import com.axalotl.fabrolia.common.regions.DiskSectionAttachments;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;

/**
 * Entity-section crossings that a crowd body makes on its own thread, without a global stop.
 *
 * <p>Membership stays exact for concurrent multi-section queries: a crossing is logged before it
 * leaves the old section, and a query that started before the crossing finished keeps seeing the
 * mover in the section it left. Readers never wait. Whatever crowd bodies add to a section, by
 * crossing or otherwise, is put into body order among the window's arrivals as it lands, so a
 * later body walks the order vanilla would have.
 */
public final class CrowdSectionMoves {
    /** Implemented by the native section callback. */
    public interface Residency {
        /** The storage holding the entity, or null once its removal has started. */
        EntitySectionStorage<?> fabrolia$moveStorage();
        long fabrolia$sectionKey();
        EntitySection<?> fabrolia$section();
    }

    /** Implemented by EntitySectionStorage. */
    public interface Storage {
        Stamp fabrolia$moves();
    }

    /** Implemented by EntitySection. */
    public interface Section {
        ClassInstanceMultiMap<?> fabrolia$map();
    }

    /** Implemented by ClassInstanceMultiMap: every live list of its members. */
    public interface Buckets {
        Iterable<? extends List<?>> fabrolia$buckets();

        /** Called under this map's monitor after its members changed order. */
        default void fabrolia$reordered() {}
    }

    /**
     * A mod's wrapper around the native callback. Its only foreign code must be reachable through
     * {@code listeners}, the live list, so that an empty list means the wrapper runs none.
     */
    record Decorator(Field delegate, List<?> listeners) {
        static Decorator of(Class<?> wrapper, List<?> listeners) throws NoSuchFieldException {
            Field delegate = null;
            for (Field field : wrapper.getDeclaredFields()) {
                if (field.getType() != EntityInLevelCallback.class) continue;
                if (delegate != null) throw new NoSuchFieldException("two callbacks in " + wrapper);
                delegate = field;
            }
            if (delegate == null) throw new NoSuchFieldException("no callback in " + wrapper);
            delegate.setAccessible(true);
            return new Decorator(delegate, listeners);
        }

        private Object wrapped(Object wrapper) {
            try {
                return delegate.get(wrapper);
            } catch (IllegalAccessException unreadable) {
                return null;
            }
        }
    }

    private static final String ARCHITECTURY_CALLBACK = "dev.architectury.hooks.level.entity.fabric.EntityHooksImpl$1";
    // Null for every class that is not a recognised, readable wrapper.
    private static final ClassValue<Decorator> DECORATORS = new ClassValue<>() {
        @Override protected Decorator computeValue(Class<?> type) {
            if (!type.getName().equals(ARCHITECTURY_CALLBACK)) return null;
            try {
                Object event = Class.forName("dev.architectury.event.events.common.EntityEvent", true,
                        type.getClassLoader()).getField("ENTER_SECTION").get(null);
                if (!event.getClass().getName().equals("dev.architectury.event.EventFactory$EventImpl")) return null;
                Field listeners = event.getClass().getDeclaredField("listeners");
                listeners.setAccessible(true);
                return Decorator.of(type, (List<?>) listeners.get(event));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
                return null;
            }
        }
    };

    /**
     * The native callback behind an entity's live callback, or null when moving through the live one
     * would run code that needs the global stop.
     */
    static Residency nativeCallback(Object live, Function<Class<?>, Decorator> decorators) {
        if (live instanceof Residency residency) return residency;
        Decorator decorator = live == null ? null : decorators.apply(live.getClass());
        return decorator != null && decorator.listeners.isEmpty()
                && decorator.wrapped(live) instanceof Residency residency ? residency : null;
    }

    static Residency nativeCallback(EntityInLevelCallback live) {
        return nativeCallback(live, DECORATORS::get);
    }

    /** Only strings here: MixinSquared calls this before the target classes can be loaded. */
    public static final class Hooks {
        private static final Set<String> TARGETS = Set.of(
                "net.minecraft.world.level.entity.PersistentEntitySectionManager$Callback",
                "net.minecraft.world.level.entity.EntitySectionStorage",
                "net.minecraft.world.level.entity.EntitySection",
                "net.minecraft.util.ClassInstanceMultiMap",
                "net.minecraft.server.level.ServerLevel$EntityCallbacks");
        private static final String LITHIUM = "net.caffeinemc.mods.lithium.mixin.";
        // Fabric's lifecycle events and Lithium's navigation set hook the start and end of tracking,
        // which no crossing reaches. Lithium reports movements of items and containers only, fills its
        // push cache on clients only (FabroliaLithiumPushQueryMixin), and changes no section walk's order.
        private static final Set<String> UNRELATED = Set.of(
                "net.fabricmc.fabric.mixin.event.lifecycle.ServerLevelEntityCallbacksMixin",
                LITHIUM + "alloc.entity_iteration.ClassInstanceMultiMapAccessor",
                LITHIUM + "block.hopper.ClassInstanceMultiMapMixin",
                LITHIUM + "block.hopper.EntitySectionAccessor",
                LITHIUM + "entity.collisions.unpushable_cramming.EntitySectionMixin",
                LITHIUM + "entity.fast_retrieval.EntitySectionStorageMixin",
                LITHIUM + "entity.inactive_navigations.ServerLevel$EntityCallbacksMixin",
                LITHIUM + "minimal_nonvanilla.spawning.EntitySectionAccessor",
                LITHIUM + "minimal_nonvanilla.spawning.EntitySectionStorageMixin",
                LITHIUM + "util.accessors.EntitySectionAccessor",
                LITHIUM + "util.entity_collection_replacement.ClassInstanceMultiMapMixin",
                LITHIUM + "util.entity_movement_tracking.ServerEntityManagerListenerMixin",
                LITHIUM + "util.entity_section_position.EntitySectionMixin",
                LITHIUM + "util.entity_section_position.EntitySectionStorageMixin");
        private static volatile boolean nativeSections = true;

        private Hooks() {}

        public static void observeTargets(List<String> targets, String mixin) {
            if (mixin.startsWith("com.axalotl.fabrolia.") || UNRELATED.contains(mixin)) return;
            for (String target : targets) {
                if (TARGETS.contains(target)) nativeSections = false;
            }
        }
    }

    /** One logged crossing. Chained forward only, so finished history is collectable. */
    public static final class Move {
        private final Object entity, from, to;
        private final Thread writer;
        private volatile Move next;
        /** Position in completion order; zero while the section lists are being changed. */
        private volatile long completion;

        private Move(Object entity, Object from, Object to) {
            this.entity = entity;
            this.from = from;
            this.to = to;
            writer = Thread.currentThread();
        }
    }

    /** One per section storage. The monitor serializes crossers only; readers take no lock. */
    public static final class Stamp {
        private final IdentityHashMap<Object, Integer> departing = new IdentityHashMap<>();
        private Move tail = new Move(null, null, null);
        /** This crossing and every one before it has finished. */
        private volatile Move settled = tail;
        private volatile long completions;

        synchronized Move begin(Object entity, Object from, Object to) {
            Move move = new Move(entity, from, to);
            tail.next = move;
            return tail = move;
        }

        synchronized void end(Move move) {
            long completion = completions + 1;
            move.completion = completion;
            completions = completion;
            Move done = settled;
            for (Move next; (next = done.next) != null && next.completion != 0; ) done = next;
            settled = done;
        }

        /**
         * Claims one departure from {@code source}. Refused unless the destination exists with the
         * source's visibility and another resident of the mover's class stays behind, so that
         * neither the section nor any class bucket a query may skip can become empty.
         *
         * @param residents members of the mover's exact class in the source, the mover included
         */
        synchronized boolean reserve(EntitySection<?> source, EntitySection<?> destination, IntSupplier residents) {
            if (destination == null || destination == source || destination.getStatus() != source.getStatus()) return false;
            int leaving = departing.getOrDefault(source, 0);
            if (residents.getAsInt() - leaving <= 1) return false;
            departing.put(source, leaving + 1);
            return true;
        }

        synchronized void release(EntitySection<?> source) {
            departing.computeIfPresent(source, (ignored, leaving) -> leaving == 1 ? null : leaving - 1);
        }
    }

    /** One thread's query context and unfinished crossing. */
    public static final class View {
        private Move mark;
        private long before;
        private Crossing pending;

        public Move mark() { return mark; }
        public long before() { return before; }

        /** Starts a section walk: later reads see the members as they are now. */
        public void open(Stamp stamp) {
            Move settled = stamp.settled;
            before = stamp.completions;
            mark = settled;
        }

        /** Returns to the enclosing walk. */
        public void restore(Move outerMark, long outerBefore) {
            mark = outerMark;
            before = outerBefore;
        }

        /**
         * The members of {@code section} as of the start of the walk, apart from this thread's own
         * moves. Returns {@code pinned} unchanged unless an unfinished or later crossing touches the
         * section. {@code pinned} must have been taken before this call.
         */
        <T> Iterator<T> see(Iterator<T> pinned, Object section, EntityTypeTest<?, ?> test) {
            Move mark = this.mark;
            if (mark == null) return pinned;
            Move first = mark.next;
            if (first == null) return pinned;
            Thread self = Thread.currentThread();
            Move touching = first;
            while (touching != null && !((touching.from == section || touching.to == section) && unseen(touching, self))) {
                touching = touching.next;
            }
            if (touching == null) return pinned;
            var members = new ArrayList<Object>();
            pinned.forEachRemaining(members::add);
            Class<?> type = test == null ? null : test.getBaseClass();
            for (Move move = first; move != null; move = move.next) {
                // The first crossing a walk must not see names the section the entity was in.
                if (!unseen(move, self) || movedEarlier(first, move, self)) continue;
                int at = members.size() - 1;
                while (at >= 0 && members.get(at) != move.entity) at--;
                if (move.from != section) {
                    if (at >= 0) members.remove(at);
                } else if (at < 0 && (type == null || type.isInstance(move.entity))) {
                    members.add(move.entity);
                }
            }
            return new SnapshotIterator<>(members.toArray());
        }

        private boolean unseen(Move move, Thread self) {
            long completion = move.completion;
            return move.writer != self && (completion == 0 || completion > before);
        }

        private boolean movedEarlier(Move first, Move move, Thread self) {
            for (Move earlier = first; earlier != move; earlier = earlier.next) {
                if (earlier.entity == move.entity && unseen(earlier, self)) return true;
            }
            return false;
        }
    }

    /** A claimed crossing around one native position write. */
    public static final class Crossing implements AutoCloseable {
        private final View view;
        private final Entity entity;
        private final long destinationKey;
        private final Stamp stamp;
        private final EntitySection<?> source, destination;
        private final DiskSectionAttachments.Pin pin;
        private Move move;

        private Crossing(View view, Entity entity, long destinationKey, Stamp stamp, EntitySection<?> source,
                         EntitySection<?> destination, DiskSectionAttachments.Pin pin) {
            this.view = view;
            this.entity = entity;
            this.destinationKey = destinationKey;
            this.stamp = stamp;
            this.source = source;
            this.destination = destination;
            this.pin = pin;
        }

        private void arrive() {
            if (move != null) {
                stamp.end(move);
                move = null;
            }
            if (view.pending == this) view.pending = null;
        }

        @Override
        public void close() {
            arrive();
            stamp.release(source);
            pin.close();
        }
    }

    /** One window's additions: per section, each member's place in body order. */
    private static final class Arrivals {
        private final IdentityHashMap<Object, IdentityHashMap<Object, Long>> sections = new IdentityHashMap<>();
        private int sequence;

        synchronized void add(Object section, Object entity, int body) {
            var places = sections.computeIfAbsent(section, ignored -> new IdentityHashMap<>());
            // One body's additions keep their order; an entity that came back counts from now.
            places.put(entity, (long) body << 32 | sequence++);
            if (places.size() < 2) return;
            // The monitor native adds and removes hold, so every bucket has the same members.
            synchronized (section) {
                var buckets = (Buckets) section;
                boolean moved = false;
                for (List<?> bucket : buckets.fabrolia$buckets()) {
                    moved |= ((ConcurrentList<?>) bucket).sortByKey(member -> places.getOrDefault(member, -1L));
                }
                if (moved) buckets.fabrolia$reordered();
            }
        }
    }

    private static final ThreadLocal<View> VIEW = ThreadLocal.withInitial(View::new);
    /** Additions of each open window, by its coordinator. */
    private static final ConcurrentHashMap<Thread, Arrivals> ARRIVALS = new ConcurrentHashMap<>();
    // Allay and warden move a listener registration between sections along with themselves.
    // Lithium looks for hard colliders in walks that do not open a View.
    private static final ClassValue<Boolean> NEEDS_STOP = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return HardColliderIndex.mayCollide(type) || type.getMethod("updateDynamicGameEventListener", BiConsumer.class).getDeclaringClass()
                        != Entity.class;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    };

    private CrowdSectionMoves() {}

    private static boolean enabled() {
        return Hooks.nativeSections && CrowdSpatialTransform.queriesHooked();
    }

    /** Whether this thread's section walks must be opened on the storage's {@link Stamp}. */
    public static boolean tracksWalks() {
        return CrowdPhase.active() && enabled();
    }

    public static View view() {
        return VIEW.get();
    }

    /** Called with a section's freshly pinned member iterator. */
    static <T> Iterator<T> seen(Iterator<T> pinned, Object section, EntityTypeTest<?, ?> test) {
        return CrowdPhase.active() ? VIEW.get().see(pinned, section, test) : pinned;
    }

    /** Whether an enclosing position setter already claimed this very crossing. */
    public static boolean claimed(Entity entity, double x, double y, double z) {
        Crossing crossing = VIEW.get().pending;
        return crossing != null && crossing.entity == entity && crossing.destinationKey == sectionKey(x, y, z);
    }

    /**
     * Claims the ticking body's section crossing, or returns null when it needs a global stop.
     * Takes no lock that survives the call, so a stop requested while the claim is open cannot
     * deadlock on it.
     */
    public static Crossing prepare(Entity entity, double x, double y, double z) {
        if (!enabled() || !(entity instanceof Mob mob) || !VanillaMobTypes.matches(mob)
                || NEEDS_STOP.get(entity.getClass()) || PlatformUtils.hasSectionListeners()) {
            return null;
        }
        Residency residency = nativeCallback(((EntityLevelCallbackAccessor) entity).fabrolia$getLevelCallback());
        if (residency == null) return null;
        EntitySectionStorage<?> storage = residency.fabrolia$moveStorage();
        EntitySection<?> source = residency.fabrolia$section();
        if (storage == null || source == null) return null;
        long from = residency.fabrolia$sectionKey();
        long to = sectionKey(x, y, z);
        if (from == to || !sameIsland(entity, from, to)) return null;
        EntitySection<?> destination = storage.getSection(to);
        Stamp stamp = ((Storage) storage).fabrolia$moves();
        if (!stamp.reserve(source, destination,
                () -> ((Section) source).fabrolia$map().find(entity.getClass()).size())) return null;
        // A concurrent removal may be emptying the destination: the pin defers its retirement.
        var pin = new DiskSectionAttachments.Pin(entity);
        ((DiskSectionAttachments.Access) storage).fabrolia$diskSectionAttachments().reserve(pin, to);
        if (storage.getSection(to) != destination) {
            pin.close();
            stamp.release(source);
            return null;
        }
        pin.bind(destination);
        View view = VIEW.get();
        return view.pending = new Crossing(view, entity, to, stamp, source, destination, pin);
    }

    /** The native callback is about to take the entity out of its old section. */
    public static void departing(EntityAccess entity) {
        if (!CrowdPhase.active()) return;
        Crossing crossing = VIEW.get().pending;
        if (crossing != null && crossing.entity == entity) {
            crossing.move = crossing.stamp.begin(entity, ((Section) crossing.source).fabrolia$map(),
                    ((Section) crossing.destination).fabrolia$map());
        }
    }

    /** The native callback has added the entity to its new section: the crossing is over. */
    public static void arrived(EntityAccess entity) {
        if (!CrowdPhase.active()) return;
        Crossing crossing = VIEW.get().pending;
        if (crossing != null && crossing.entity == entity) crossing.arrive();
    }

    /** A section gained a member, by crossing, birth, spawn or anything else. */
    public static void added(EntitySection<?> section, EntityAccess entity) {
        CrowdPhase.Body body = CrowdPhase.current();
        if (body == null) return;
        logArrival(((Section) section).fabrolia$map(), entity, body.index());
    }

    static void logArrival(Object section, Object entity, int body) {
        ARRIVALS.computeIfAbsent(RegionWorkerThread.currentPrincipal(), ignored -> new Arrivals())
                .add(section, entity, body);
    }

    /** Coordinator only, after the window closed or failed: its additions are already in order. */
    public static void finishWindow() {
        ARRIVALS.remove(Thread.currentThread());
    }

    private static long sectionKey(double x, double y, double z) {
        return SectionPos.asLong(SectionPos.blockToSectionCoord(Mth.floor(x)),
                SectionPos.blockToSectionCoord(Mth.floor(y)), SectionPos.blockToSectionCoord(Mth.floor(z)));
    }

    /** A crossing into another island's chunk keeps the stop. */
    private static boolean sameIsland(Entity entity, long from, long to) {
        long fromChunk = ChunkPos.pack(SectionPos.x(from), SectionPos.z(from));
        long toChunk = ChunkPos.pack(SectionPos.x(to), SectionPos.z(to));
        if (fromChunk == toChunk) return true;
        RegionizedServer runtime = RegionScheduler.forLevel((ServerLevel) entity.level());
        if (runtime == null) return false;
        var owner = runtime.islandOwnerOfChunk(fromChunk);
        return owner != null && owner == runtime.islandOwnerOfChunk(toChunk);
    }
}

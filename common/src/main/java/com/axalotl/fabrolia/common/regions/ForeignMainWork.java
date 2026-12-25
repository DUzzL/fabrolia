package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;

/**
 * Code of other mods that Main runs between its own steps: a listener of a server or level tick, a task given to the
 * server, the handler of a mod's packet, a mod's spawner or ticking object.
 *
 * <p>In vanilla nothing else runs meanwhile. Here the islands do. Without a claim, an item that a magnet takes at the
 * end of the server tick could go to a player of a running island in the same moment, so that both had it, and a block
 * that such code sets could break the counters of a chunk section that the island is changing. So Main opens a window
 * around each piece of code, and in it the code owns what it works on:
 *
 * <ul>
 * <li>Code that only reads the world runs beside the islands and never waits for one.</li>
 * <li>The first change marks a piece of code. From then on its windows take the island of whatever it reads or changes
 * and hold it to the end of the window, so that nothing happens between its look and its change. Code that runs every
 * tick takes the islands of its last places before it starts.</li>
 * <li>For the very first change the look is already over. A block still waits for its island, because two threads must
 * never write one chunk section. An entity, item or container takes its island only if that is free: waiting would
 * only make the time since the look longer. If it was not free, the code can also take the change back without a wait:
 * an item transfer that fails restores the stack it has seen before.</li>
 * </ul>
 *
 * <p>The cost is Main's wait for the islands that such code works on. It is small while their ticks end within
 * Main's own tick time, because only the overlap of the two is lost.
 *
 * <p>All state belongs to Main. Hooks sit in vanilla's hot methods, so they ask {@link #open} first.
 */
public final class ForeignMainWork {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-ModWork");

    /** Code that runs again and again takes the islands of the places it changed in this many last runs. */
    static final int KEEP_RUNS = 20;
    private static final int MOST_PLACES = 256;
    /** A query over more cells than this (8 x 8 chunks each) takes no islands. */
    private static final int MOST_CELLS = 64;
    /** How many changed stacks per window are looked up in the inventories that the code has read. */
    private static final int MOST_STACK_SEARCHES = 64;
    private static final long FIRST_LOCK_READING_NANOS = 100_000_000L;

    private static final String[] NOT_FOREIGN = {
            "net.minecraft.", "com.mojang.", "com.axalotl.fabrolia.",
            // They change how vanilla itself runs, and Fabrolia is made to work with them.
            "net.caffeinemc.", "com.ishland."};

    // Plain on purpose: a worker that reads an old value finds the window of another thread and leaves.
    private static Window current;

    // Mods register listeners on other threads. What a source knows is Main's alone.
    private static final Map<String, Source> SOURCES = new ConcurrentHashMap<>();
    private static final Source VANILLA = new Source("vanilla");

    private static final ClassValue<Source> BY_CLASS = new ClassValue<>() {
        @Override
        protected Source computeValue(Class<?> type) {
            String name = type.getName();
            for (String prefix : NOT_FOREIGN) {
                if (name.startsWith(prefix)) return VANILLA;
            }
            // Lambdas and inner classes belong to the class around them.
            int inner = name.indexOf('$');
            return named(inner < 0 ? name : name.substring(0, inner));
        }
    };

    private ForeignMainWork() {}

    /** One piece of foreign code: the class of a listener or task, a mixin handler, an event, a packet. */
    private static final class Source {
        private final String name;
        /** Names the claims in the ledger and in the statistics of Main's waits. */
        private final String label;
        private boolean changes;
        /** An island waited for a lock that Main held in this code. Its windows never wait again. */
        private boolean locks;
        /** Counted for code that runs again and again. */
        private long runs;
        /** The run in which the code last changed something in the cell. */
        private final Map<Place, Long> places = new HashMap<>();

        private Source(String name) {
            this.name = name;
            this.label = "mod work: " + name;
        }
    }

    private record Place(ServerLevel level, long cell) {}

    private static final class Window {
        private final Thread thread = Thread.currentThread();
        /** Null while the code of the window around it waits. */
        private final Source source;
        private final Window outer;
        /** The sender of a packet: its own state is at rest while Main handles the packet. */
        private final ServerPlayer sender;
        private List<IslandRegistry.PIsland> held = List.of();
        private boolean closed;
        /** The last cell that this window was asked for and owns. */
        private ServerLevel ownLevel;
        private long ownCell;
        private boolean ownCellChanged;
        /** Whose items the code has read, while it is not known to change anything. */
        private final Player[] inventories = new Player[4];
        private int nextInventory;
        private int stackSearches;
        /** The entity or the place of the container that the very first change was made to while an island had it. */
        private Object unowned;

        private Window(Source source, Window outer, ServerPlayer sender) {
            this.source = source;
            this.outer = outer;
            this.sender = sender;
        }

        private boolean isUnowned(Object what) {
            return unowned != null && (unowned == what || unowned instanceof BlockPos && unowned.equals(what));
        }
    }

    // ---- Where the code of other mods starts and ends ----

    public static boolean isForeign(Class<?> type) {
        return BY_CLASS.get(type) != VANILLA;
    }

    /** Runs {@code body}, which is code of {@code owner}'s class that runs again and again. */
    public static void run(Object owner, ServerLevel level, Runnable body) {
        Source source = BY_CLASS.get(owner.getClass());
        run(source == VANILLA ? null : open(source, level, null, true), body);
    }

    /** {@link #run(Object, ServerLevel, Runnable)} for all listeners of one event together. */
    public static void runEvent(String event, ServerLevel level, Runnable body) {
        run(open(named(event), level, null, true), body);
    }

    /** The handler of a mod's packet from {@code sender}. */
    public static void runPacket(CustomPacketPayload packet, ServerPlayer sender, Runnable body) {
        // No mod has registered a type that reads as DiscardedPayload, and a client can invent any number of them.
        boolean foreign = !(packet instanceof DiscardedPayload) && isForeign(packet.getClass());
        run(foreign ? open(named("packet " + packet.type().id()), null, sender, false) : null, body);
    }

    private static void run(Window window, Runnable body) {
        if (window == null) {
            body.run();
            return;
        }
        try {
            body.run();
        } catch (Throwable thrown) {
            throw exitAfter(thrown, window);
        }
        exit(window);
    }

    /** A task of the server. Null for one that needs no window; otherwise {@link #exit} closes it. */
    public static Object enterTask(Runnable task) {
        Source source = BY_CLASS.get(task.getClass());
        // A task that runs at once, such as a packet handler's, belongs to the code that gave it.
        return source == VANILLA || window() != null ? null : open(source, null, null, false);
    }

    /** The code waits. What Main does meanwhile is not its work, until {@link #exit}. Null outside a window. */
    public static Object enterWait() {
        Window outer = window();
        return outer == null ? null : (current = new Window(null, outer, null));
    }

    /** Head of a mixin handler of another mod in a tick method of {@code target}. */
    public static Object enter(Object target, String handler) {
        return open(named(handler), target instanceof ServerLevel level ? level : null, null, true);
    }

    /** Closes a window after its code returned. Null and a second call do nothing. */
    public static void exit(Object window) {
        if (window instanceof Window open) {
            Throwable failure = close(open);
            if (failure != null) IslandCommands.publishAndPropagate(failure);
        }
    }

    /** Closes a window after its code threw, and throws that again. */
    public static RuntimeException exitAfter(Throwable thrown, Object window) {
        if (window instanceof Window open) FailStops.mergeFailure(thrown, close(open));
        FailStops.<RuntimeException>rethrow(thrown);
        throw new AssertionError(thrown);
    }

    /** Forgets the places, which name levels. What the code of a mod does stays known. */
    static void clear() {
        current = null;
        for (Source source : SOURCES.values()) source.places.clear();
    }

    /** The level is gone. Code that does not run again would keep it in memory. */
    static void forget(ServerLevel level) {
        for (Source source : SOURCES.values()) source.places.keySet().removeIf(place -> place.level == level);
    }

    /** The code that changed the world so far, for {@code /fabrolia regions debug fallbacks}. */
    public static List<String> known() {
        TreeSet<String> names = new TreeSet<>();
        for (Source source : SOURCES.values()) {
            if (source.changes) names.add(source.locks ? source.name + " (never waits: lock circle)" : source.name);
        }
        return List.copyOf(names);
    }

    private static Source named(String name) {
        return SOURCES.computeIfAbsent(name, Source::new);
    }

    private static Window open(Source source, ServerLevel level, ServerPlayer sender, boolean again) {
        MinecraftServer server = RegionScheduler.getServer();
        if (!RegionScheduler.asyncLive() || server == null
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)
                || IslandCommands.fenceWindowHeld()) return null;
        Window window = new Window(source, current, sender);
        current = window;
        if (again) {
            source.runs++;
            if (!source.places.isEmpty()) {
                try {
                    claimLastPlaces(window, level);
                } catch (Throwable thrown) {
                    throw exitAfter(thrown, window);
                }
            }
        }
        return window;
    }

    private static Throwable close(Window window) {
        if (window.closed) return null;
        window.closed = true;
        current = window.outer;
        Throwable failure = null;
        for (int i = window.held.size() - 1; i >= 0; i--) {
            try {
                IslandCommands.mainRelease(window.held.get(i));
            } catch (Throwable cleanup) {
                failure = FailStops.mergeFailure(failure, cleanup);
            }
        }
        return failure;
    }

    // ---- What the code changes ----

    /** Whether any window is open: the cheap question of the hooks. */
    public static boolean open() {
        return current != null;
    }

    /** Before a block is written. */
    public static void changesBlock(Level level, BlockPos pos) {
        Window window = window();
        if (window != null && level instanceof ServerLevel serverLevel) {
            change(window, serverLevel, cell(pos), true, null);
        }
    }

    /** A container is about to change, or a block entity reports a change that is already made. */
    public static void changesBlockEntity(Level level, BlockPos pos) {
        Window window = window();
        if (window != null && level instanceof ServerLevel serverLevel) {
            change(window, serverLevel, cell(pos), false, pos);
        }
    }

    public static void changesBlocksAround(ServerLevel level, double x, double z, double reach) {
        Window window = window();
        if (window == null) return;
        forEachCell(x - reach, z - reach, x + reach, z + reach, cell -> change(window, level, cell, true, null));
    }

    /** Before an entity, its items or its effects are changed. */
    public static void changes(Entity entity) {
        Window window = window();
        if (window == null || entity == window.sender || !(entity.level() instanceof ServerLevel level)) return;
        long cell = ((RegionKeyed) entity).fabrolia$getRegionKey();
        // An entity that is in no level yet belongs to the code that made it.
        if (cell != RegionKeyed.NO_REGION) change(window, level, cell, false, entity);
    }

    /** A stack does not know who has it, so it is looked for where the code has just read. */
    public static void changesStack(ItemStack stack) {
        Window window = window();
        // Known code has taken the island when it read the inventory.
        if (window == null || window.source.changes || window.nextInventory == 0
                || window.stackSearches++ >= MOST_STACK_SEARCHES) return;
        for (Player player : window.inventories) {
            if (player != null && has(player, stack)) {
                changes(player);
                return;
            }
        }
    }

    private static boolean has(Player player, ItemStack stack) {
        Window window = current;
        current = null;
        try {
            Inventory inventory = player.getInventory();
            for (int slot = inventory.getContainerSize() - 1; slot >= 0; slot--) {
                if (inventory.getItem(slot) == stack) return true;
            }
            return false;
        } finally {
            current = window;
        }
    }

    // ---- What the code reads: only known code takes an island for it ----

    public static void readsEntities(Level level, AABB box) {
        Window window = window();
        if (window == null || !window.source.changes || !(level instanceof ServerLevel serverLevel)) return;
        // Vanilla also finds an entity of the next chunk section whose bounding box reaches in here.
        forEachCell(box.minX - 2, box.minZ - 2, box.maxX + 2, box.maxZ + 2,
                cell -> claim(window, serverLevel, cell, true));
    }

    public static void readsBlockEntity(Level level, BlockPos pos) {
        Window window = window();
        if (window != null && window.source.changes && level instanceof ServerLevel serverLevel) {
            claim(window, serverLevel, cell(pos), !window.isUnowned(pos));
        }
    }

    /** What a vehicle has loaded. */
    public static void readsLoad(Entity vehicle) {
        Window window = window();
        if (window != null && window.source.changes) takeForLook(window, vehicle);
    }

    /** The inventory or equipment, through which the code can change stacks. */
    public static void readsItems(LivingEntity owner) {
        Window window = window();
        if (window == null || owner == window.sender) return;
        if (window.source.changes) {
            takeForLook(window, owner);
        } else if (owner instanceof Player player) {
            for (Player known : window.inventories) if (known == player) return;
            window.inventories[window.nextInventory++ % window.inventories.length] = player;
        }
    }

    /** @return the stack to work with: nothing if somebody took the item while Main waited for its island */
    public static ItemStack readsItem(ItemEntity item, ItemStack stack) {
        Window window = window();
        if (window == null || !window.source.changes) return stack;
        int before = window.held.size();
        takeForLook(window, item);
        if (window.held.size() == before) return stack;
        return item.isRemoved() ? ItemStack.EMPTY : item.getItem();
    }

    private static void takeForLook(Window window, Entity entity) {
        if (!(entity.level() instanceof ServerLevel level)) return;
        long cell = ((RegionKeyed) entity).fabrolia$getRegionKey();
        if (cell != RegionKeyed.NO_REGION) claim(window, level, cell, !window.isUnowned(entity));
    }

    // ---- The islands of a window ----

    /** The open window of foreign code on this thread, or null. */
    private static Window window() {
        Window window = current;
        return window != null && window.source != null && window.thread == Thread.currentThread() ? window : null;
    }

    /** @param what the entity or the place of the container; null for blocks, which always wait */
    private static void change(Window window, ServerLevel level, long cell, boolean always, Object what) {
        // A command of the code runs under the fence, so it can change what it likes.
        if (window.ownCellChanged && window.ownCell == cell && window.ownLevel == level
                || IslandCommands.fenceWindowHeld()) return;
        Source source = window.source;
        boolean known = source.changes;
        if (!known) {
            source.changes = true;
            LOGGER.info("[async-islands] {} changes the world from the server thread. From now on the server thread"
                    + " waits for the islands that this code works on (logged once)", source.name);
        }
        // Code without a run count, such as a task, has no next run that could need its places.
        Place place = source.runs == 0 ? null : new Place(level, cell);
        if (place != null && (source.places.size() < MOST_PLACES || source.places.containsKey(place))) {
            source.places.put(place, source.runs);
        }
        window.ownCellChanged = claim(window, level, cell, always || known && !window.isUnowned(what));
        if (!known && !window.ownCellChanged) window.unowned = what instanceof BlockPos pos ? pos.immutable() : what;
    }

    private static void claimLastPlaces(Window window, ServerLevel level) {
        Source source = window.source;
        source.places.values().removeIf(run -> source.runs - run > KEEP_RUNS);
        // A copy: what Main services while it waits can run code of the same source.
        for (Place place : List.copyOf(source.places.keySet())) {
            if (level == null || place.level == level) claim(window, place.level, place.cell, true);
        }
    }

    /** @return whether nothing else can work in the cell until the window closes */
    private static boolean claim(Window window, ServerLevel level, long cell, boolean wait) {
        if (window.ownCell == cell && window.ownLevel == level) return true;
        // The cell can get another owner while Main waits, but not again and again.
        for (int tries = 0; !isOwn(level, cell); tries++) {
            // Here Main must not wait for an island: it takes all of them, or writes command state.
            if (IslandCommands.globalFenceTransitionInProgress() || CommandState.inlineWriterOnThisThread()
                    || tries == 3 || !take(window, ownerOf(level, cell), wait)) return false;
        }
        window.ownLevel = level;
        window.ownCell = cell;
        window.ownCellChanged = false;
        return true;
    }

    /** Main's own cell, or one of an island that Main holds. */
    private static boolean isOwn(ServerLevel level, long cell) {
        IslandRegistry.PIsland owner = ownerOf(level, cell);
        return owner == null || IslandCommands.mainHolds(owner) || IslandCommands.mainFenceOwns(owner)
                || RegionScheduler.forLevel(level).currentThreadHoldsAllClaims();
    }

    private static IslandRegistry.PIsland ownerOf(ServerLevel level, long cell) {
        RegionizedServer runtime = RegionScheduler.forLevel(level);
        IslandRegistry.PIsland owner = runtime == null || !runtime.asyncActive ? null : runtime.islandOwnerOfCell(cell);
        return owner == null || owner.retired ? null : owner;
    }

    private static boolean take(Window window, IslandRegistry.PIsland owner, boolean wait) {
        Source source = window.source;
        // What Main services while it waits is not this code.
        current = null;
        try {
            if (!IslandCommands.tryMainClaim(owner, source.label)) {
                if (!wait || source.locks) return false;
                LockCircle.Watch watch = new LockCircle.Watch(FIRST_LOCK_READING_NANOS);
                if (!IslandCommands.mainClaim(owner, source.label, watch)) {
                    source.locks = true;
                    LOGGER.warn("[async-islands] {} runs beside the islands from now on, because it holds a lock that"
                            + " one of them needs: {}", source.name, watch.circle());
                    return false;
                }
            }
        } finally {
            current = window;
        }
        if (window.held.isEmpty()) window.held = new ArrayList<>(4);
        window.held.add(owner);
        return true;
    }

    private static void forEachCell(double minX, double minZ, double maxX, double maxZ, LongConsumer body) {
        RegionGrid grid = RegionScheduler.grid();
        int shift = grid.shift + 4;
        int x0 = Mth.floor(minX) >> shift;
        int z0 = Mth.floor(minZ) >> shift;
        int x1 = Mth.floor(maxX) >> shift;
        int z1 = Mth.floor(maxZ) >> shift;
        if ((x1 - x0 + 1L) * (z1 - z0 + 1L) > MOST_CELLS) return;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) body.accept(grid.keyFor(x << grid.shift, z << grid.shift));
        }
    }

    private static long cell(BlockPos pos) {
        return RegionScheduler.grid().keyFor(pos.getX() >> 4, pos.getZ() >> 4);
    }
}

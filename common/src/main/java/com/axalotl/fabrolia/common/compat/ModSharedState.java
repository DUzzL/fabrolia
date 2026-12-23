package com.axalotl.fabrolia.common.compat;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * State other mods keep once per server, made safe for islands that tick on several
 * threads.
 *
 * <p>In vanilla every tick runs on the server thread, so a mod may keep a plain map or a
 * "currently inside this call" field without a lock. With Fabrolia two islands, or an
 * island and Main, use such state at the same time: a map breaks (server stop or lost
 * entries), a call sees the value of another call. The table names each such place that was
 * found and reproduced, and the smallest change that restores what the mod relies on:
 *
 * <ul>
 * <li>{@link #monitor}: the methods that use the state run one at a time. Only for bodies
 * that never wait for another thread.</li>
 * <li>{@link #turn}: the same for bodies that can wait for Main or for a chunk ({@link SharedTurn}).</li>
 * <li>{@link #shared}: the collection stored in the field is replaced by a concurrent one.</li>
 * <li>{@link #copyOnWrite}, {@link #handOff}: for lists that are run through while others change them.</li>
 * <li>{@link #perThread}, {@link #perThreadFlag}, {@link #perThreadCollection}: every thread
 * has its own value. For state that belongs to the running call; a lock would keep the value
 * of the wrong call.</li>
 * <li>{@link #perThreadCopy}: every thread has its own helper object.</li>
 * <li>{@link #perIslandMap}: every island has its own map. For objects a call borrows and that remember the
 * last call.</li>
 * <li>{@link #inServerTick}: code that asks whether it runs on the server thread hears "yes" in
 * an island's tick, as in vanilla.</li>
 * <li>{@link #refused}: a method that cannot work with islands ends with an error of the mod.</li>
 * </ul>
 *
 * <p>The changes are made to the finished class ({@code ModSharedStateMixin}, applied by
 * {@code SynchronisePlugin}), so members another mod merges into a vanilla class can be
 * named too. A mod update that no longer has what an entry names is logged once and left
 * alone: it may have fixed the state itself, or needs a new look.
 */
public final class ModSharedState {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia");

    /** Loaded on Fabric only; entries for code that a mod has only in its Fabric version. */
    private static final String FABRIC = "fabricloader";

    private static final String COLLECTIONS = "com/axalotl/fabrolia/common/compat/SharedCollections";
    private static final String THREAD_FIELDS = "com/axalotl/fabrolia/common/compat/ThreadFields";
    private static final String WIRE_SIGNAL = "com/axalotl/fabrolia/common/utils/WireSignal";
    private static final String SERVER_TASKS = "com/axalotl/fabrolia/common/regions/IslandServerTasks";
    private static final String ISLAND_STATE = "com/axalotl/fabrolia/common/regions/IslandModState";
    private static final String SERVER = "net/minecraft/server/MinecraftServer";

    /** Collection fields: declared type, and the method that makes the stored value shareable. */
    private static final Map<String, String> CONVERSIONS = Map.of(
            "Ljava/util/Map;", "sharedMap",
            "Ljava/util/Set;", "sharedSet",
            "Ljava/util/List;", "sharedList",
            "Lit/unimi/dsi/fastutil/objects/Object2LongOpenHashMap;", "sharedCounts");

    private static final Map<String, String> ITERATED = Map.of(
            "Ljava/util/List;", "copyOnWrite",
            "Ljava/util/Collection;", "copyOnWrite");

    /** Static collections: declared type, and the method that returns this thread's own one. */
    private static final Map<String, String> THREAD_COLLECTIONS = Map.of(
            "Ljava/util/ArrayDeque;", "deque",
            "Ljava/util/WeakHashMap;", "weakMap");

    private static final List<Entry> ENTRIES = List.of(
            // The players machines act with, one for each owner. Two machines at the same moment moved each other's
            // player away and changed the item in its hand.
            entry("fabric-events-interaction-v0", "net.fabricmc.fabric.api.entity.FakePlayer",
                    perIslandMap("FAKE_PLAYER_MAP")),
            entry("neoforge", "net.neoforged.neoforge.common.util.FakePlayerFactory",
                    shared("fakePlayers"), perIslandMap("fakePlayers")),
            // Command /neoforge track: the entity or block entity whose tick is being measured, and since when.
            entry("neoforge", "net.neoforged.neoforge.server.timings.TimeTracker",
                    perThread("currentlyTracking", "timing")),
            // Block API caches register themselves on the level while an island looks up a
            // neighbour's storage; Main drops them on chunk load and unload.
            entry("fabric-api-lookup-api-v1", "net.minecraft.server.level.ServerLevel",
                    monitor("fabric_registerCache", "fabric_invalidateCache")),
            // Experience captured between the start and the end of one playerDestroy call,
            // stored on the block type all players share.
            new Entry(List.of("puzzleslib", FABRIC), List.of("net.minecraft.world.level.block.Block"),
                    List.of(perThread("puzzleslib$capturedExperience"))),
            // The level handed to the addEntity call that follows on the same thread.
            new Entry(List.of("architectury", FABRIC),
                    List.of("net.minecraft.world.level.entity.PersistentEntitySectionManager"),
                    List.of(perThread("levelRef"))),
            // Chunks mods keep loaded: changed by the islands, saved by Main
            // (ForcedChunkManagerMixin takes the same monitor). forceChunk itself must not be
            // locked, it waits for the chunk.
            entry("neoforge", "net.neoforged.neoforge.common.world.chunk.ForcedChunkManager$TicketTracker",
                    monitor("add", "remove", "inheritDeactivated", "activateAllDeactivatedSources",
                            "deactivateTicketsOnClosing")),
            // The entity whose loot is dropping (a stack) and the item entities added since then.
            // The mod means the items the running dropAllDeathLoot call adds; that call and its
            // adds run on one thread. A lock would stop the crash (2026-11-13) and still file
            // another island's items under this entity.
            new Entry(List.of("collective", FABRIC),
                    List.of("com.serilum.collective.fabric.events.CollectiveFabricEvents",
                            "com.natamus.collective.fabric.events.CollectiveFabricEvents"),
                    List.of(perThreadCollection("livingEntitiesDroppingLoot", "capturedDeathDrops"))),
            // Snow added by the islands during the tick, written to the chunks by Main. The
            // loop in tickProbes and the flush only read loaded chunks and send packets.
            entry("snowrealmagic", "snownee.snow.SnowAccumulation",
                    monitor("get", "isEmpty", "set", "flushPending")),
            entry("snowrealmagic", "snownee.snow.WorldTickHandler",
                    monitor("addProbe", "tickProbes")),
            entry("lootr", "noobanidus.mods.lootr.common.data.DataStorage",
                    shared("SECTION_SAVED_DATA")),
            entry("lootr", "noobanidus.mods.lootr.common.data.Section",
                    shared("data")),
            // isValidEntityFull() keeps hoppers, comparators and explosions from opening a chest's vanilla loot until
            // Lootr has replaced the chest. Off the server thread it lets them.
            entry("lootr", "noobanidus.mods.lootr.common.block.entity.BlockEntityTicker",
                    shared("TICKERS"), inServerTick("isValidEntityFull")),
            entry("toms_storage", "com.tom.storagemod.util.WorldStates",
                    shared("cableNetworks", "trackers")),
            entry("toms_storage", "com.tom.storagemod.inventory.InventoryCableNetwork",
                    shared("caches")),
            entry("toms_storage", "com.tom.storagemod.inventory.RemoteConnections",
                    shared("connections")),
            entry("toms_storage", "com.tom.storagemod.inventory.RemoteConnections$Channel",
                    shared("connectors")),
            entry("fallingtree", "fr.rakambda.fallingtree.fabric.common.FallingTreeCommonsImpl",
                    shared("isLogBlockCache", "isLeafBlockCache", "isWartBlockCache", "breakEvents")),
            entry("fallingtree", "fr.rakambda.fallingtree.neoforge.common.FallingTreeCommonsImpl",
                    shared("isLogBlockCache", "isLeafBlockCache", "isWartBlockCache", "breakEvents")),
            entry("collective", "com.serilum.collective_common_fabric.features.PlayerPlacedBlocksFeature",
                    monitor("isPlacedByPlayer", "onBlockPlaced", "onBlockBroken", "onWorldTick", "onWorldUnload")),
            entry("collective", "com.serilum.collective_common_neoforge.features.PlayerPlacedBlocksFeature",
                    monitor("isPlacedByPlayer", "onBlockPlaced", "onBlockBroken", "onWorldTick", "onWorldUnload")),
            // Set while one player's tree falls; another player's log must not see it.
            entry("treeharvester", "com.serilum.treeharvester_common_fabric.events.TreeCutEvents",
                    perThreadFlag("com/serilum/treeharvester_common_fabric/data/Variables", "isHarvestingTree")),
            entry("treeharvester", "com.serilum.treeharvester_common_neoforge.events.TreeCutEvents",
                    perThreadFlag("com/serilum/treeharvester_common_neoforge/data/Variables", "isHarvestingTree")),
            entry("doubledoors", "com.serilum.doubledoors_common_fabric.events.DoorEvent",
                    shared("prevpoweredpos")),
            entry("doubledoors", "com.serilum.doubledoors_common_neoforge.events.DoorEvent",
                    shared("prevpoweredpos")),
            // Mob counts between two recounts. A lock would be held across Main's walk over
            // all entities.
            entry("incontrol", "mcjty.incontrol.rules.support.RuleCache",
                    shared("caches")),
            entry("incontrol", "mcjty.incontrol.rules.support.RuleCache$CachePerWorld",
                    shared("cachedCounters", "cachedNpcCounters", "countPerMod")),
            entry("curios", "top.theillusivec4.curios.common.CuriosCommonEvents",
                    shared("enderManMaskCache")),
            entry("waystones", "net.blay09.mods.waystones.core.WarpPortalManager",
                    monitor("canUsePortal")),
            // Who sees a display: changed by the island (or Main) that sends its chunk or entity and by
            // the player's own when it leaves, read by the display's own to send its changes.
            entry("polymer-virtual-entity", "eu.pb4.polymer.virtualentity.api.ElementHolder",
                    copyOnWrite("players", "elements")),
            entry("polymer-virtual-entity", "net.minecraft.server.network.ServerGamePacketListenerImpl",
                    copyOnWrite("polymerVE$holders")),
            // Block data that any island sends the player while its last action is not acknowledged yet.
            entry("polymer-core", "net.minecraft.server.network.ServerGamePacketListenerImpl",
                    handOff("polymer$afterSequence")),
            entry("polymer-common", "eu.pb4.polymer.common.impl.entity.InternalEntityHelpers",
                    shared("EXAMPLE_ENTITIES", "TRACKED_DATA")),
            entry("alternate-current", "net.minecraft.server.level.ServerLevel",
                    WireHandlerTransform::changeLevel),
            entry("alternate-current", "alternate.current.wire.WireHandler",
                    WireHandlerTransform::changeHandler),
            entry("alternate_current", "net.minecraft.server.level.ServerLevel",
                    WireHandlerTransform::changeLevel),
            entry("alternate_current", "alternate.current.wire.WireHandler",
                    WireHandlerTransform::changeHandler),
            // Apps: one function at a time on the whole server. An app and the lists and maps in its variables
            // know no threads, and its events come from every island and, each tick, from Main.
            entry("carpet", "carpet.script.CarpetEventServer$CallbackList",
                    turn("lambda$call$0", "signal")),
            entry("carpet", "carpet.script.CarpetEventServer",
                    turn("tick", "runEventCall")),
            // canSynchronouslyExecute() also decides whether an app may wait for its task. In a tick it may not.
            entry("carpet", "carpet.script.CarpetScriptHost",
                    turn("callUDF", "call", "callLegacy"), inServerTick("canSynchronouslyExecute")),
            // task_join() throws an error in the app instead of waiting on the server thread.
            entry("carpet", "carpet.script.api.Threading",
                    inServerTick("lambda$apply$0", "lambda$apply$1")),
            // The event player_switches_slot.
            entry("carpet", "net.minecraft.server.network.ServerGamePacketListenerImpl",
                    inServerTick("onUpdatedSelectedSLot")),
            // Rule optimizedTNT. Reading a block can wait for its chunk.
            entry("carpet", "carpet.helpers.OptimizedExplosion",
                    turn("doExplosionA")),
            // Rule fastRedstoneDust: its helper holds the running update, and its accessors wrote the field that
            // RedstoneWireSignalMixin no longer reads.
            entry("carpet", "net.minecraft.world.level.block.RedstoneWireBlock",
                    perThreadCopy("wireTurbo"),
                    fieldCalls("shouldSignal", WIRE_SIGNAL, "setWiresGivePower", "getWiresGivePower")),
            // Rule hopperCounters.
            entry("carpet", "carpet.helpers.HopperCounter",
                    monitor("add", "reset", "format", "getTotalItems")),
            // Command /profile.
            entry("carpet", "carpet.utils.CarpetProfiler",
                    shared("SECTION_STATS", "ENTITY_TIMES", "ENTITY_COUNT")),
            // The app function game_tick() runs a whole server tick inside the running one. The islands cannot take
            // part in it: the running one holds their claims.
            entry("carpet", "net.minecraft.server.MinecraftServer",
                    refused("forceTick", "carpet/script/exception/InternalExpressionException",
                            "'game_tick' does not work with Fabrolia: the regions of the world have ticks of their own")));

    private ModSharedState() {
    }

    /**
     * One class and what makes the state in it safe while all of {@code mods} are loaded.
     *
     * @param owners the class name; several if the mod moved the class between versions
     */
    record Entry(List<String> mods, List<String> owners, List<Change> changes) {
    }

    /** One change of a finished class. */
    interface Change {
        /** Applies the change; adds what the class does not have (any more) to {@code missing}. */
        void apply(ClassNode owner, List<String> missing);
    }

    /** Every class of the table: the targets {@code ModSharedStateMixin} has to declare. */
    public static Set<String> owners() {
        Set<String> owners = new TreeSet<>();
        for (Entry entry : ENTRIES) {
            owners.addAll(entry.owners());
        }
        return owners;
    }

    /** Every entry whose class is {@code owner} and whose mods are loaded. */
    static List<Entry> entries(String owner, Predicate<String> modLoaded) {
        List<Entry> entries = new ArrayList<>();
        for (Entry entry : ENTRIES) {
            if (entry.owners().contains(owner) && entry.mods().stream().allMatch(modLoaded)) {
                entries.add(entry);
            }
        }
        return entries;
    }

    /**
     * Whether {@code owner} has to be changed on this server.
     *
     * @param classExists whether a mod class is on the class path; a loaded mod with none of
     *                    an entry's classes moved it again, which is worth a warning
     */
    public static boolean wants(String owner, Predicate<String> modLoaded, Predicate<String> classExists) {
        List<Entry> entries = entries(owner, modLoaded);
        if (entries.isEmpty()) {
            return false;
        }
        if (owner.startsWith("net.minecraft.") || classExists.test(owner)) {
            return true;
        }
        for (Entry entry : entries) {
            if (entry.owners().getFirst().equals(owner) && entry.owners().stream().noneMatch(classExists)) {
                LOGGER.warn("Fabrolia does not know this version of {}: it has no class {}. State that mod"
                        + " shares between regions is not protected", entry.mods().getFirst(), owner);
            }
        }
        return false;
    }

    /** Applies the table to the finished class {@code owner}. */
    public static void apply(String owner, ClassNode target, Predicate<String> modLoaded) {
        for (Entry entry : entries(owner, modLoaded)) {
            List<String> missing = new ArrayList<>();
            for (Change change : entry.changes()) {
                change.apply(target, missing);
            }
            String mod = entry.mods().getFirst();
            if (missing.isEmpty()) {
                LOGGER.debug("Made the shared state of {} in {} safe for regions", mod, owner);
            } else {
                LOGGER.warn("Fabrolia does not know this version of {}: {} has no {}. State that mod"
                        + " shares between regions is not protected", mod, owner, String.join(", ", missing));
            }
        }
    }

    private static Entry entry(String mod, String owner, Change... changes) {
        return new Entry(List.of(mod), List.of(owner), List.of(changes));
    }

    /** The named methods run one at a time (static methods: for the class, others: per object). */
    static Change monitor(String... methods) {
        return (owner, missing) -> {
            for (String name : methods) {
                boolean found = false;
                for (MethodNode method : owner.methods) {
                    if (method.name.equals(name) && (method.access & Opcodes.ACC_ABSTRACT) == 0) {
                        method.access |= Opcodes.ACC_SYNCHRONIZED;
                        found = true;
                    }
                }
                if (!found) {
                    missing.add(name + "()");
                }
            }
        };
    }

    /** One thread at a time is inside the named methods of all entries; it gives way while it waits. */
    static Change turn(String... methods) {
        return (owner, missing) -> {
            for (String name : methods) {
                if (SharedTurnTransform.wrap(owner, name) == 0) {
                    missing.add(name + "()");
                }
            }
        };
    }

    /**
     * {@code MinecraftServer.isSameThread()} in the named methods is true in an island's tick, too. A handler that a
     * mixin of the mod put into a vanilla class is named without what Mixin puts before its name.
     */
    static Change inServerTick(String... methods) {
        return (owner, missing) -> {
            for (String name : methods) {
                int calls = 0;
                for (MethodNode method : owner.methods) {
                    if (!method.name.equals(name) && !method.name.endsWith("$" + name)) {
                        continue;
                    }
                    for (AbstractInsnNode node : method.instructions.toArray()) {
                        if (node instanceof MethodInsnNode call && call.owner.equals(SERVER)
                                && call.name.equals("isSameThread") && call.desc.equals("()Z")) {
                            method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                                    SERVER_TASKS, "inServerTick", "(L" + SERVER + ";)Z", false));
                            calls++;
                        }
                    }
                }
                if (calls == 0) {
                    missing.add("isSameThread() in " + name + "()");
                }
            }
        };
    }

    /** The method {@code name} only throws an {@code exception} with this message; the mod shows it to the user. */
    static Change refused(String name, String exception, String message) {
        return (owner, missing) -> {
            boolean found = false;
            for (MethodNode method : owner.methods) {
                if (!method.name.equals(name) || (method.access & Opcodes.ACC_ABSTRACT) != 0) {
                    continue;
                }
                method.instructions = new InsnList();
                method.tryCatchBlocks.clear();
                method.localVariables = null;
                method.instructions.add(new TypeInsnNode(Opcodes.NEW, exception));
                method.instructions.add(new InsnNode(Opcodes.DUP));
                method.instructions.add(new LdcInsnNode(message));
                method.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, exception, "<init>",
                        "(Ljava/lang/String;)V", false));
                method.instructions.add(new InsnNode(Opcodes.ATHROW));
                method.maxStack = 3;
                found = true;
            }
            if (!found) {
                missing.add(name + "()");
            }
        };
    }

    /** The map, set or list stored in each of the named fields becomes a concurrent one. */
    static Change shared(String... fields) {
        return stored(CONVERSIONS::get, fields);
    }

    /** The lists in the named fields change seldom, and an iteration sees them as they were when it began. */
    static Change copyOnWrite(String... fields) {
        return stored(ITERATED::get, fields);
    }

    /** One thread runs through the lists in the named fields and clears them while others add to them. */
    static Change handOff(String... fields) {
        return stored(Map.of("Ljava/util/List;", "handOff")::get, fields);
    }

    private static Change stored(UnaryOperator<String> conversions, String... fields) {
        return (owner, missing) -> {
            for (String name : fields) {
                FieldNode field = field(owner, name);
                if (field == null) {
                    missing.add(name);
                } else if (!field.desc.startsWith("Ljava/util/concurrent/")) {
                    String conversion = conversions.apply(field.desc);
                    if (conversion == null || convertStores(owner, field, conversion) == 0) {
                        missing.add(name + " as a plain collection");
                    }
                }
            }
        };
    }

    private static int convertStores(ClassNode owner, FieldNode field, String conversion) {
        int stores = 0;
        for (MethodNode method : owner.methods) {
            for (AbstractInsnNode node : method.instructions.toArray()) {
                if (node instanceof FieldInsnNode access && isAccess(access, owner.name, field.name, field.desc)
                        && (access.getOpcode() == Opcodes.PUTFIELD || access.getOpcode() == Opcodes.PUTSTATIC)) {
                    method.instructions.insertBefore(access, new MethodInsnNode(Opcodes.INVOKESTATIC,
                            COLLECTIONS, conversion, "(" + field.desc + ")" + field.desc, false));
                    stores++;
                }
            }
        }
        return stores;
    }

    /** Every thread has its own value of each of the named object fields, which hold an object or a {@code long}. */
    static Change perThread(String... fields) {
        return (owner, missing) -> {
            for (String name : fields) {
                FieldNode field = field(owner, name);
                if (field == null) {
                    missing.add(name);
                } else if (!field.desc.equals("Ljava/lang/ThreadLocal;")
                        && ((field.access & Opcodes.ACC_STATIC) != 0
                                || field.desc.length() == 1 && !field.desc.equals("J")
                                || redirectToThread(owner, field) == 0)) {
                    missing.add(name + " as an object field");
                }
            }
        };
    }

    private static int redirectToThread(ClassNode owner, FieldNode field) {
        boolean number = field.desc.equals("J");
        String value = number ? "J" : "Ljava/lang/Object;";
        int accesses = 0;
        for (MethodNode method : owner.methods) {
            for (AbstractInsnNode node : method.instructions.toArray()) {
                if (!(node instanceof FieldInsnNode access) || !isAccess(access, owner.name, field.name, field.desc)) {
                    continue;
                }
                InsnList replacement = new InsnList();
                replacement.add(new LdcInsnNode(field.name));
                if (access.getOpcode() == Opcodes.GETFIELD) {
                    replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD_FIELDS, number ? "getLong" : "get",
                            "(Ljava/lang/Object;Ljava/lang/String;)" + value, false));
                    if (!number) {
                        replacement.add(new TypeInsnNode(Opcodes.CHECKCAST, field.desc.startsWith("[") ? field.desc
                                : field.desc.substring(1, field.desc.length() - 1)));
                    }
                } else {
                    replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD_FIELDS, number ? "setLong" : "set",
                            "(Ljava/lang/Object;" + value + "Ljava/lang/String;)V", false));
                }
                replace(method, access, replacement);
                accesses++;
            }
        }
        return accesses;
    }

    /**
     * Every thread works with its own object in place of the one in {@code field}, made with the constructor that
     * takes the object the field belongs to.
     */
    static Change perThreadCopy(String field) {
        return (owner, missing) -> {
            int reads = 0;
            for (MethodNode method : owner.methods) {
                for (AbstractInsnNode node : method.instructions.toArray()) {
                    if (!(node instanceof FieldInsnNode access) || access.getOpcode() != Opcodes.GETFIELD
                            || !access.owner.equals(owner.name) || !access.name.equals(field)) {
                        continue;
                    }
                    method.instructions.insertBefore(access, new InsnNode(Opcodes.DUP));
                    InsnList own = new InsnList();
                    own.add(new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD_FIELDS, "copy",
                            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false));
                    own.add(new TypeInsnNode(Opcodes.CHECKCAST, access.desc.substring(1, access.desc.length() - 1)));
                    method.instructions.insert(access, own);
                    method.maxStack++;
                    reads++;
                }
            }
            if (reads == 0) {
                missing.add(field);
            }
        };
    }

    /**
     * The named accessors of a boolean object field call {@code set(boolean)} and {@code get()} of {@code helper}
     * instead, which keep one value for each thread.
     */
    static Change fieldCalls(String field, String helper, String... accessors) {
        return (owner, missing) -> {
            for (String name : accessors) {
                int accesses = 0;
                for (MethodNode method : owner.methods) {
                    for (AbstractInsnNode node : method.name.equals(name)
                            ? method.instructions.toArray() : new AbstractInsnNode[0]) {
                        if (!(node instanceof FieldInsnNode access) || !isAccess(access, owner.name, field, "Z")) {
                            continue;
                        }
                        boolean read = access.getOpcode() == Opcodes.GETFIELD;
                        InsnList replacement = new InsnList();
                        if (!read) {
                            replacement.add(new InsnNode(Opcodes.SWAP));
                        }
                        replacement.add(new InsnNode(Opcodes.POP));
                        replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, helper,
                                read ? "get" : "set", read ? "()Z" : "(Z)V", false));
                        method.instructions.insertBefore(access, replacement);
                        method.instructions.remove(access);
                        accesses++;
                    }
                }
                if (accesses == 0) {
                    missing.add(field + " in " + name + "()");
                }
            }
        };
    }

    /** Every thread has its own value of the static flag {@code field}, as the class of the entry sees it. */
    static Change perThreadFlag(String fieldOwner, String field) {
        return (owner, missing) -> {
            int accesses = 0;
            for (MethodNode method : owner.methods) {
                for (AbstractInsnNode node : method.instructions.toArray()) {
                    if (!(node instanceof FieldInsnNode access) || !isAccess(access, fieldOwner, field, "Z")) {
                        continue;
                    }
                    InsnList replacement = new InsnList();
                    replacement.add(new LdcInsnNode(fieldOwner + "." + field));
                    replacement.add(access.getOpcode() == Opcodes.GETSTATIC
                            ? new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD_FIELDS, "getFlag",
                                    "(Ljava/lang/String;)Z", false)
                            : new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD_FIELDS, "setFlag",
                                    "(ZLjava/lang/String;)V", false));
                    replace(method, access, replacement);
                    accesses++;
                }
            }
            if (accesses == 0) {
                missing.add("use of " + field);
            }
        };
    }

    /** Every thread has its own collection in place of the one in each of the named static fields. */
    static Change perThreadCollection(String... fields) {
        return (owner, missing) -> {
            for (String name : fields) {
                FieldNode field = field(owner, name);
                String collection = field == null ? null : THREAD_COLLECTIONS.get(field.desc);
                if (collection == null || replaceReads(owner, field, collection) == 0) {
                    missing.add(name + " as a plain static collection");
                }
            }
        };
    }

    /** In an island's tick, the maps in the named static fields are the island's own. */
    static Change perIslandMap(String... fields) {
        return (owner, missing) -> {
            for (String name : fields) {
                int reads = 0;
                for (MethodNode method : owner.methods) {
                    for (AbstractInsnNode node : method.instructions.toArray()) {
                        if (node instanceof FieldInsnNode access && access.getOpcode() == Opcodes.GETSTATIC
                                && isAccess(access, owner.name, name, "Ljava/util/Map;")) {
                            InsnList own = new InsnList();
                            own.add(new LdcInsnNode(owner.name + "." + name));
                            own.add(new MethodInsnNode(Opcodes.INVOKESTATIC, ISLAND_STATE, "map",
                                    "(Ljava/util/Map;Ljava/lang/String;)Ljava/util/Map;", false));
                            method.instructions.insert(access, own);
                            method.maxStack++;
                            reads++;
                        }
                    }
                }
                if (reads == 0) {
                    missing.add(name + " as a static map");
                }
            }
        };
    }

    private static int replaceReads(ClassNode owner, FieldNode field, String collection) {
        int reads = 0;
        for (MethodNode method : owner.methods) {
            for (AbstractInsnNode node : method.instructions.toArray()) {
                if (node instanceof FieldInsnNode access && access.getOpcode() == Opcodes.GETSTATIC
                        && isAccess(access, owner.name, field.name, field.desc)) {
                    InsnList replacement = new InsnList();
                    replacement.add(new LdcInsnNode(owner.name + "." + field.name));
                    replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD_FIELDS, collection,
                            "(Ljava/lang/String;)" + field.desc, false));
                    replace(method, access, replacement);
                    reads++;
                }
            }
        }
        return reads;
    }

    /** The replacements push one more operand (the field's name) than the access they replace. */
    private static void replace(MethodNode method, AbstractInsnNode access, InsnList replacement) {
        method.instructions.insertBefore(access, replacement);
        method.instructions.remove(access);
        method.maxStack++;
    }

    private static FieldNode field(ClassNode owner, String name) {
        for (FieldNode field : owner.fields) {
            if (field.name.equals(name)) {
                return field;
            }
        }
        return null;
    }

    private static boolean isAccess(FieldInsnNode access, String owner, String name, String desc) {
        return access.owner.equals(owner) && access.name.equals(name) && access.desc.equals(desc);
    }
}

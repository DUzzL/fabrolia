package com.axalotl.fabrolia.common.compat.mobs;

import org.objectweb.asm.Type;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.MINECRAFT;

/** What a static field may hold, and what may be called on it, without a second look. Everything else counts as a change. */
final class SharedTypes {
    private static final List<String> FIXED = List.of("java/util/UUID", "java/util/Random", "java/util/regex/Pattern", "java/time/", "java/math/", "java/nio/file/", "org/slf4j/", "org/apache/logging/", "net/fabricmc/fabric/api/event/Event", "net/neoforged/neoforge/registries/", "net/neoforged/neoforge/common/ModConfigSpec",
            "com/mojang/serialization/", MINECRAFT + "resources/", MINECRAFT + "tags/", MINECRAFT + "sounds/",
            MINECRAFT + "core/Holder", MINECRAFT + "core/Registry", MINECRAFT + "core/registries/", MINECRAFT + "core/Vec3i",
            MINECRAFT + "core/particles/", MINECRAFT + "core/component/DataComponentType", MINECRAFT + "network/syncher/EntityData",
            MINECRAFT + "network/chat/Component", MINECRAFT + "network/codec/", MINECRAFT + "network/protocol/",
            MINECRAFT + "world/effect/MobEffect", MINECRAFT + "world/phys/Vec3", MINECRAFT + "world/phys/AABB",
            MINECRAFT + "world/entity/EntityDimensions", MINECRAFT + "world/entity/ai/Brain$Provider",
            MINECRAFT + "world/entity/ai/memory/MemoryModuleType", MINECRAFT + "world/entity/ai/sensing/SensorType",
            MINECRAFT + "world/entity/ai/attributes/Attribute", MINECRAFT + "world/entity/schedule/Activity",
            MINECRAFT + "world/item/crafting/Ingredient", MINECRAFT + "world/level/gamerules/GameRule", MINECRAFT + "advancements/", MINECRAFT + "world/phys/shapes/",
            MINECRAFT + "util/StringRepresentable", MINECRAFT + "world/level/block/SoundType",
            MINECRAFT + "world/level/block/state/", MINECRAFT + "world/level/gameevent/", MINECRAFT + "util/valueproviders/", MINECRAFT + "util/context/");
    private static final Set<String> VALUES = Set.of("java/lang/String", "java/lang/Integer", "java/lang/Long", "java/lang/Short", "java/lang/Byte",
            "java/lang/Character", "java/lang/Boolean", "java/lang/Float", "java/lang/Double", "java/lang/Number", "java/lang/Class", "java/lang/Void",
            MINECRAFT + "core/BlockPos", MINECRAFT + "world/level/ChunkPos");
    /** The game has one object of each of these. */
    private static final List<String> SINGLE = List.of(MINECRAFT + "world/entity/EntityType", MINECRAFT + "world/level/block/Block",
            MINECRAFT + "world/level/block/state/BlockBehaviour", MINECRAFT + "world/item/Item", MINECRAFT + "world/effect/MobEffect", "java/lang/Enum",
            MINECRAFT + "world/level/material/Fluid", MINECRAFT + "core/particles/ParticleType", MINECRAFT + "world/item/alchemy/Potion",
            MINECRAFT + "world/entity/ai/attributes/Attribute", MINECRAFT + "world/entity/schedule/Activity",
            MINECRAFT + "world/entity/ai/memory/MemoryModuleType", MINECRAFT + "world/entity/ai/sensing/SensorType");
    /** What a level or the server hands out and an island may use like a vanilla mob does. */
    private static final Pattern NEAR = Pattern.compile("getNearest.*|getNearby.*|getEntitiesOfClass|getEntityCollisions|getBlockCollisions|getCollisions"
            + "|create.*|spawn.*|clip.*|getChunk.*|getChunkSource|find.*|getRandom");
    private static final List<String> OWN = List.of(MINECRAFT + "util/RandomSource", MINECRAFT + "world/damagesource/", MINECRAFT + "world/DifficultyInstance",
            MINECRAFT + "world/phys/", MINECRAFT + "world/level/storage/loot/", MINECRAFT + "world/item/", MINECRAFT + "world/flag/",
            MINECRAFT + "world/attribute/", MINECRAFT + "util/profiling/", MINECRAFT + "world/level/pathfinder/", MINECRAFT + "world/level/biome/",
            MINECRAFT + "world/level/dimension/", MINECRAFT + "world/level/lighting/", MINECRAFT + "world/level/levelgen/", MINECRAFT + "world/ticks/",
            MINECRAFT + "world/entity/ai/village/poi/", MINECRAFT + "world/entity/ai/navigation/", MINECRAFT + "world/entity/player/", MINECRAFT + "server/packs/", MINECRAFT + "server/level/ChunkMap",
            MINECRAFT + "server/ReloadableServerRegistries", MINECRAFT + "world/level/storage/SavedDataStorage");
    /** Lazy or reordering lookups are changes: only plain ones are listed. */
    private static final Set<String> READS = Set.of("get", "getFirst", "getLast", "getOrDefault", "getInt", "getLong", "getFloat", "getDouble", "getBoolean",
            "getKey", "getValue", "getIntKey", "getLongKey", "getIntValue", "getLongValue", "getObject", "contains", "containsKey", "containsValue", "containsAll",
            "size", "isEmpty", "isPresent", "indexOf", "lastIndexOf", "peek", "element", "iterator", "listIterator", "spliterator", "values", "keySet",
            "entrySet", "asList", "asMap", "subList", "hashCode", "equals", "toString", "forEach", "hasNext", "next", "nextInt", "nextLong", "stream", "map",
            "mapToObj", "mapToInt", "mapToDouble", "flatMap", "filter", "sorted", "distinct", "limit", "skip", "collect", "toList", "toArray", "findFirst",
            "findAny", "anyMatch", "allMatch", "noneMatch", "count", "sum", "min", "max", "reduce", "boxed", "orElse", "orElseGet", "orElseThrow",
            "ifPresent", "ifPresentOrElse", "key", "value", "reversed", "inverse", "first", "last", "left", "right");
    private static final Pattern ENGINE_READ = Pattern.compile("(get|is|has|contains|matches|copy|size|as|to)([A-Z](?!.*(And|OrCreate|OrPut|OrCompute)[A-Z]?).*)?"
            + "|test|equals|hashCode|value|key|unwrap.*|x|y|z|canBe.*|canExpire|position|distance.*|closer.*");

    private SharedTypes() {}

    /** Every island has the same level and server, and with them what a mod adds to these. */
    static boolean world(MobAnalysis jar, String type) throws IOException {
        return type.startsWith(MINECRAFT + "world/level/chunk/") && !type.endsWith("/BulkSectionAccess") || type.startsWith(MINECRAFT) && (type.endsWith("LevelAccessor") || type.endsWith("LevelReader"))
                || jar.is(type, MINECRAFT + "world/level/Level") || jar.is(type, MINECRAFT + "server/MinecraftServer");
    }

    static boolean near(String method, String desc) {
        return NEAR.matcher(method).matches() || method.startsWith("getEntities") && desc.contains("AABB;");
    }

    static boolean own(String type) { return OWN.stream().anyMatch(type::startsWith); }

    /** Can change although it came out of something fixed, such as a holder or a constant lookup. */
    static boolean mutable(MobAnalysis jar, String type) throws IOException {
        if (type.startsWith(MINECRAFT)) return type.contains("Mutable") || type.startsWith(MINECRAFT + "nbt/");
        return type.startsWith("[") || (container(type) && !function(Type.getObjectType(type)) || jar.known(type) && !jar.functional(type)) && !fixed(jar, Type.getObjectType(type));
    }

    static boolean looksUp(String method) { return method.startsWith("get") && !method.contains("OrCreate") || method.startsWith("has"); }

    /** One object for all islands, whichever way a mod gets hold of it. */
    static boolean single(MobAnalysis jar, String type) throws IOException {
        for (String base : SINGLE) if (jar.is(type, base)) return true;
        return false;
    }

    /** Parts of the server that only Main may change. */
    static boolean engine(String type) {
        return type.startsWith(MINECRAFT + "world/scores/") || type.startsWith(MINECRAFT + "server/bossevents/") || type.startsWith(MINECRAFT + "server/players/")
                || type.endsWith("/ServerScoreboard") || type.endsWith("/CommandStorage") || type.endsWith("/GameRules") || type.endsWith("/ServerAdvancementManager");
    }

    static boolean fixed(MobAnalysis jar, Type type) throws IOException {
        if (type.getSort() < Type.ARRAY) return true;
        if (type.getSort() == Type.ARRAY) return false;
        String name = type.getInternalName();
        // The value of an attribute or an effect belongs to one entity.
        if (name.endsWith("Instance") || name.endsWith("/GameRules")) return false;
        if (VALUES.contains(name) || FIXED.stream().anyMatch(name::startsWith)) return true;
        // An enum of a mod can have fields that change.
        // What a mod adds to one of the single objects counts by the field.
        return single(jar, name) || jar.immutable(name);
    }

    static boolean fixedArguments(MobAnalysis jar, String desc) throws IOException {
        for (var type : Type.getArgumentTypes(desc)) if (!fixed(jar, type)) return false;
        return true;
    }

    static boolean container(String owner) {
        return owner.startsWith("java/util/") || owner.startsWith("it/unimi/dsi/fastutil/") || owner.startsWith("com/google/common/collect/");
    }

    static boolean reads(String owner, String method, String desc) {
        if (owner.startsWith(MINECRAFT) || owner.startsWith("net/neoforged/neoforge/")) return ENGINE_READ.matcher(method).matches();
        if (owner.startsWith("[")) return method.equals("clone");
        if (owner.equals("java/lang/ThreadLocal")) return method.equals("get");
        // WeakHashMap reads also expunge dead entries and mutate the table.
        if (owner.equals("java/util/WeakHashMap") || owner.equals("java/util/SplittableRandom") || !container(owner) && !owner.startsWith("com/mojang/datafixers/util/")
                && !owner.equals("java/lang/Iterable") && !owner.equals("java/lang/Object")) return false;
        return READS.contains(method) && (!method.equals("size") && !method.equals("toArray") || !desc.startsWith("([") && !desc.startsWith("(I"));
    }

    /** A new container of what it gets. */
    static boolean wraps(String owner, String method) {
        return (container(owner) || owner.equals("com/mojang/datafixers/util/Pair")) && (method.equals("of") || method.equals("ofNullable") || method.startsWith("singleton"));
    }

    static boolean writesFile(String owner, String method) {
        return owner.equals("java/nio/file/Files") && method.matches("write.*|new.*(Writer|Stream|Channel)|create.*|delete.*|move|copy|set.*")
                || owner.startsWith("java/io/") && (owner.endsWith("OutputStream") && owner.contains("File") || owner.endsWith("FileWriter") || owner.endsWith("RandomAccessFile"));
    }

    /** Calls that only look at their arguments. */
    static boolean looks(String owner, String method) {
        return owner.startsWith("java/lang/String") && !method.equals("getChars") || owner.startsWith("org/slf4j/") || owner.startsWith("org/apache/logging/")
                || owner.equals(MINECRAFT + "util/Util") && method.startsWith("getRandom")
                || owner.equals("org/apache/commons/lang3/ArrayUtils") && (method.equals("indexOf") || method.equals("contains"))
                || owner.endsWith("/EntityReference") && method.equals("of") || owner.equals("java/util/Objects") || owner.equals("java/util/Arrays") && method.equals("binarySearch")
                || owner.equals("java/util/Collections") && method.equals("disjoint") || owner.startsWith("java/util/") && (method.startsWith("unmodifiable") || method.equals("copyOf")
                || method.equals("equals") || method.equals("hashCode") || method.equals("contentEquals") || method.equals("stream"))
                || container(owner) && Set.of("contains", "containsKey", "containsValue", "indexOf", "get", "getOrDefault", "equals").contains(method);
    }

    /** The engine does not change what it gets in these. */
    static boolean settings(Type type) {
        return type.getSort() == Type.OBJECT && (type.getInternalName().endsWith("/TargetingConditions") || type.getInternalName().endsWith("/AttributeSupplier"));
    }

    static boolean function(Type type) {
        if (type.getSort() != Type.OBJECT) return false;
        String name = type.getInternalName();
        return name.startsWith("java/util/function/") || name.startsWith("kotlin/jvm/functions/") || name.equals("java/util/Comparator") || name.equals("java/util/stream/Collector")
                || name.startsWith("it/unimi/dsi/fastutil/") && (name.endsWith("Function") || name.endsWith("Consumer") || name.endsWith("Predicate"));
    }
}

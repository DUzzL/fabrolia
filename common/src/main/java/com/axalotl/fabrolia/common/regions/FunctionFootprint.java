package com.axalotl.fabrolia.common.regions;

import net.minecraft.resources.Identifier;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * What a piece of datapack code reads and writes, and how much of it is <em>far</em>: beyond the island of the entity
 * a root line runs for. Everything else belongs to that entity or stands near it, where the island head keeps
 * vanilla's order by itself. {@link FunctionFootprints} collects it, {@link FunctionPlanner} compares it.
 */
final class FunctionFootprint {

    static final String SCORE = "score", FAKE = "fake player", TAG = "tag", TEAM = "team", ADVANCEMENT = "advancement",
            STORAGE = "storage", BLOCKS = "blocks", WORLD = "world", EXISTENCE = "existence of", POSITION = "position of",
            DATA = "data of", INVENTORY = "inventory of", EFFECTS = "effects of", HEALTH = "health of",
            ATTRIBUTE = "attributes of", EXPERIENCE = "experience of", GAME_MODE = "game mode of", RECIPES = "recipes of",
            SPAWN_POINT = "spawn point of";
    static final String ANY = "*";
    static final String PLAYER = "minecraft:player";
    /** Any entity but a player. */
    static final String NO_PLAYER = "!" + PLAYER;

    /** An entity's own data holds these too. */
    private static final Set<String> IN_ENTITY_DATA = Set.of(INVENTORY, EFFECTS, HEALTH, ATTRIBUTE, EXPERIENCE,
            GAME_MODE, RECIPES, SPAWN_POINT);

    /** One piece of state. The name {@code *} stands for every name of the family, the family {@code *} for everything. */
    record Key(String family, String name) {
        static final Key EVERYTHING = new Key(ANY, ANY);

        Key {
            if (family.equals(STORAGE) || family.equals(ADVANCEMENT)) name = id(name);
        }

        boolean touches(Key other) {
            if (family.equals(ANY) || other.family.equals(ANY)) return true;
            boolean same = family.equals(other.family)
                    || family.equals(DATA) && IN_ENTITY_DATA.contains(other.family)
                    || other.family.equals(DATA) && IN_ENTITY_DATA.contains(family);
            return same && (name.equals(other.name) || includes(name, other.name) || includes(other.name, name));
        }

        private static boolean includes(String all, String one) {
            return all.equals(ANY) || all.equals(NO_PLAYER) && !one.equals(PLAYER);
        }

        @Override
        public String toString() {
            return family.equals(ANY) ? "anything" : name.equals(ANY) ? "any " + family : family + " " + name;
        }
    }

    /** {@code foo} and {@code minecraft:foo} are the same id; anything else than an id stays as it is. */
    static String id(String text) {
        Identifier id = Identifier.tryParse(text);
        return id == null ? text : id.toString();
    }

    final Set<Key> reads = new LinkedHashSet<>();
    final Set<Key> writes = new LinkedHashSet<>();
    final Set<Key> farReads = new LinkedHashSet<>();
    final Set<Key> farWrites = new LinkedHashSet<>();

    void read(boolean near, String family, String name) {
        Key key = new Key(family, name);
        reads.add(key);
        if (!near) farReads.add(key);
    }

    void write(boolean near, String family, String name) {
        Key key = new Key(family, name);
        writes.add(key);
        if (!near) farWrites.add(key);
    }

    /** Code nobody can look into: a macro, a command of another mod. */
    void everything() {
        read(false, ANY, ANY);
        write(false, ANY, ANY);
    }

    void addAll(FunctionFootprint other) {
        reads.addAll(other.reads);
        writes.addAll(other.writes);
        farReads.addAll(other.farReads);
        farWrites.addAll(other.farWrites);
    }

    /** Why the order between this code and {@code other} matters, or null. */
    String dependsOn(FunctionFootprint other, Collection<Key> ignored) {
        return conflict(reads, writes, other, ignored);
    }

    /** The same for what this code does beyond its own island only. */
    String farDependsOn(FunctionFootprint other, Collection<Key> ignored) {
        return conflict(farReads, farWrites, other, ignored);
    }

    private static String conflict(Set<Key> reads, Set<Key> writes, FunctionFootprint other, Collection<Key> ignored) {
        Key key = common(writes, other.reads, ignored);
        if (key != null) return "writes " + key + ", which is read by";
        key = common(reads, other.writes, ignored);
        if (key != null) return "reads " + key + ", which is written by";
        key = common(writes, other.writes, ignored);
        if (key != null) return "writes " + key + ", which is also written by";
        return null;
    }

    private static Key common(Set<Key> mine, Set<Key> theirs, Collection<Key> ignored) {
        for (Key key : mine) {
            if (ignored.contains(key)) continue;
            // The usual case needs no walk: one set lookup.
            if (theirs.contains(key)) return key;
            for (Key other : theirs) {
                if (key.touches(other) && !ignored.contains(other)) return key.family.equals(ANY) ? other : key;
            }
        }
        return null;
    }
}

package com.axalotl.fabrolia.common.utils;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.Scoreboard;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Which members of one entity lookup hold each scoreboard tag, and where each stands in the
 * lookup's encounter order, so a selector can visit the entities that could match instead of all.
 *
 * <p>The lookup's linked id map stays the only truth about membership: every write to it goes
 * through {@link #put} and {@link #remove}, and members' tag sets report their own changes. A
 * member's {@code order} therefore sorts exactly as the map iterates.
 */
public final class SelectorIndex {
    /** Set once some entity is where its index cannot follow it; walking the lookup stays exact. */
    private static volatile boolean closed;
    private static final ClassValue<Boolean> ENTITY_NAME = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getScoreboardName").getDeclaringClass() == Entity.class;
            } catch (ReflectiveOperationException | LinkageError | SecurityException unavailable) {
                return false;
            }
        }
    };
    private static final Comparator<SmallMembershipSet<?>> ENCOUNTER =
            (first, second) -> Long.compare(first.order, second.order);
    private static final Entity[] NOBODY = new Entity[0];

    private final HashMap<String, ReferenceOpenHashSet<SmallMembershipSet<?>>> tagged = new HashMap<>();
    /** Members whose score holder name need not be their UUID string (players, overrides). */
    private final ReferenceOpenHashSet<SmallMembershipSet<?>> named = new ReferenceOpenHashSet<>();
    private long lastOrder;
    private int members;

    /** Duck for the entity lookup. */
    public interface Indexed {
        SelectorIndex fabrolia$selectorIndex();
    }

    /** Duck for the scoreboard: how many names hold any score. */
    public interface Holders {
        int fabrolia$holderCount();
    }

    /**
     * A type test that also carries the selector it scans for.
     *
     * @param scoreboard the scoreboard to list holders from, or {@code null} to leave scores to the walk
     */
    public record Query<T extends Entity>(EntityTypeTest<Entity, T> test, List<Predicate<Entity>> predicates,
                                          @Nullable Scoreboard scoreboard) implements EntityTypeTest<Entity, T> {
        @Override public T tryCast(Entity entity) {
            return test.tryCast(entity);
        }

        @Override public Class<? extends Entity> getBaseClass() {
            return test.getBaseClass();
        }
    }

    /** {@code test}, carrying the selector if some of its leading predicates can be looked up. */
    public static <T extends Entity> EntityTypeTest<Entity, T> query(
            EntityTypeTest<Entity, T> test, List<Predicate<Entity>> predicates, @Nullable Scoreboard scoreboard) {
        if (closed || !SelectorAbsence.nativeLookups()) return test;
        for (int i = 0; ; i++) {
            SelectorAbsence.Gate gate = SelectorAbsence.gateAt(predicates, i);
            if (gate == null) return test;
            if (gate.tag != null || gate.objectives != null && scoreboard != null) {
                return new Query<>(test, predicates, scoreboard);
            }
        }
    }

    /**
     * The only members that can pass {@code query}, in the lookup's encounter order, or
     * {@code null} when the lookup has to be walked. Every predicate ahead of the one looked up only
     * reads, so leaving out the other members changes nothing but the time it takes.
     */
    public Entity @Nullable [] candidates(Query<?> query, Function<UUID, ? extends @Nullable Object> byUuid) {
        if (closed) return null;
        List<Predicate<Entity>> predicates = query.predicates();
        boolean tags = SelectorAbsence.tagsTracked();
        SelectorAbsence.Gate scores = null;
        synchronized (this) {
            int limit = this.members >> 2;
            ReferenceOpenHashSet<SmallMembershipSet<?>> fewest = null;
            for (int i = 0; ; i++) {
                SelectorAbsence.Gate gate = SelectorAbsence.gateAt(predicates, i);
                if (gate == null) break;
                if (scores == null && gate.objectives != null) scores = gate;
                if (gate.tag == null || !tags) continue;
                ReferenceOpenHashSet<SmallMembershipSet<?>> holders = this.tagged.get(gate.tag);
                if (holders == null) return NOBODY;
                if (holders.size() <= limit && (fewest == null || holders.size() < fewest.size())) fewest = holders;
            }
            if (fewest != null) return inOrder(fewest.toArray(new SmallMembershipSet<?>[0]), fewest.size());
        }
        return scores == null || query.scoreboard() == null || !SelectorNameTransform.uuidNames() ? null
                : scored(scores.objectives, query.scoreboard(), byUuid);
    }

    private Entity @Nullable [] scored(List<String> objectives, Scoreboard scoreboard,
                                       Function<UUID, ? extends @Nullable Object> byUuid) {
        // Listing one objective visits every holder, which pays off only while they are few.
        if (!(scoreboard instanceof Holders all) || all.fabrolia$holderCount() > this.members >> 2) return null;
        Collection<PlayerScoreEntry> fewest = null;
        for (String name : objectives) {
            Objective objective = scoreboard.getObjective(name);
            if (objective == null) return NOBODY;
            Collection<PlayerScoreEntry> entries = scoreboard.listPlayerScores(objective);
            if (entries.isEmpty()) return NOBODY;
            if (fewest == null || entries.size() < fewest.size()) fewest = entries;
        }
        synchronized (this) {
            SmallMembershipSet<?>[] found = new SmallMembershipSet<?>[this.named.size() + fewest.size()];
            int count = 0;
            for (SmallMembershipSet<?> member : this.named) found[count++] = member;
            for (PlayerScoreEntry entry : fewest) {
                UUID id = uuid(entry.owner());
                if (id == null || !(byUuid.apply(id) instanceof Entity entity)) continue;
                SmallMembershipSet<?> member = SelectorAbsence.trackedTags(entity);
                if (member != null && member.home == this && !this.named.contains(member)
                        && entry.owner().equals(entity.getScoreboardName())) {
                    found[count++] = member;
                }
            }
            return inOrder(found, count);
        }
    }

    private static @Nullable UUID uuid(String name) {
        if (name.length() != 36 || name.charAt(8) != '-' || name.charAt(13) != '-'
                || name.charAt(18) != '-' || name.charAt(23) != '-') return null;
        try {
            return UUID.fromString(name);
        } catch (IllegalArgumentException notAUuid) {
            return null;
        }
    }

    private static Entity[] inOrder(SmallMembershipSet<?>[] found, int count) {
        if (count == 0) return NOBODY;
        Arrays.sort(found, 0, count, ENCOUNTER);
        Entity[] result = new Entity[count];
        for (int i = 0; i < count; i++) result[i] = found[i].owner;
        return result;
    }

    /** {@code byId.put(id, entity)}, keeping the index in step. */
    public synchronized <T> void put(Int2ObjectMap<T> byId, int id, T entity) {
        T previous = byId.put(id, entity);
        if (previous == entity) return;
        // A linked map keeps a replaced key where it stood.
        long order = previous == null ? ++this.lastOrder : leave(previous);
        join(entity, order);
    }

    /** {@code byId.remove(id)}, keeping the index in step. */
    public synchronized <T> void remove(Int2ObjectMap<T> byId, int id) {
        T removed = byId.remove(id);
        if (removed != null) leave(removed);
    }

    private void join(Object value, long order) {
        this.members++;
        if (!(value instanceof Entity entity)) return;
        SmallMembershipSet<String> tags = SelectorAbsence.trackedTags(entity);
        // A member of two lookups would report its tag changes to only one of them.
        if (tags == null || tags.home != null) {
            closed = true;
            return;
        }
        tags.owner = entity;
        tags.order = order;
        tags.home = this;
        if (!tags.isEmpty()) {
            for (String tag : tags) tagged(tags, tag);
        }
        if (!ENTITY_NAME.get(entity.getClass())) this.named.add(tags);
    }

    /** The order the departing member had. */
    private long leave(Object value) {
        this.members--;
        if (!(value instanceof Entity entity)) return ++this.lastOrder;
        SmallMembershipSet<String> tags = SelectorAbsence.trackedTags(entity);
        if (tags == null || tags.home != this) {
            closed = true;
            return ++this.lastOrder;
        }
        if (!tags.isEmpty()) {
            for (String tag : tags) untagged(tags, tag);
        }
        this.named.remove(tags);
        tags.home = null;
        tags.owner = null;
        return tags.order;
    }

    synchronized void tagged(SmallMembershipSet<?> member, String tag) {
        this.tagged.computeIfAbsent(tag, ignored -> new ReferenceOpenHashSet<>()).add(member);
    }

    synchronized void untagged(SmallMembershipSet<?> member, String tag) {
        ReferenceOpenHashSet<SmallMembershipSet<?>> holders = this.tagged.get(tag);
        if (holders != null && holders.remove(member) && holders.isEmpty()) this.tagged.remove(tag);
    }

    /** The owner of {@code tags} takes another UUID: its name can no longer be found by UUID. */
    public static void renamed(Set<String> tags) {
        if (tags instanceof SmallMembershipSet<?> member && member.home != null) member.home.ownName(member);
    }

    private synchronized void ownName(SmallMembershipSet<?> member) {
        this.named.add(member);
    }
}

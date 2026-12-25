package com.axalotl.fabrolia.common.utils;

import net.minecraft.world.entity.schedule.Activity;

import net.minecraft.world.entity.Entity;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serial;
import java.util.HashSet;
import java.util.Iterator;

/**
 * A {@link HashSet} that also keeps up to two members in its own fields. A brain almost always
 * holds CORE and one more activity, and most entities have no scoreboard tag or one or two, so
 * {@link #contains} answers from this object instead of walking map, table and node, each a
 * likely cache miss when thousands of entities are visited in turn.
 *
 * <p>The HashSet stays the only source of truth: iteration order, equality, bulk operations and
 * fail-fast iterators are its own. Every way to change it ends in {@link #add}, {@link #remove},
 * {@link #clear} or the iterator's remove, and each of those updates the fields after the set.
 * A member never leaves its field while it is in the set.
 *
 * <p>Only {@link String} and {@link Activity} are kept or looked up here, because their hash and
 * equality never change and run no foreign code. Any other member turns the fields off and any
 * other key goes straight to the HashSet, so its methods are called exactly as HashSet calls them.
 *
 * <p>Not thread-safe, exactly like HashSet: only the thread that owns the entity may write it.
 */
public final class SmallMembershipSet<E> extends HashSet<E> {
    @Serial
    private static final long serialVersionUID = 1L;

    /** In {@link #first}: some member is not in a field, so only the HashSet can answer. */
    private static final Object SEE_HASH_SET = new Object();

    // null marks a free field: a null member is never kept here. A freed field's hash is stale,
    // which is harmless because no key equals null.
    private transient Object first;
    private transient Object second;
    private transient int firstHash;
    private transient int secondHash;
    // HashSet.readObject populates its table before this class gets control.
    // A member can query that partial set through a back-reference in readResolve.
    private transient boolean ready = true;
    private transient int version;
    // Set while the entity owning these scoreboard tags is a member of an indexed lookup.
    transient SelectorIndex home;
    transient Entity owner;
    transient long order;

    /**
     * What a mixin should store where vanilla creates {@code created}. A set type or contents
     * another mod put there are its behavior and are kept.
     */
    public static <E> HashSet<E> inPlaceOf(HashSet<E> created) {
        return created.getClass() == HashSet.class && created.isEmpty() ? new SmallMembershipSet<>() : created;
    }

    @Override
    public boolean contains(Object key) {
        Object kept = first;
        if (!ready || kept == SEE_HASH_SET || !hasFixedHash(key)) return super.contains(key);
        // Most entities have no tag; without this line they would be slower than with a HashSet.
        if (kept == null && second == null) return false;
        // Activities are shared instances, so a hit rarely needs the hash.
        if (key == kept || key == second) return true;
        int hash = key.hashCode();
        return hash == firstHash && key.equals(kept) || hash == secondHash && key.equals(second);
    }

    /** Differs after any change of the members, so an answer derived from them can be reused until then. */
    public int version() {
        return version;
    }

    @Override
    public boolean add(E member) {
        if (!super.add(member)) return false;
        version++;
        keep(member);
        if (home != null && member instanceof String tag) home.tagged(this, tag);
        return true;
    }

    @Override
    public boolean remove(Object member) {
        // While every member sits in a field, a miss there is a miss in the set.
        if (ready && first != SEE_HASH_SET && hasFixedHash(member) && !contains(member)) return false;
        if (!super.remove(member)) return false;
        version++;
        forgetRemoved();
        reportRemoved(member);
        return true;
    }

    @Override
    public void clear() {
        if (home != null) {
            for (Object member : this) reportRemoved(member);
        }
        super.clear();
        version++;
        first = null;
        second = null;
    }

    @Override
    public Iterator<E> iterator() {
        Iterator<E> members = super.iterator();
        return new Iterator<>() {
            private E current;

            @Override
            public boolean hasNext() {
                return members.hasNext();
            }

            @Override
            public E next() {
                return current = members.next();
            }

            @Override
            public void remove() {
                members.remove();
                version++;
                forgetRemoved();
                reportRemoved(current);
            }
        };
    }

    /** A copy belongs to nobody: its changes must not reach the original's index. */
    @Override
    @SuppressWarnings("unchecked")
    public Object clone() {
        SmallMembershipSet<E> copy = (SmallMembershipSet<E>) super.clone();
        copy.home = null;
        copy.owner = null;
        return copy;
    }

    private void reportRemoved(Object member) {
        if (home != null && member instanceof String tag) home.untagged(this, tag);
    }

    private static boolean hasFixedHash(Object object) {
        if (object == null) return false;
        Class<?> type = object.getClass();
        return type == String.class || type == Activity.class;
    }

    private void keep(Object member) {
        if (member instanceof String tag) SelectorAbsence.tagAdded(tag);
        if (first == SEE_HASH_SET) return;
        if (!hasFixedHash(member)) {
            first = SEE_HASH_SET;
        } else if (first == null) {
            firstHash = member.hashCode();
            first = member;
        } else if (second == null) {
            secondHash = member.hashCode();
            second = member;
        } else {
            first = SEE_HASH_SET;
        }
    }

    private void forgetRemoved() {
        if (isEmpty()) {
            first = null;
            second = null;
        } else if (first != SEE_HASH_SET) {
            if (first != null && !super.contains(first)) first = null;
            if (second != null && !super.contains(second)) second = null;
        }
    }

    /** HashSet restores its members without calling {@link #add}. */
    @Serial
    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
        in.defaultReadObject();
        first = second = null;
        for (E member : this) keep(member);
        ready = true;
    }
}

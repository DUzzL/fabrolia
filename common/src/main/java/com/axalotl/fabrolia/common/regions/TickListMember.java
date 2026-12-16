package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.atomic.AtomicReference;

/**
 * An entity's place in one level's {@code EntityTickList} (implemented by EntityMixin).
 *
 * <p>The list numbers its members under its own monitor the way its linked map orders them:
 * a new key takes the next number, a re-put of the same entity keeps its number, and a value
 * replaced under the same key hands its number to the new value. Removal clears the place.
 * Island entity passes sort their own regions' members by this number instead of filtering a
 * copy of the whole level list (RegionizedServer#tickIslandEntitiesInVanillaOrder).
 */
public interface TickListMember {
    /** One membership, swapped as a whole: the list and the member's number in it. */
    record Place(Object list, long seq) {}

    AtomicReference<Place> fabrolia$tickListPlace();

    /** The member's number in {@code list}, or 0 when it is not in that list. */
    static long seq(Object member, Object list) {
        Place place = ((TickListMember) member).fabrolia$tickListPlace().get();
        return place != null && place.list() == list ? place.seq() : 0L;
    }

    /**
     * Under {@code list}'s monitor, after its map's {@code put(id, added)} returned
     * {@code previous}.
     *
     * @return the list's last number after this put
     */
    static long put(Object list, long lastSeq, Object previous, Object added) {
        if (previous == added) {
            if (seq(added, list) == 0L) throw new IllegalStateException("EntityTickList member lost its place");
            return lastSeq;
        }
        if (previous == null) {
            ((TickListMember) added).fabrolia$tickListPlace().set(new Place(list, ++lastSeq));
            return lastSeq;
        }
        // The linked map keeps the key's place for the new value.
        long seq = seq(previous, list);
        if (seq == 0L) throw new IllegalStateException("replaced EntityTickList member had no place");
        leave(previous, list);
        ((TickListMember) added).fabrolia$tickListPlace().set(new Place(list, seq));
        return lastSeq;
    }

    /**
     * Under {@code list}'s monitor, after its map removed {@code removed}. A place the member
     * already took in another list stays.
     */
    static void leave(Object removed, Object list) {
        AtomicReference<Place> ref = ((TickListMember) removed).fabrolia$tickListPlace();
        Place place = ref.get();
        if (place != null && place.list() == list) ref.compareAndSet(place, null);
    }
}

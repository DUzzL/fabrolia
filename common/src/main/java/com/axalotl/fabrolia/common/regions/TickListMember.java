package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Entity's sequence number in one level's {@code EntityTickList} (implemented by EntityMixin),
 * updated under the list's monitor so island entity passes can sort their own members in vanilla order.
 */
public interface TickListMember {
    record Place(Object list, long seq) {}

    AtomicReference<Place> fabrolia$tickListPlace();

    /** Sequence number in {@code list}, or 0 if not in that list. */
    static long seq(Object member, Object list) {
        Place place = ((TickListMember) member).fabrolia$tickListPlace().get();
        return place != null && place.list() == list ? place.seq() : 0L;
    }

    /** Under {@code list}'s monitor, after {@code put(id, added)} returned {@code previous}. */
    static long put(Object list, long lastSeq, Object previous, Object added) {
        if (previous == added) {
            if (seq(added, list) == 0L) throw new IllegalStateException("EntityTickList member lost its place");
            return lastSeq;
        }
        if (previous == null) {
            ((TickListMember) added).fabrolia$tickListPlace().set(new Place(list, ++lastSeq));
            return lastSeq;
        }
        // Linked map keeps the key's slot for the replacement value.
        long seq = seq(previous, list);
        if (seq == 0L) throw new IllegalStateException("replaced EntityTickList member had no place");
        leave(previous, list);
        ((TickListMember) added).fabrolia$tickListPlace().set(new Place(list, seq));
        return lastSeq;
    }

    /** Under {@code list}'s monitor after removal; leaves any place already taken in another list intact. */
    static void leave(Object removed, Object list) {
        AtomicReference<Place> ref = ((TickListMember) removed).fabrolia$tickListPlace();
        Place place = ref.get();
        if (place != null && place.list() == list) ref.compareAndSet(place, null);
    }
}

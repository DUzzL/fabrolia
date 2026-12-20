package com.axalotl.fabrolia.common.regions;

/** Scheduling provenance, independent of the native scheduler's own comparator. */
public final class TickOrderKey {
    static final int MAX_AGE = 127;
    private static final int PHASE_SHIFT = 3 + 7; // priority and age
    private static final int SLOT_SHIFT = 4 + PHASE_SHIFT;
    private static final long STEP_MASK = (1L << SLOT_SHIFT) - 1;

    private TickOrderKey() {}

    static long prefix(long slot, int phase, int priority, int age) {
        return ((((slot << 4) | phase) << 3 | priority) << 7) | (MAX_AGE - age);
    }

    static long slot(long prefix) {
        return prefix >>> SLOT_SHIFT;
    }

    static int age(long slot, Tag tag) {
        return tag == null ? MAX_AGE : (int) Math.clamp(slot - slot(tag.prefix), 0L, MAX_AGE);
    }

    private static int compareBase(long a, long roundA, long b, long roundB) {
        int comparison = Long.compare(slot(a), slot(b));
        if (comparison == 0) comparison = Long.compare(roundA, roundB);
        if (comparison == 0) comparison = Long.compare(a, b);
        return comparison;
    }

    /** Normalize the serial prefix before allocating the one tag that escapes. */
    static final class Sequence {
        private Tag last;

        Tag next(long prefix, long round, int wave, Tag parent, long source) {
            long sequence = 0;
            if (last != null && last.comparePrefix(prefix, round, wave) >= 0) {
                prefix = last.prefix;
                round = last.round;
                wave = last.wave();
                sequence = last.sequence + 1;
            }
            return last = Tag.create(prefix, round, sequence, wave, parent, source);
        }
    }

    /** A root records the source order; a child copies the immediate parent's sequence
     * into the same field. No tag references a scheduled tick or a parent chain. */
    public static sealed class Tag implements Comparable<Tag> permits Event, Child {
        private final long prefix, round, sequence, source;

        private Tag(long prefix, long round, long sequence, long source) {
            this.prefix = prefix;
            this.round = round;
            this.sequence = sequence;
            this.source = source;
        }

        static Tag create(long prefix, long round, long sequence, int wave, Tag parent, long source) {
            if (((prefix >>> PHASE_SHIFT) & 15) == OrderIds.BLOCK_EVENTS) {
                return new Event(prefix, round, sequence, wave);
            }
            return parent == null ? new Tag(prefix, round, sequence, source)
                    : new Child(prefix, round, sequence, parent);
        }

        long prefix() { return prefix; }
        long sequence() { return sequence; }

        private int wave() { return this instanceof Event e ? e.wave : 0; }

        private int comparePrefix(long other, long otherRound, int otherWave) {
            int comparison = compareBase(prefix, round, other, otherRound);
            return comparison == 0 ? Integer.compare(wave(), otherWave) : comparison;
        }

        @Override
        public final int compareTo(Tag other) {
            int comparison = comparePrefix(other.prefix, other.round, other.wave());
            if (comparison != 0) return comparison;
            if (this instanceof Child a) {
                if (!(other instanceof Child b)) return other.source == Long.MAX_VALUE ? -1 : 1;
                comparison = compareBase(a.parentPrefix, a.parentRound, b.parentPrefix, b.parentRound);
                if (comparison == 0) comparison = a.compareRun(b);
                if (comparison == 0) comparison = compareEvents(a.event, b.event);
            } else if (other instanceof Child) {
                return source == Long.MAX_VALUE ? 1 : -1;
            }
            if (comparison == 0) comparison = Long.compare(source, other.source);
            return comparison == 0 ? Long.compare(sequence, other.sequence) : comparison;
        }

        private static int compareEvents(Tag a, Tag b) {
            if (a == b) return 0;
            if (a == null) return 1;
            if (b == null) return -1;
            return a.comparePrefix(b.prefix, b.round, b.wave());
        }
    }

    /** Only a real event starts a wave. Its slot and round distinguish different drains. */
    private static final class Event extends Tag {
        final int wave;

        Event(long prefix, long round, long sequence, int wave) {
            super(prefix, round, sequence, Long.MAX_VALUE);
            this.wave = wave;
        }
    }

    private static final class Child extends Tag {
        final long parentPrefix, parentRound;
        final long change, changeRound;
        final Event event;

        Child(long prefix, long round, long sequence, Tag parent) {
            super(prefix, round, sequence, parent.sequence);
            parentPrefix = parent.prefix;
            parentRound = parent.round;
            // Compress equal steps without dropping an intervening admission
            // round. An event in the same slot still sorts after block ticks.
            if (!(parent instanceof Child p)) {
                change = Long.MAX_VALUE;
                changeRound = 0;
            } else if (p.parentRound == parentRound && (p.parentPrefix & STEP_MASK) == (parentPrefix & STEP_MASK)) {
                change = p.change;
                changeRound = p.changeRound;
            } else {
                change = p.parentPrefix;
                changeRound = p.parentRound;
            }
            // The age field in the prefix saturates. The origin does not expire: it
            // always costs at most one shared leaf, even for a self-rescheduling clock.
            event = parent instanceof Event e ? e : parent instanceof Child c ? c.event : null;
        }

        private int changeDirection() {
            int byRound = Long.compare(changeRound, parentRound);
            return byRound != 0 ? byRound : Long.compare(change & STEP_MASK, parentPrefix & STEP_MASK);
        }

        // Only compared for equal parent prefixes. An earlier-ranked deviation
        // sorts before a steady continuation, a later-ranked one after. The most
        // recent deviation decides first, then the step itself for a shared slot.
        private int compareRun(Child other) {
            if (change == other.change && changeRound == other.changeRound) return 0;
            if (change == Long.MAX_VALUE) return 1;
            if (other.change == Long.MAX_VALUE) return -1;
            int side = changeDirection();
            int otherSide = other.changeDirection();
            if (side != otherSide) return Integer.compare(side, otherSide);
            int bySlot = Long.compare(slot(change), slot(other.change));
            return bySlot == 0 ? compareBase(change, changeRound, other.change, other.changeRound) : side * bySlot;
        }
    }
}

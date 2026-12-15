package com.axalotl.fabrolia.common.regions;

/** Scheduling provenance, independent of the native scheduler's own comparator. */
public final class TickOrderKey {
    static final int MAX_AGE = 127;
    private static final int SLOT_SHIFT = 14; // 4 phase, 3 priority and 7 age bits.

    private TickOrderKey() {}

    static long prefix(long slot, int phase, int priority, int age) {
        return ((((slot << 4) | phase) << 3 | priority) << 7) | (MAX_AGE - age);
    }

    static long slot(long prefix) {
        return prefix >>> SLOT_SHIFT;
    }

    static int age(long slot, Tag tag) {
        return tag == null ? MAX_AGE : (int) Math.clamp(slot - slot(tag.stamp.prefix), 0L, MAX_AGE);
    }

    /** The round is the resolver's rank round. Block event depth preserves the vanilla queue's
     *  breadth-first ordering when several generations schedule work in the same phase. */
    record Stamp(long prefix, long round, long sequence, int blockEventDepth, long blockEventSlot)
            implements Comparable<Stamp> {
        Stamp(long prefix, long round, long sequence) {
            this(prefix, round, sequence, 0, 0);
        }

        boolean hasRecentBlockEvent(long slot) {
            return blockEventDepth > 0 && slot >= blockEventSlot && slot - blockEventSlot <= MAX_AGE;
        }

        int comparePrefix(Stamp other) {
            int comparison = Long.compare(slot(prefix), slot(other.prefix));
            if (comparison == 0) comparison = Long.compare(round, other.round);
            if (comparison == 0) comparison = Long.compare(prefix, other.prefix);
            return comparison;
        }

        @Override
        public int compareTo(Stamp other) {
            int comparison = comparePrefix(other);
            if (comparison == 0) comparison = Integer.compare(blockEventDepth, other.blockEventDepth);
            return comparison == 0 ? Long.compare(sequence, other.sequence) : comparison;
        }
    }

    static final class Sequence {
        private Stamp last;

        Stamp next(Stamp candidate) {
            if (last == null || candidate.comparePrefix(last) > 0) last = candidate;
            else last = new Stamp(last.prefix, last.round, last.sequence + 1,
                    candidate.blockEventDepth, candidate.blockEventSlot);
            return last;
        }
    }

    /** The immediate parent's stamp is detached from its own ancestry. */
    public record Tag(Stamp stamp, Stamp parent, long source) implements Comparable<Tag> {
        @Override
        public int compareTo(Tag other) {
            int comparison = stamp.comparePrefix(other.stamp);
            if (comparison != 0) return comparison;
            if (parent != null && other.parent != null) comparison = parent.compareTo(other.parent);
            else if (parent != null) comparison = other.source == Long.MAX_VALUE ? -1 : 1;
            else if (other.parent != null) comparison = source == Long.MAX_VALUE ? 1 : -1;
            else comparison = Long.compare(source, other.source);
            if (comparison == 0) comparison = Integer.compare(stamp.blockEventDepth, other.stamp.blockEventDepth);
            return comparison == 0 ? Long.compare(stamp.sequence, other.stamp.sequence) : comparison;
        }
    }
}

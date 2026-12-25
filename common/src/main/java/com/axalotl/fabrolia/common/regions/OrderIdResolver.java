package com.axalotl.fabrolia.common.regions;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

/** All collection and ranking is Main-only. Each ring has a single producer. */
final class OrderIdResolver {
    private static final Logger LOGGER = LogUtils.getLogger();
    static final int RING_SIZE = 2048;
    static final int MAX_DRAIN = 16384;
    static final int MAX_PENDING = 32768;
    static final long ADMISSION_DELAY = 3;
    static final long MAX_AGE = 6;
    static final int MAX_ITEM_PENDING_TICKS = 8;
    // An island without a ranked unit for this many slots loses its carry (one minute at 20 TPS).
    static final long ISLAND_ORDER_RETENTION = 1200;

    record Key(int phase, int priority, boolean tagged, long order, long source,
               TickOrderKey.Tag schedule) implements Comparable<Key> {
        Key(int phase, int priority, boolean tagged, long order) {
            this(phase, priority, tagged, order, 0);
        }

        Key(int phase, int priority, boolean tagged, long order, long source) {
            this(phase, priority, tagged, order, source, null);
        }

        @Override
        public int compareTo(Key other) {
            int comparison = Integer.compare(phase, other.phase);
            if (comparison == 0) comparison = Integer.compare(priority, other.priority);
            if (comparison == 0) comparison = Boolean.compare(tagged, other.tagged);
            if (comparison != 0) return comparison;
            if (schedule != null && other.schedule != null) return schedule.compareTo(other.schedule);
            comparison = Boolean.compare(schedule != null, other.schedule != null);
            if (comparison == 0 && tagged) comparison = Long.compare(source, other.source);
            return comparison == 0 ? Long.compare(order, other.order) : comparison;
        }
    }

    private interface Entry {}

    static final class Lifetime {
        volatile boolean stopped;
    }

    static final class LevelToken {
        private final Lifetime lifetime;
        volatile boolean closed;

        LevelToken(Lifetime lifetime) {
            this.lifetime = lifetime;
        }

        boolean closed() {
            return closed || lifetime.stopped;
        }
    }

    enum State { PENDING, CLAIMED, RANKED, FAILED }

    static class Unit implements Entry {
        private static final VarHandle STATE;
        static {
            try {
                STATE = MethodHandles.lookup().findVarHandle(Unit.class, "state", State.class);
            } catch (ReflectiveOperationException exception) {
                throw new ExceptionInInitializerError(exception);
            }
        }

        final long slot;
        final int dimension;
        final long island;
        final long sequence;
        final LevelToken level;
        volatile long sealedCut = Long.MAX_VALUE;
        volatile boolean rejected;
        private volatile State state = State.PENDING;
        // Main-only staged record count.
        int staged;
        // The producer stamps the round at admission, including failed rounds and the round a
        // topology successor takes in its predecessors' last slot.
        long repeat;

        Unit(long slot, int dimension, long island, long sequence, LevelToken level) {
            this.slot = slot;
            this.dimension = dimension;
            this.island = island;
            this.sequence = sequence;
            this.level = level;
        }

        State state() {
            State current = state;
            return current == State.PENDING && level.closed() ? State.FAILED : current;
        }

        boolean fail() {
            return state == State.PENDING && STATE.compareAndSet(this, State.PENDING, State.FAILED);
        }

        /** True once the producing island no longer exists (retired or merged away). */
        boolean abandoned() {
            return false;
        }

        boolean claimRanks() {
            return !level.closed() && STATE.compareAndSet(this, State.PENDING, State.CLAIMED);
        }

        boolean publishRanks() {
            return STATE.compareAndSet(this, State.CLAIMED, State.RANKED);
        }
    }

    record AllocationTrace(long nano, long logical, long publishedSlot, int publishedTick, long deadlineNanos) {}

    static final class Record implements Entry {
        final Unit unit;
        final ItemOrderPhase item;
        final int realId;
        final AllocationTrace trace;
        Key key;
        int localIndex;
        int nativeIndex;
        int slotIndex;
        // Slot and slot-local position encoded for diagnostics, never read by an item.
        long rank;
        int orderId;
        int phaseOffset;

        Record(Unit unit, ItemOrderPhase item, int realId, Key key, AllocationTrace trace) {
            this.unit = unit;
            this.item = item;
            this.realId = realId;
            this.key = key;
            this.trace = trace;
        }

        void trace(long wallSlot) {
            if (trace == null) return;
            LOGGER.info("ORDER_ALLOC real={} nano={} L={} publishedG={} publishedTick={} deadline={} G={} dim={} phase={} priority={} sub={} island={} unit={} seq={} batch={} resolvedG={} resolvedNano={} id={} phaseOffset={} eff={}",
                    realId, trace.nano(), trace.logical(), trace.publishedSlot(), trace.publishedTick(),
                    trace.deadlineNanos(), unit.slot, unit.dimension, key.phase(), key.priority(),
                    key.order(), unit.island, unit.sequence, localIndex, unit.slot, wallSlot, System.nanoTime(), rank, phaseOffset,
                    orderId + phaseOffset);
        }
    }

    static final class Lane {
        private final Thread owner;
        private final Entry[] ring = new Entry[RING_SIZE];
        private volatile long read;
        private volatile long write;
        private volatile long dropped;
        private volatile long pendingSkips;
        private long drainEnd;
        private boolean exited;

        Lane(Thread owner) {
            this.owner = owner;
        }

        boolean hasRoom() {
            return write - read < RING_SIZE;
        }

        void drop() {
            dropped++;
        }

        void pendingSkip() {
            pendingSkips++;
        }

        private void append(Entry entry) {
            long index = write;
            ring[(int) index & (RING_SIZE - 1)] = entry;
            write = index + 1;
        }

        void append(Record record) {
            if (record.unit.state() != State.PENDING || !hasRoom()) {
                record.unit.fail();
                drop();
            } else {
                append((Entry) record);
            }
        }
    }

    private static final class Slot {
        final ArrayList<Unit> units = new ArrayList<>();
        final ArrayList<Record> records = new ArrayList<>();
        // A full slot sheds its heaviest island once; later overflow fails only the arriving unit.
        boolean shed;

        int size() {
            return units.size() + records.size();
        }
    }

    private record IslandId(int dimension, long island) {
        IslandId(Unit unit) {
            this(unit.dimension, unit.island);
        }
    }

    /**
     * Main-only per-island carry keeping vanilla phase steps across slot boundaries.
     * The vanilla step from previous tail T to next group's first record N adjusts the native step
     * by records of both slots whose side of T/N differs between rank and native order. Carry stores
     * T's published shift minus T's rank-order part; the next group adds N's part. Chains only
     * through consecutive ranked units (failed/missing units, out-of-order ranking, or
     * {@link #ISLAND_ORDER_RETENTION} idle slots restart at native phase).
     */
    private static final class IslandOrder {
        final ArrayList<Record> group = new ArrayList<>();
        // Latest ranked unit and carry after its tail (tail shift minus rank correction, real ID, slot IDs).
        long sequence = -1;
        int deviation;
        boolean hasDeviation;
        int tailReal;
        int[] tailSlotIds;
        long seen;
        // Per slot while ranking.
        boolean carries;
        int carry;
        long last;
        boolean behind;
        boolean lastFailed;

        void enter(long first, long now) {
            // Checked at use: an unswept stale entry is still expired.
            boolean fresh = now - seen <= ISLAND_ORDER_RETENTION;
            seen = now;
            behind = sequence >= first;
            carries = hasDeviation && fresh && sequence == first - 1;
            carry = carries ? deviation : 0;
            last = first - 1;
        }

        void include(long unitSequence, boolean failed) {
            if (failed || unitSequence != last + 1) carries = false;
            last = unitSequence;
            lastFailed = failed;
        }

        /** Passes carry through a ranked unit with no eligible records. */
        void pass() {
            if (behind) return; // A later slot of this island ranked first.
            sequence = last;
            hasDeviation = carries && !lastFailed;
            if (!hasDeviation) tailSlotIds = null;
        }

        void commit(int tailDeviation, int tailRealId, int[] slotIds) {
            if (behind) return; // A later slot of this island ranked first.
            sequence = last;
            hasDeviation = !lastFailed;
            deviation = tailDeviation & 3;
            tailReal = tailRealId;
            tailSlotIds = hasDeviation ? slotIds : null;
        }

        int preferredOffset(Record first, int[] slotIds) {
            if (!carries) return 0;
            int correction = first.slotIndex - first.nativeIndex
                    + countAfter(tailSlotIds, first.realId) + countBefore(slotIds, tailReal);
            return Math.floorMod(carry + correction, 4);
        }
    }

    /** Native IDs in allocation order, compared relative to the first one. */
    static int[] nativeIds(ArrayList<Record> nativeOrder) {
        int[] ids = new int[nativeOrder.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = nativeOrder.get(i).realId;
        return ids;
    }

    static int countAfter(int[] ids, int id) {
        if (ids == null || ids.length == 0) return 0;
        return ids.length - firstAbove(ids, id - ids[0], true);
    }

    static int countBefore(int[] ids, int id) {
        if (ids == null || ids.length == 0) return 0;
        return firstAbove(ids, id - ids[0], false);
    }

    private static int firstAbove(int[] ids, int relative, boolean strict) {
        int low = 0;
        int high = ids.length;
        while (low < high) {
            int middle = (low + high) >>> 1;
            int value = ids[middle] - ids[0];
            if (strict ? value <= relative : value < relative) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    /** Modular real-ID chronology per unit with monotonic phase keys; keys do not cross units. */
    static void normalize(ArrayList<Record> records) {
        int origin = records.getFirst().realId;
        records.sort(Comparator.comparingLong((Record record) -> record.unit.sequence)
                .thenComparingInt(record -> record.realId - origin));
        Unit unit = null;
        Key high = null;
        for (int i = 0; i < records.size(); i++) {
            Record record = records.get(i);
            if (record.unit != unit) {
                unit = record.unit;
                high = record.key;
            }
            if (record.key.compareTo(high) > 0) high = record.key;
            record.key = high;
            record.localIndex = i;
        }
    }

    /**
     * Rank order within a closed slot: round 0 of all islands interleaves by phase key,
     * then round 1, etc. Topology successors in predecessors' slot take the next round,
     * so island order is never inverted by phase keys.
     */
    private static final Comparator<Record> ORDER = Comparator.comparingInt((Record record) -> record.unit.dimension)
            .thenComparingLong(record -> record.unit.repeat)
            .thenComparing(record -> record.key)
            .thenComparingLong(record -> record.unit.island)
            .thenComparingLong(record -> record.unit.sequence)
            .thenComparingInt(record -> record.localIndex);

    record Stats(long records, long lateRecords, long pendingSkips, long forcedCloses,
                 long dropped, long expiredGroups, long rejectedProducers, long deferredFrames,
                 int pending, int producers, long abandonedUnits, long phaseAlignedUnits, long phaseConflicts,
                 long movedRecords) {}

    private final Lifetime lifetime = new Lifetime();
    private final AtomicReferenceArray<Lane> lanes;
    private final Lane[] cutLanes;
    private final LongAdder rejectedProducers = new LongAdder();
    private final LongAdder unregisteredSkips = new LongAdder();
    private final LongAdder unregisteredDrops = new LongAdder();
    private final TreeMap<Long, Slot> pending = new TreeMap<>();
    // Pressure can discard a slot before admissions close. Reject subsequent
    // admissions to that slot until a closing cut has seen all their markers.
    private final TreeSet<Long> rejectedSlots = new TreeSet<>();
    private final ArrayList<Record> ready = new ArrayList<>();
    private final HashMap<IslandId, IslandOrder> islands = new HashMap<>();
    private final ArrayList<IslandOrder> rankedIslands = new ArrayList<>();
    private long nextIslandSweep;
    private enum Pass { START, DRAIN, RANK, TRIM }
    private Pass pass = Pass.START;
    private int cutIndex;
    private long nextRankSlot;
    private volatile long cut;
    private volatile long closedAdmissions = -1;
    private long cutWall;
    private int stagedEntries;
    private int pendingCount;
    private long records;
    private long lateRecords;
    private long forcedCloses;
    private long dropped;
    private long pendingSkips;
    private long expiredGroups;
    private long abandonedUnits;
    private long phaseAlignedUnits;
    private long phaseConflicts;
    private long movedRecords;
    private long deferredFrames;
    private int rankedLastAdvance;

    OrderIdResolver(int maxLanes) {
        lanes = new AtomicReferenceArray<>(maxLanes);
        cutLanes = new Lane[maxLanes];
    }

    LevelToken levelToken() {
        return new LevelToken(lifetime);
    }

    long cut() {
        return cut;
    }

    Lane register(Thread thread) {
        if (lifetime.stopped) return null;
        Lane lane = null;
        for (int i = 0; i < lanes.length(); i++) {
            if (lanes.get(i) != null) continue;
            if (lane == null) lane = new Lane(thread);
            if (lanes.compareAndSet(i, null, lane)) {
                if (!lifetime.stopped) return lane;
                lanes.compareAndSet(i, lane, null);
                return null;
            }
        }
        rejectedProducers.increment(); // Cold registration only.
        return null;
    }

    long admissibleSlot(long proposedSlot) {
        return Math.max(proposedSlot, closedAdmissions + 1);
    }

    void admit(Lane lane, Unit unit) {
        if (lane == null || !lane.hasRoom()) {
            unit.fail();
            return;
        }
        if (unit.slot <= closedAdmissions) {
            unit.rejected = true;
            unit.fail();
            return;
        }
        // A successful admission either precedes Main's floor publication or
        // belongs to a still-open slot. Publish before rechecking the floor.
        lane.append(unit);
        if (unit.slot <= closedAdmissions) {
            unit.rejected = true;
            unit.fail();
        }
    }

    void seal(Unit unit) {
        // Read the cut only after all member publishers have joined. A seal
        // from before a cut guarantees that the cut captures all its writes.
        unit.sealedCut = cut;
    }

    void unregisteredSkip() {
        unregisteredSkips.increment();
    }

    void unregisteredDrop() {
        unregisteredDrops.increment();
    }

    private void beginCut(long wallSlot) {
        cutWall = wallSlot;
        closedAdmissions = Math.max(closedAdmissions, wallSlot - ADMISSION_DELAY);
        cut++;
        for (int i = 0; i < lanes.length(); i++) {
            Lane lane = lanes.get(i);
            if (lane == null) continue;
            lane.exited = !lane.owner.isAlive();
            lane.drainEnd = lane.write;
            cutLanes[i] = lane;
        }
        cutIndex = 0;
        nextRankSlot = 0;
        pass = Pass.DRAIN;
    }

    void advance(long wallSlot) {
        rankedLastAdvance = 0;
        if (pass == Pass.START) beginCut(wallSlot);
        if (pass == Pass.DRAIN) {
            if (!drainCut()) {
                deferredFrames++;
                return;
            }
            pass = Pass.RANK;
        }
        if (pass == Pass.RANK) {
            if (!rankClosedSlots(wallSlot)) {
                deferredFrames++;
                return;
            }
            pass = Pass.TRIM;
        }
        if (!trim()) {
            deferredFrames++;
            return;
        }
        pass = Pass.START;
    }

    private boolean drainCut() {
        int budget = MAX_DRAIN;
        for (; cutIndex < cutLanes.length; cutIndex++) {
            Lane lane = cutLanes[cutIndex];
            if (lane == null) continue;
            long index = lane.read;
            int count = (int) Math.min(lane.drainEnd - index, budget);
            long end = index + count;
            for (; index < end; index++) {
                int offset = (int) index & (RING_SIZE - 1);
                Entry entry = lane.ring[offset];
                lane.ring[offset] = null;
                accept(entry);
            }
            lane.read = end;
            budget -= count;
            if (end != lane.drainEnd) return false;
            if (lane.exited) {
                dropped += lane.dropped;
                pendingSkips += lane.pendingSkips;
                lanes.set(cutIndex, null);
            }
            cutLanes[cutIndex] = null;
        }
        return true;
    }

    private void accept(Entry entry) {
        Record record = entry instanceof Record allocation ? allocation : null;
        Unit unit = record == null ? (Unit) entry : record.unit;
        if (record != null) records++;
        boolean rejectedSlot = !rejectedSlots.isEmpty() && rejectedSlots.contains(unit.slot);
        if (rejectedSlot) unit.fail();
        if (rejectedSlot || unit.rejected || unit.state() != State.PENDING) {
            if (record != null) {
                dropped++;
                if (unit.slot <= cutWall - MAX_AGE) lateRecords++;
            }
            return;
        }
        Slot slot = pending.computeIfAbsent(unit.slot, ignored -> new Slot());
        if (slot.size() >= MAX_DRAIN && !shed(slot)) {
            unit.fail();
        }
        if (unit.state() != State.PENDING) {
            // The arriving unit failed above or belonged to the shed island.
            if (record != null) dropped++;
            return;
        }
        // An entire frozen cut can spill into staging. Reclaim ready slots
        // before applying the retained staging cap, even for a continued cut.
        if (record == null) slot.units.add(unit);
        else {
            slot.records.add(record);
            unit.staged++;
            pendingCount++;
        }
        stagedEntries++;
    }

    /** Fails the heaviest island in a full slot once and compacts; returns whether room was made. */
    private boolean shed(Slot slot) {
        if (slot.shed) return false;
        slot.shed = true;
        HashMap<IslandId, int[]> weight = new HashMap<>();
        IslandId heaviest = null;
        int most = 0;
        for (Unit unit : slot.units) {
            if (unit.state() != State.PENDING) continue;
            var key = new IslandId(unit);
            int[] sum = weight.computeIfAbsent(key, ignored -> new int[1]);
            sum[0] += unit.staged;
            if (sum[0] > most) {
                most = sum[0];
                heaviest = key;
            }
        }
        if (heaviest == null) return false;
        for (Unit unit : slot.units) {
            if (unit.dimension == heaviest.dimension() && unit.island == heaviest.island()) unit.fail();
        }
        int records = slot.records.size();
        slot.records.removeIf(record -> record.unit.state() != State.PENDING);
        int removedRecords = records - slot.records.size();
        int units = slot.units.size();
        slot.units.removeIf(unit -> unit.state() != State.PENDING);
        dropped += removedRecords;
        pendingCount -= removedRecords;
        stagedEntries -= removedRecords + units - slot.units.size();
        return slot.size() < MAX_DRAIN;
    }

    /** True if unit is admitted, unsealed, pending, and its island still exists. */
    private boolean holdsSlot(Unit unit) {
        if (unit.rejected || unit.sealedCut < cut || unit.state() != State.PENDING) return false;
        if (unit.abandoned()) {
            // A retired or merged-away island never seals its open unit.
            if (unit.fail()) abandonedUnits++;
            return false;
        }
        return true;
    }

    /**
     * Ranks closed slots without partial ranking. A slot with an open unit younger than MAX_AGE
     * waits while later slots proceed (out-of-order ranking only resets overlapping islands' carry).
     */
    private boolean rankClosedSlots(long wallSlot) {
        int rankBudget = MAX_DRAIN;
        int scanBudget = MAX_DRAIN;
        var iterator = pending.tailMap(nextRankSlot, true).entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            long g = entry.getKey();
            if (g > closedAdmissions) break;
            nextRankSlot = g;
            Slot slot = entry.getValue();
            if (slot.units.size() > scanBudget) return false;
            scanBudget -= slot.units.size();
            boolean open = false;
            for (Unit unit : slot.units) {
                if (holdsSlot(unit)) {
                    open = true;
                    break;
                }
            }
            if (!open || cutWall - g >= MAX_AGE) {
                if (slot.size() > rankBudget) return false;
                rankBudget -= slot.size();
                if (open) forcedCloses++;
                iterator.remove();
                remove(slot);
                rank(slot, wallSlot);
            }
            nextRankSlot = g + 1;
        }
        return true;
    }

    private void rank(Slot slot, long wallSlot) {
        slot.units.sort(Comparator.comparingInt((Unit unit) -> unit.dimension)
                .thenComparingLong(unit -> unit.island).thenComparingLong(unit -> unit.sequence));
        Unit previous = null;
        IslandOrder island = null;
        for (Unit unit : slot.units) {
            if (unit.sealedCut >= cut) {
                if (unit.fail()) expiredGroups++;
            } else {
                unit.claimRanks();
            }
            if (previous != null && previous.dimension == unit.dimension && previous.island == unit.island) {
                // Count admitted rounds even when one has already failed.
                unit.repeat = Math.max(unit.repeat, previous.repeat + 1);
            } else {
                island = islands.computeIfAbsent(new IslandId(unit), ignored -> new IslandOrder());
                island.enter(unit.sequence, cutWall);
                rankedIslands.add(island);
            }
            island.include(unit.sequence, unit.state() != State.CLAIMED);
            previous = unit;
        }
        for (Record record : slot.records) {
            Unit unit = record.unit;
            if (unit.state() == State.CLAIMED) {
                islands.get(new IslandId(unit)).group.add(record);
                ready.add(record);
            }
        }
        // Index native vs. rank order so only eligible allocations move and native gaps keep their width.
        int[] slotIds = null;
        if (!ready.isEmpty()) {
            int origin = ready.getFirst().realId;
            ready.sort(Comparator.comparingInt(record -> record.realId - origin));
            for (int i = 0; i < ready.size(); i++) ready.get(i).nativeIndex = i;
            slotIds = nativeIds(ready);
        }
        for (IslandOrder order : rankedIslands) {
            if (!order.group.isEmpty()) normalize(order.group);
        }
        ready.sort(ORDER);
        for (int i = 0; i < ready.size(); i++) ready.get(i).slotIndex = i;

        for (IslandOrder order : rankedIslands) {
            ArrayList<Record> group = order.group;
            if (group.isEmpty()) {
                order.pass();
                continue;
            }
            Record first = group.getFirst();
            int preferred = order.preferredOffset(first, slotIds);
            int rotations = ItemOrderPhase.ALL_PHASES;
            for (Record record : group) {
                record.orderId = record.realId + (record.slotIndex - first.slotIndex)
                        - (record.nativeIndex - first.nativeIndex);
                if (record.item != null) rotations &= record.item.compatibleRotations(record.orderId);
            }
            // Prefer carried deviation; fall back to first rotation compatible with pre-ranking reads.
            int offset = rotations == 0 ? 0
                    : (rotations & 1 << preferred) != 0 ? preferred : Integer.numberOfTrailingZeros(rotations);
            if (rotations != 0 && offset != preferred) phaseAlignedUnits++;
            boolean conflict = rotations == 0;
            for (Record record : group) {
                int candidate = rotations == 0 ? record.realId : record.orderId + offset;
                int published = record.item == null ? candidate : record.item.publish(candidate, record.realId);
                if (published != candidate) conflict = true;
                record.phaseOffset = published - record.orderId;
                if (published != record.realId) movedRecords++;
            }
            if (conflict) phaseConflicts++;
            // Carry from the last published item (or last record if none) with its rank-order correction.
            Record tail = group.getLast();
            for (int i = group.size() - 1; i >= 0; i--) {
                if (group.get(i).item != null) {
                    tail = group.get(i);
                    break;
                }
            }
            order.commit(tail.orderId + tail.phaseOffset - tail.realId
                    - (tail.slotIndex - tail.nativeIndex), tail.realId, slotIds);
            group.clear();
        }
        rankedIslands.clear();
        for (Unit unit : slot.units) unit.publishRanks();
        for (Record record : ready) {
            record.rank = record.unit.slot * MAX_DRAIN + record.slotIndex + 1;
            rankedLastAdvance++;
            record.trace(wallSlot);
        }
        dropped += slot.records.size() - ready.size();
        ready.clear();
    }

    private boolean trim() {
        // Completed cut saw all admissions through closedAdmissions; rejected slots below it need no guard.
        if (!rejectedSlots.isEmpty()) rejectedSlots.headSet(closedAdmissions, true).clear();
        if (cutWall >= nextIslandSweep) {
            nextIslandSweep = cutWall + ISLAND_ORDER_RETENTION;
            islands.values().removeIf(order -> order.seen < cutWall - ISLAND_ORDER_RETENTION);
        }
        int budget = MAX_DRAIN;
        while (stagedEntries > MAX_PENDING) {
            var entry = pending.lastEntry();
            Slot slot = entry.getValue();
            if (slot.size() > budget) return false;
            budget -= slot.size();
            pending.pollLastEntry();
            if (entry.getKey() > closedAdmissions) rejectedSlots.add(entry.getKey());
            remove(slot);
            discard(slot);
        }
        return true;
    }

    private void remove(Slot slot) {
        stagedEntries -= slot.size();
        pendingCount -= slot.records.size();
    }

    private void discard(Slot slot) {
        for (Unit unit : slot.units) unit.fail();
        for (Record record : slot.records) record.unit.fail();
        dropped += slot.records.size();
    }

    void closeLevel(LevelToken level) {
        level.closed = true;
    }

    void stop() {
        lifetime.stopped = true;
        for (int i = 0; i < lanes.length(); i++) {
            lanes.set(i, null);
            cutLanes[i] = null;
        }
        pending.clear();
        rejectedSlots.clear();
        islands.clear();
        pendingCount = 0;
        stagedEntries = 0;
    }

    int rankedLastAdvance() {
        return rankedLastAdvance;
    }

    Stats stats() {
        long laneDrops = dropped;
        long laneSkips = pendingSkips;
        int producers = 0;
        for (int i = 0; i < lanes.length(); i++) {
            Lane lane = lanes.get(i);
            if (lane == null) continue;
            laneDrops += lane.dropped;
            laneSkips += lane.pendingSkips;
            producers++;
        }
        return new Stats(records, lateRecords, laneSkips + unregisteredSkips.sum(), forcedCloses,
                laneDrops + unregisteredDrops.sum(), expiredGroups, rejectedProducers.sum(), deferredFrames, pendingCount, producers, abandonedUnits,
                phaseAlignedUnits, phaseConflicts, movedRecords);
    }
}

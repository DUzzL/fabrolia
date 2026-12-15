package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OrderIdFix6Test {
    private final OrderIdResolver resolver = new OrderIdResolver(2);
    private final OrderIdResolver.LevelToken level = resolver.levelToken();
    private final OrderIdResolver.Lane lane = resolver.register(Thread.currentThread());

    private OrderIdResolver.Unit admit(long slot, long island, long sequence) {
        var unit = new OrderIdResolver.Unit(slot, 0, island, sequence, level);
        resolver.admit(lane, unit);
        return unit;
    }

    private OrderIdResolver.Record record(OrderIdResolver.Unit unit, int id, long order) {
        var record = new OrderIdResolver.Record(unit, new ItemOrderPhase(unit), id,
                new OrderIdResolver.Key(1, 0, false, order), null);
        lane.append(record);
        return record;
    }

    private static int operand(OrderIdResolver.Record record) {
        return (int) record.item.read(record.realId, 10);
    }

    @Test
    void consecutiveUnitsCarryTheCorrectionAndKeepNativeGaps() {
        var first = admit(10, 1, 1);
        var second = admit(10, 1, 2);
        var foreign = admit(10, 2, 1);
        var head = record(first, 100, 1);
        var tail = record(first, 101, 3);
        record(foreign, 300, 2);
        var next = record(second, 102, 1);
        var nextAfterGap = record(second, 105, 2);
        resolver.seal(first);
        resolver.seal(second);
        resolver.seal(foreign);
        resolver.advance(13);
        assertEquals(100, operand(head));
        assertEquals(102, operand(tail));
        assertEquals(103, operand(next));
        assertEquals(106, operand(nextAfterGap));
    }

    @Test
    void publicationRevalidatesTheMaskAfterMainSelectedItsCandidate() {
        var unit = admit(10, 1, 1);
        var item = new ItemOrderPhase(unit);
        assertTrue(unit.claimRanks());
        assertEquals(ItemOrderPhase.ALL_PHASES, item.compatibleRotations(102));
        assertEquals(101, (int) item.read(101, 3));
        assertEquals(101, item.publish(102, 101));
        assertEquals(101, item.read(101, 7));

        var publicationFirst = new ItemOrderPhase(unit);
        assertEquals(102, publicationFirst.publish(102, 101));
        assertEquals(102, publicationFirst.read(101, 3));
    }

    @Test
    void aRankClaimExcludesItemExpiryBeforeTheForeignRecordContributes() {
        var receiver = admit(10, 1, 1);
        var first = record(receiver, 100, 1);
        var last = record(receiver, 101, 3);
        var transmitter = new OrderIdResolver.Unit(10, 0, 2, 1, level) {
            @Override
            boolean claimRanks() {
                boolean won = super.claimRanks();
                assertEquals(OrderIdResolver.State.CLAIMED, state());
                assertFalse(fail(), "expiry races immediately after the rank claim");
                return won;
            }
        };
        resolver.admit(lane, transmitter);
        record(transmitter, 102, 2);
        resolver.seal(transmitter);
        var expired = admit(10, 3, 1);
        var expiredItem = record(expired, 103, 2);
        resolver.seal(expired);
        assertTrue(expiredItem.item.expire());
        resolver.seal(receiver);
        resolver.advance(13);
        assertEquals(2, operand(last) - operand(first));
        assertEquals(OrderIdResolver.State.RANKED, transmitter.state());
        assertEquals(OrderIdResolver.State.FAILED, expired.state());
        assertEquals(1, resolver.stats().dropped());
        assertEquals(1, resolver.stats().movedRecords());
    }

    @Test
    void sealedEmptyUnitRetiresOnTheFollowingCut() {
        var empty = admit(10, 1, 1);
        resolver.advance(13);
        assertEquals(OrderIdResolver.State.PENDING, empty.state());
        resolver.seal(empty);
        resolver.advance(14);
        assertEquals(OrderIdResolver.State.RANKED, empty.state());
        assertEquals(0, resolver.stats().forcedCloses());
    }

    @Test
    void lateSlotChoiceCanBeRebasedToTheCurrentAdmissionWindow() {
        long proposed = resolver.admissibleSlot(8);
        resolver.advance(11); // Main closes the slot before the producer publishes.
        var late = admit(proposed, 1, 0);
        assertTrue(late.rejected);
        var recovered = admit(resolver.admissibleSlot(proposed), 1, 0);
        var item = record(recovered, 500, 1);
        resolver.seal(recovered);
        resolver.advance(12);
        assertEquals(9, recovered.slot);
        assertEquals(OrderIdResolver.State.RANKED, recovered.state());
        assertEquals(500, operand(item));
        assertEquals(0, resolver.stats().dropped());
    }

    @Test
    void aDelayedTransmitterCanJoinItsGameTickUntilThatTickCloses() {
        var receiver = admit(10, 1, 0);
        var first = record(receiver, 100, 1);
        var last = record(receiver, 101, 3);
        resolver.seal(receiver);
        resolver.advance(12);

        var transmitter = admit(10, 2, 0);
        assertFalse(transmitter.rejected);
        record(transmitter, 102, 2);
        resolver.seal(transmitter);
        resolver.advance(13);

        assertEquals(2, operand(last) - operand(first));
        assertTrue(admit(10, 3, 0).rejected);
    }

    @Test
    void failedStartupMarkerDoesNotMoveItsSuccessorIntoEstablishedRounds() {
        var start = admit(10, 2, 0);
        start.fail();
        var successor = new OrderIdResolver.Unit(10, 0, 2, 1, level);
        successor.repeat = 1;
        resolver.admit(lane, successor);
        var existing = admit(10, 1, 9);
        var first = record(existing, 100, 1);
        var second = record(existing, 101, 3);
        var later = record(successor, 102, 2);
        resolver.seal(start);
        resolver.seal(existing);
        resolver.seal(successor);
        resolver.advance(13);
        assertEquals(1, operand(second) - operand(first));
        assertTrue(second.rank < later.rank);
        assertEquals(1, successor.repeat);
    }

    @Test
    void theTopologyCutSealsARetainedHoldBeforeOpeningTheSuccessor() throws Exception {
        var old = admit(10, 1, 1);
        var item = record(old, 500, 1);
        var island = new OrderIds.IslandState();
        var field = OrderIds.IslandState.class.getDeclaredField("unit");
        field.setAccessible(true);
        field.set(island, old);
        island.enterTopology(resolver, 10, 1);
        assertNull(field.get(island));
        resolver.advance(13);
        assertEquals(OrderIdResolver.State.RANKED, old.state());
        assertEquals(500, operand(item));
        assertEquals(0, resolver.stats().forcedCloses());
    }

    @Test
    void aMergeSurvivorRunsAfterTheAbsorbedIslandsLastUnit() {
        var absorbed = admit(10, 2, 9);
        var survivorBefore = admit(10, 1, 10);
        // The merge cut stamps the survivor's unit in the absorbed island's last slot with
        // the round after every round of its predecessors there (OrderIds.cutTopology).
        var survivorAfter = new OrderIdResolver.Unit(10, 0, 1, 11, level);
        survivorAfter.repeat = 1;
        resolver.admit(lane, survivorAfter);
        var first = record(absorbed, 100, 1);
        var second = record(absorbed, 101, 3);
        var earlier = record(survivorBefore, 102, 4);
        var later = record(survivorAfter, 103, 2);
        resolver.seal(absorbed);
        resolver.seal(survivorBefore);
        resolver.seal(survivorAfter);
        resolver.advance(13);
        assertEquals(1, operand(second) - operand(first));
        assertTrue(second.rank < earlier.rank && earlier.rank < later.rank);
    }
}

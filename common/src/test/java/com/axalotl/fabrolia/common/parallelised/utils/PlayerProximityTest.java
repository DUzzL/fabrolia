package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.utils.SnapshotList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

class PlayerProximityTest {
    private static sun.misc.Unsafe unsafe;
    private static Field position;

    @BeforeAll
    static void bootstrapMinecraft() throws ReflectiveOperationException {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        unsafe = (sun.misc.Unsafe) theUnsafe.get(null);
        position = Entity.class.getDeclaredField("position");
        position.setAccessible(true);
    }

    @Test
    void nestedScanCannotRemeasureAPreviousPlayerInTheOuterScan() throws Exception {
        var previous = player(1);
        var later = player(2);
        var level = level(new SnapshotList<>(List.of(previous, later)));
        for (Scan scan : scans(level)) {
            move(previous, new Vec3(1, 0, 0));
            assertSame(previous, scan.nearest(p -> {
                if (p == later) {
                    assertSame(later, scan.nearest(inner -> {
                        if (inner == previous) move(inner, new Vec3(10, 0, 0));
                        return true;
                    }));
                }
                return true;
            }));
            assertSame(later, scan.nearest(null));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void outerScanKeepsItsRosterWhileNestedAndLaterScansSeeReplacement(boolean shrink) throws Exception {
        var first = player(3);
        var originalWinner = player(1);
        var tail = player(-1);
        var replacement = player(1);
        var original = List.of(first, originalWinner, tail);
        var roster = new SnapshotList<ServerPlayer>();
        var level = level(roster);
        for (Scan scan : scans(level)) {
            roster.clear();
            roster.addAll(original);
            List<Entity> seen = new ArrayList<>();
            assertSame(originalWinner, scan.nearest(p -> {
                seen.add(p);
                if (p == first) {
                    if (shrink) {
                        roster.clear();
                        roster.add(replacement);
                    } else {
                        roster.set(1, replacement);
                    }
                    assertSame(replacement, scan.nearest(null));
                }
                return true;
            }));
            assertOrder(seen, first, originalWinner, tail);
            assertSame(replacement, scan.nearest(null));
        }
    }

    @Test
    void foreignSnapshotIteratorKeepsItsGenerationDuringPublication() throws Exception {
        var winner = player(1);
        var original = List.of(player(2), winner);
        var live = new SnapshotList<ServerPlayer>();
        var level = level(new AbstractList<>() {
            @Override public Iterator<ServerPlayer> iterator() {
                Iterator<ServerPlayer> generation = live.iterator();
                live.clear();
                return generation;
            }
            @Override public int size() { return live.size(); }
            @Override public ServerPlayer get(int index) { return live.get(index); }
        });
        for (Scan scan : scans(level)) {
            live.addAll(original);
            assertSame(winner, scan.nearest(null));
            assertNull(scan.nearest(null));
        }
    }

    @Test
    void tiesAndNaNFollowTheFirstAcceptedDistance() throws Exception {
        var far = player(new Vec3(4, -3, 11));
        var nan = player(new Vec3(Double.NaN, -3, 8));
        var first = player(new Vec3(4, -4, 8));
        var tied = player(new Vec3(4, -3, 7));
        var level = level(new SnapshotList<>(List.of(far, nan, first, tied)));
        var at = new Vec3(4, -3, 8);
        assertSame(first, parity(level, at, null));
        assertSame(nan, parity(level, at, p -> p != far));
        assertSame(far, parity(level, new Vec3(4, Double.NaN, 8), null));
        assertSame(tied, parity(level, tied.position(), null));
        assertNull(parity(level, at, p -> false));
    }

    @Test
    void predicatesRunInOrderAndStopExactlyAtTheirFirstFailure() throws Exception {
        var closest = player(0);
        var rejected = player(2);
        var throwing = player(1);
        var last = player(3);
        var level = level(new SnapshotList<>(List.of(closest, rejected, throwing, last)));
        var failure = new IllegalStateException("predicate failed");
        for (Scan scan : scans(level)) {
            List<Entity> seen = new ArrayList<>();
            assertSame(closest, scan.nearest(p -> {
                seen.add(p);
                return p != rejected;
            }));
            assertOrder(seen, closest, rejected, throwing, last);
            seen.clear();
            assertSame(failure, assertThrows(IllegalStateException.class, () -> scan.nearest(p -> {
                seen.add(p);
                if (p == throwing) throw failure;
                return p != rejected;
            })));
            assertOrder(seen, closest, rejected, throwing);
            assertSame(closest, scan.nearest(null));
        }
    }

    @Test
    void customDistanceOverridesTheStoredPosition() throws Exception {
        var custom = (ServerPlayer) unsafe.allocateInstance(CustomDistancePlayer.class);
        move(custom, new Vec3(10_000, 0, 0));
        var level = level(new SnapshotList<>(List.of(player(1), custom)));
        assertSame(custom, parity(level, Vec3.ZERO, null));
        assertSame(custom, parity(level, Vec3.ZERO, p -> true));
    }

    private static Player parity(TestLevel level, Vec3 at, Predicate<Entity> predicate) {
        Player expected = level.getNearestPlayer(at.x, at.y, at.z, -1, predicate);
        assertSame(expected, PlayerChunkIndex.nearestUnbounded(level.players(), at.x, at.y, at.z, predicate));
        return expected;
    }

    private static List<Scan> scans(TestLevel level) {
        return List.of(predicate -> level.getNearestPlayer(0, 0, 0, -1, predicate),
                predicate -> PlayerChunkIndex.nearestUnbounded(level.players(), 0, 0, 0, predicate));
    }

    private static void assertOrder(List<Entity> seen, Entity... expected) {
        assertEquals(expected.length, seen.size());
        for (int i = 0; i < expected.length; i++) assertSame(expected[i], seen.get(i));
    }

    @FunctionalInterface
    private interface Scan {
        Player nearest(Predicate<Entity> predicate);
    }

    private static ServerPlayer player(double x) throws InstantiationException {
        return player(new Vec3(x, 0, 0));
    }

    private static ServerPlayer player(Vec3 at) throws InstantiationException {
        var player = (ServerPlayer) unsafe.allocateInstance(TestPlayer.class);
        move(player, at);
        return player;
    }

    private static void move(Entity entity, Vec3 at) {
        try {
            position.set(entity, at);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    private static TestLevel level(List<ServerPlayer> players) throws InstantiationException {
        var level = (TestLevel) unsafe.allocateInstance(TestLevel.class);
        level.census = players;
        return level;
    }

    private static class TestPlayer extends ServerPlayer {
        private TestPlayer() { super(null, null, null, null); }
    }

    private static final class CustomDistancePlayer extends TestPlayer {
        @Override public double distanceToSqr(double x, double y, double z) { return 0.125; }
    }

    private static final class TestLevel extends ServerLevel {
        List<ServerPlayer> census;

        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public List<ServerPlayer> players() { return census; }
    }
}

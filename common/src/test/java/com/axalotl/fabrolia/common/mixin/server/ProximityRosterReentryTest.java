package com.axalotl.fabrolia.common.mixin.server;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.axalotl.fabrolia.common.utils.ProximityPlayerRoster;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Object2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.server.level.ServerPlayer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ProximityRosterReentryTest {
    @BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static ServerPlayer player(int id) throws ReflectiveOperationException {
        var player = TestUnsafe.allocate(ServerPlayer.class);
        player.setId(id);
        return player;
    }

    private static final class Roster extends PlayerMapMixin {
        final Object2BooleanOpenHashMap<ServerPlayer> members = new Object2BooleanOpenHashMap<>();

        Roster() throws ReflectiveOperationException {
            TestUnsafe.set(PlayerMapMixin.class, this, "players", members);
        }

        @Override public Set<ServerPlayer> getAllPlayers() {
            return new ReferenceLinkedOpenHashSet<>(members.keySet());
        }

        ProximityPlayerRoster.Snapshot flags() throws Exception {
            var method = TestUnsafe.method(PlayerMapMixin.class, "fabrolia$readRoster");
            return (ProximityPlayerRoster.Snapshot) TestUnsafe.invoke(method, this);
        }

        void setIgnored(ServerPlayer player, boolean ignored) throws Exception {
            var name = ignored ? "fabrolia$lockedIgnorePlayer" : "fabrolia$lockedUnIgnorePlayer";
            var method = TestUnsafe.method(PlayerMapMixin.class, name, ServerPlayer.class, Operation.class);
            TestUnsafe.invoke(method, this, player, (Operation<Void>) args -> {
                members.replace(player, ignored);
                return null;
            });
        }

        void add(ServerPlayer player, Operation<Void> mutation) {
            try {
                var handle = MethodHandles.privateLookupIn(PlayerMapMixin.class, MethodHandles.lookup())
                        .findVirtual(PlayerMapMixin.class, "fabrolia$lockedAddPlayer",
                                MethodType.methodType(void.class, ServerPlayer.class, boolean.class, Operation.class));
                handle.invokeExact((PlayerMapMixin) this, player, false, mutation);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }
    }

    private static void expect(Iterator<ServerPlayer> cursor, ServerPlayer... expected) {
        var found = new ArrayList<ServerPlayer>();
        cursor.forEachRemaining(found::add);
        assertEquals(expected.length, found.size());
        for (int i = 0; i < expected.length; i++) assertSame(expected[i], found.get(i));
    }

    @Test void nestedReadersSeeTheCurrentPointInAFailingMembershipChange() throws Exception {
        var map = new Roster();
        var old = player(1);
        var next = player(2);
        var last = player(3);
        map.members.put(old, false);
        var retained = map.fabrolia$proximityIterator();
        var failure = new IllegalStateException("after insertion");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> map.add(next, args -> {
            expect(map.fabrolia$proximityIterator(), old);
            map.add(next, inner -> {
                map.members.clear();
                map.members.put(next, true);
                return null;
            });
            expect(map.fabrolia$proximityIterator(), next);
            map.members.clear();
            map.members.put(last, true);
            throw failure;
        })));
        expect(retained, old);
        expect(map.fabrolia$proximityIterator(), last);

        var started = new CountDownLatch(1);
        var read = new FutureTask<>(() -> {
            started.countDown();
            return map.fabrolia$proximityIterator();
        });
        var reader = Thread.ofPlatform().daemon().unstarted(read);
        synchronized (map) {
            reader.start();
            assertTrue(started.await(2, TimeUnit.SECONDS));
            expect(read.get(2, TimeUnit.SECONDS), last);
        }
    }

    @Test void bothFlagMutationsInvalidateThePublishedSnapshot() throws Exception {
        var map = new Roster();
        var player = player(1);
        map.members.put(player, false);
        var original = map.flags();

        map.setIgnored(player, true);
        var ignored = map.flags();
        assertTrue(ignored.ignored(player));
        assertTrue(ignored.ignoredOrUnknown(player));

        map.setIgnored(player, false);
        assertFalse(map.flags().ignored(player));
        assertFalse(map.flags().ignoredOrUnknown(player));
        assertFalse(original.ignored(player));
        assertTrue(ignored.ignored(player));
    }

    @Test void flagSnapshotKeepsEntityIdEqualityAndBothUnknownDefaults() throws Exception {
        var map = new Object2BooleanOpenHashMap<ServerPlayer>();
        var resident = player(1);
        var sameId = player(1);
        var other = player(2);
        var absent = player(3);
        map.put(resident, true);
        map.put(other, false);
        var order = map.keySet().toArray(ServerPlayer[]::new);
        var snapshot = new ProximityPlayerRoster.Snapshot(map);
        map.put(sameId, false);
        map.removeBoolean(other);

        expect(snapshot.iterator(), order);
        assertTrue(snapshot.ignored(sameId));
        assertTrue(snapshot.ignoredOrUnknown(sameId));
        assertFalse(snapshot.ignored(other));
        assertFalse(snapshot.ignoredOrUnknown(other));
        assertFalse(snapshot.ignored(absent));
        assertTrue(snapshot.ignoredOrUnknown(absent));
    }
}

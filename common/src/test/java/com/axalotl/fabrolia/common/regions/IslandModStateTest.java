package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/** {@link IslandModState}: what a mod borrows for one call belongs to the island that makes the call. */
@Isolated
final class IslandModStateTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void twoIslandsNeverBorrowTheSameObject() throws Exception {
        Map<String, Object> shared = new HashMap<>();
        Object mains = borrow(shared, "player");
        Map<Long, Object> borrowed = new ConcurrentHashMap<>();
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{20L})) {
            f.pool.start();
            CyclicBarrier both = new CyclicBarrier(2);
            Runnable machine = () -> {
                try {
                    both.await(5, TimeUnit.SECONDS);
                } catch (Exception failed) {
                    throw new AssertionError(failed);
                }
                Object own = borrow(shared, "player");
                assertSame(own, borrow(shared, "player"), "the next call of the island finds it again");
                assertNotSame(own, borrow(shared, "other owner"));
                borrowed.put(IslandMainCall.runningIsland().gen, own);
                // Main works for the island here; the island waits, but it is not Main's object.
                IslandMainCall.run("test call", () -> assertSame(mains, borrow(shared, "player")));
            };
            IslandMainCallTest.runUnits(f, List.of(machine, machine));
        }
        assertEquals(2, borrowed.size());
        Set<Object> all = new HashSet<>(borrowed.values());
        all.add(mains);
        assertEquals(3, all.size());
        assertEquals(Map.of("player", mains), shared, "no island changes the mod's map");
        assertSame(mains, borrow(shared, "player"));
    }

    @SuppressWarnings("unchecked")
    private static Object borrow(Map<String, Object> shared, String owner) {
        return ((Map<String, Object>) IslandModState.map(shared, "Mod.players"))
                .computeIfAbsent(owner, name -> new Object());
    }
}

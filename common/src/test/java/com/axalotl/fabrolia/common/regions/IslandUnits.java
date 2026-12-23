package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.server.level.ServerLevel;

import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertNull;

/** An island's unit for the tests of other packages. */
public final class IslandUnits {

    private IslandUnits() {}

    /** Runs {@code onIsland} in the unit of an island while the calling thread is Main, then {@code onMain}. */
    public static void run(Consumer<ServerLevel> onIsland, Runnable onMain) throws Exception {
        var asyncLive = TestUnsafe.field(RegionScheduler.class, "asyncLive");
        boolean before = asyncLive.getBoolean(null);
        try (Fixture f = new Fixture()) {
            asyncLive.setBoolean(null, true);
            f.pool.start();
            IslandMainCallTest.runUnits(f, List.of(() -> onIsland.accept(f.level)));
            onMain.run();
            assertNull(f.pool.fatalFailureOrNull());
        } finally {
            asyncLive.setBoolean(null, before);
        }
    }
}

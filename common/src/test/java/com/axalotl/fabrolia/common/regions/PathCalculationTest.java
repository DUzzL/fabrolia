package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.parallelised.utils.PathPoiOrder;
import com.axalotl.fabrolia.common.parallelised.utils.PathTargetDistances;
import com.mojang.datafixers.util.Pair;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.Target;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class PathCalculationTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @FunctionalInterface
    private interface Check {
        void run(RegionWorkerThread owner) throws Exception;
    }

    private static void onOwner(int workers, Check check) throws Exception {
        boolean parallel = FabroliaConfig.islandEntityParallel;
        boolean regions = FabroliaConfig.enableRegionThreading;
        boolean disabled = FabroliaConfig.disabled;
        var pool = new RegionWorkerPool(workers);
        try {
            FabroliaConfig.islandEntityParallel = true;
            FabroliaConfig.enableRegionThreading = true;
            FabroliaConfig.disabled = false;
            var task = new FutureTask<Void>(() -> {
                check.run((RegionWorkerThread) Thread.currentThread());
                return null;
            });
            pool.start();
            assertTrue(pool.enqueueUnit(task));
            task.get(10, TimeUnit.SECONDS);
        } finally {
            try {
                pool.stop();
            } finally {
                FabroliaConfig.disabled = disabled;
                FabroliaConfig.enableRegionThreading = regions;
                FabroliaConfig.islandEntityParallel = parallel;
            }
        }
    }

    private static Set<Target> targets() {
        Set<Target> targets = new LinkedHashSet<>();
        for (int i = -2048; i <= 2048; i++) targets.add(new Target(i, i % 17, i * 3));
        return targets;
    }

    @Test void everyScoreAndNearestNodeMatchVanillaIncludingTies() throws Exception {
        onOwner(3, owner -> {
            var vanilla = new PathFinder(null, 1);
            var best = PathFinder.class.getDeclaredMethod("getBestH", Node.class, Set.class);
            best.setAccessible(true);
            var expected = targets();
            var actual = targets();
            var batch = PathTargetDistances.capture(actual);
            assertNotNull(batch);
            for (Node from : List.of(new Node(-1, 0, 0), new Node(1, 0, 0),
                    new Node(13, 119, -41), new Node(29_999_999, -64, -29_999_999))) {
                float reference = (Float) best.invoke(vanilla, from, expected);
                float calculated = batch.score(owner, from, actual);
                assertEquals(Float.floatToRawIntBits(reference), Float.floatToRawIntBits(calculated));
                var oracle = expected.iterator();
                for (Target t : actual) assertSame(oracle.next().getBestNode(), t.getBestNode());
            }
        });
    }

    @Test void smallOrDeclinedSearchNeverUpdatesTargets() throws Exception {
        assertNull(PathTargetDistances.capture(Set.of(new Target(0, 0, 0))));
        for (int workers : List.of(1, 2)) onOwner(workers, owner -> {
            var goals = targets();
            var batch = PathTargetDistances.capture(goals);
            if (workers == 2) FabroliaConfig.islandEntityParallel = false;
            assertTrue(batch.score(owner, new Node(0, 0, 0), goals) < 0);
            for (Target goal : goals) assertNull(goal.getBestNode());
        });
    }

    @Test void retryFiltersRunOnceOnOwnerAndEqualDistancePoisKeepTheirOrder() throws Exception {
        onOwner(3, owner -> {
            var input = new ArrayList<Pair<Integer, BlockPos>>();
            for (int i = 0; i < 4101; i++) {
                int distance = i % 509 + 1;
                input.add(Pair.of(i, new BlockPos((i & 1) == 0 ? distance : -distance, 0, 0)));
            }
            Comparator<Pair<Integer, BlockPos>> byDistance = Comparator.comparingDouble(
                    pair -> pair.getSecond().distSqr(BlockPos.ZERO));
            var expected = input.stream().sorted(byDistance).toList();
            var visited = new AtomicInteger();
            var result = PathPoiOrder.closestFirst(input.stream().filter(pair -> {
                assertSame(owner, Thread.currentThread());
                assertEquals(visited.getAndIncrement(), pair.getFirst().intValue());
                return true;
            }), byDistance, BlockPos.ZERO, owner);
            assertEquals(0, visited.get(), "creating a stream may not consume POI retries");
            assertEquals(expected.subList(0, 5), result.limit(5).toList());
            assertEquals(input.size(), visited.get());
            assertEquals(expected, PathPoiOrder.closestFirst(input.stream(), byDistance, BlockPos.ZERO, owner).toList());
        });
    }
}

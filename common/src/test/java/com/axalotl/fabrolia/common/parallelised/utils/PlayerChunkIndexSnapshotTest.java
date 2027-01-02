package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.utils.SnapshotList;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelNearestPlayerMixin;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;

class PlayerChunkIndexSnapshotTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void rebuildPinsOnePublishedListGenerationAndRetainsNativeOrder() throws Exception {
        ServerPlayer first = player(-1, 0);
        ServerPlayer second = player(1, 0);
        SnapshotList<ServerPlayer> backing = new SnapshotList<>();
        backing.add(first);
        backing.add(second);
        // Force a publication during capture while leaving native membership intact.
        List<ServerPlayer> changing = new AbstractList<>() {
            private boolean firstRead = true;

            @Override public Iterator<ServerPlayer> iterator() {
                Iterator<ServerPlayer> generation = backing.iterator();
                if (firstRead) {
                    firstRead = false;
                    backing.clear();
                    backing.addAll(List.of(first, second));
                }
                return generation;
            }
            @Override public int size() {
                int count = backing.size();
                if (firstRead) backing.clear();
                return count;
            }
            @Override public ServerPlayer get(int index) { return backing.get(index); }
        };
        TestLevel level = level(changing);
        try {
            PlayerChunkIndex.rebuild(level);
            PlayerChunkIndex index = PlayerChunkIndex.usable(level);
            assertNotNull(index);
            List<ServerPlayer> captured = index.candidates(0, 0, Double.POSITIVE_INFINITY);
            assertEquals(2, captured.size());
            assertSame(first, captured.getFirst());
            assertSame(second, captured.getLast());

            backing.set(0, player(-2, 0));
            assertNull(PlayerChunkIndex.usable(level));
        } finally {
            PlayerChunkIndex.onLevelUnload(level);
        }
    }


    @Test
    void sameTickReplacementInvalidatesTheIndexButKeepsPinnedCandidates() throws Exception {
        ServerPlayer removed = player(-2, 0);
        ServerPlayer retained = player(-1, 0);
        ServerPlayer replacement = player(1, 0);
        var backing = new SnapshotList<>(List.of(removed, retained));
        TestLevel level = level(backing);
        try {
            PlayerChunkIndex.rebuild(level);
            PlayerChunkIndex index = PlayerChunkIndex.usable(level);
            assertNotNull(index);
            List<ServerPlayer> pinned = index.candidates(0, 0, Double.POSITIVE_INFINITY);

            backing.set(0, replacement);
            assertNull(PlayerChunkIndex.usable(level));

            PlayerChunkIndex.rebuild(level);
            PlayerChunkIndex rebuilt = PlayerChunkIndex.usable(level);
            assertNotNull(rebuilt);
            List<ServerPlayer> current = rebuilt.candidates(0, 0, Double.POSITIVE_INFINITY);
            assertEquals(2, current.size());
            assertSame(replacement, current.getFirst());
            assertSame(retained, current.getLast());
            assertEquals(2, pinned.size());
            assertSame(removed, pinned.getFirst());
            assertSame(retained, pinned.getLast());

            var nativeWinner = level.getNearestPlayer(0, 0, 0, -1, null);
            assertSame(replacement, nativeWinner);
            assertSame(nativeWinner, rebuilt.nearestPlayer(0, 0, 0, -1, null));
        } finally {
            PlayerChunkIndex.onLevelUnload(level);
        }
    }

    @Test
    void hugeAndInfiniteRadiusHavePlayerBoundedCostAndKeepTheWholeCensus() throws Exception {
        ServerPlayer nearest = player(100_000, 0);
        TestLevel level = level(List.of(nearest, player(200_000, 0)));
        try {
            PlayerChunkIndex.rebuild(level);
            PlayerChunkIndex index = PlayerChunkIndex.usable(level);
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                assertEquals(level.players(), index.candidates(0, 0, 1_000_000));
                assertEquals(level.players(), index.candidates(0, 0, Double.POSITIVE_INFINITY));
            });
        } finally {
            PlayerChunkIndex.onLevelUnload(level);
        }
    }

    @Test
    void nestedCandidateQueryCannotReplaceTheOuterGeneration() throws Exception {
        ServerPlayer first = player(2, 0);
        ServerPlayer nearest = player(1, 0);
        ArrayList<ServerPlayer> players = new ArrayList<>(List.of(first, nearest));
        for (int i = 0; i < 40; i++) players.add(player(10_000 + i * 16, 10_000));
        TestLevel level = level(players);
        try {
            PlayerChunkIndex.rebuild(level);
            PlayerChunkIndex index = PlayerChunkIndex.usable(level);
            List<ServerPlayer> outer = index.candidates(0, 0, 16);
            index.candidates(10_000, 10_000, 0);
            assertEquals(List.of(first, nearest), outer);
        } finally {
            PlayerChunkIndex.onLevelUnload(level);
        }
    }


    @Test
    void conditionalNearestEntityFindsHighVisibilityPlayerOutsideBaseRange() throws Exception {
        TestPlayer visibleTarget = player(60, 0);
        visibleTarget.visibility = 10.0;
        ArrayList<ServerPlayer> players = new ArrayList<>();
        players.add(visibleTarget);
        // 19 other occupied chunks force PlayerChunkIndex.candidates() to bucket-prune instead of scanning all players.
        for (int i = 0; i < 19; i++) {
            players.add(player(10_000 + i * 16, 10_000));
        }
        TestLevel level = level(players);
        TestPlayer source = player(0, 0);
        TargetingConditions conditions = TargetingConditions.forNonCombat().range(10.0).ignoreLineOfSight();
        try {
            PlayerChunkIndex.rebuild(level);
            PlayerChunkIndex index = PlayerChunkIndex.usable(level);
            assertNotNull(index);

            ServerPlayer vanilla = level.getNearestEntity(level.players(), conditions, source, 0, 0, 0);
            assertSame(visibleTarget, vanilla, "vanilla TargetingConditions finds a 10x-visible player 60 blocks away at range 10");

            Method indexedConditional = null;
            try {
                indexedConditional = PlayerChunkIndex.class.getDeclaredMethod("nearestPlayer",
                        ServerLevel.class, TargetingConditions.class, LivingEntity.class,
                        double.class, double.class, double.class, double.class);
            } catch (NoSuchMethodException ignored) {
                // Removed: vanilla's ServerEntityGetter.getNearestEntity handles TargetingConditions directly.
            }
            if (indexedConditional != null) {
                assertSame(vanilla, indexedConditional.invoke(index, level, conditions, source, 10.0, 0.0, 0.0, 0.0),
                        "indexed conditional lookup must not prune high-visibility targets");
            }
            assertThrows(NoSuchMethodException.class, () -> ServerLevelNearestPlayerMixin.class.getDeclaredMethod(
                    "getNearestEntity", List.class, TargetingConditions.class, LivingEntity.class,
                    double.class, double.class, double.class),
                    "ServerLevelNearestPlayerMixin must leave getNearestEntity to vanilla");
        } finally {
            PlayerChunkIndex.onLevelUnload(level);
        }
    }

    private static TestPlayer player(double x, double z) throws Exception {
        TestPlayer player = (TestPlayer) unsafe().allocateInstance(TestPlayer.class);
        player.visibility = 1.0;
        Field position = Entity.class.getDeclaredField("position");
        position.setAccessible(true);
        position.set(player, new Vec3(x, 0, z));
        return player;
    }

    private static TestLevel level(List<ServerPlayer> players) throws Exception {
        TestLevel level = (TestLevel) unsafe().allocateInstance(TestLevel.class);
        level.testPlayers = players;
        return level;
    }

    private static final class TestPlayer extends ServerPlayer {
        private double visibility = 1.0;

        private TestPlayer() {
            super(null, null, null, null);
            throw new AssertionError("constructor bypassed for player position fixture");
        }

        @Override public boolean canBeSeenByAnyone() { return true; }
        @Override public double getVisibilityPercent(ServerLevel level, @Nullable Entity targetingEntity) {
            return visibility;
        }
    }

    private static final class TestLevel extends ServerLevel {
        private List<ServerPlayer> testPlayers;
        private TestLevel() {
            super(null, null, null, null, null, null, null, false);
            throw new AssertionError("constructor bypassed for level identity fixture");
        }
        @Override public List<ServerPlayer> players() { return testPlayers; }
        @Override public MinecraftServer getServer() { return null; }
        @Override public long getGameTime() { return 40; }
    }
}

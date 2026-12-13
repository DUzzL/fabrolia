package com.axalotl.fabrolia.fabric.gametest;

import com.mojang.authlib.GameProfile;
import dev.lambdacraft.perplayerspawns.access.ServerChunkCacheMixinAccess;
import dev.lambdacraft.perplayerspawns.access.SpawnStateAccess;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

public final class PerPlayerSpawnGameTest {
    private static final MobCategory CATEGORY = MobCategory.CREATURE;
    private static final NaturalSpawner.SpawnPredicate ACCEPT = (type, level, pos, chunk) -> true;

    @GameTest
    public void spawnAdmission(GameTestHelper test) {
        boolean expectAddon = Boolean.getBoolean("fabrolia.test.perplayerspawns");
        var addon = FabricLoader.getInstance().getModContainer("perplayerspawns");
        test.assertValueEqual(addon.isPresent(), expectAddon, "selected runtime classpath");
        if (expectAddon) {
            test.assertValueEqual(addon.orElseThrow().getMetadata().getVersion().getFriendlyString(), "3.2.2", "stock addon version");
        }
        try (var world = new SpawnWorld(test)) {
            if (expectAddon) WithAddon.check(world);
            else checkStandalone(world);
        }
        test.succeed();
    }

    private static void checkStandalone(SpawnWorld world) {
        var state = world.state(0);
        var categories = NaturalSpawner.getFilteredSpawningCategories(state, true, true);
        world.test.assertFalse(categories.contains(CATEGORY), "standalone server must respect the vanilla global cap");
        world.spawnForChunk(state, categories, mob -> world.test.fail("a filtered category entered its pack"));
        Mob accepted = world.spawnForChunk(world.state(289), List.of(CATEGORY), mob -> {});
        world.assertInserted(accepted);
    }

    // Separate class: no stock-addon types are linked in the no-addon JVM.
    private static final class WithAddon {
        static void check(SpawnWorld world) {
            var test = world.test;
            var source = (ServerChunkCacheMixinAccess) world.level.getChunkSource();
            var ranges = source.fabric_per_player_spawns$getPlayerDistanceMap();
            var state = world.state(0);
            var access = (SpawnStateAccess) state;
            var counts = access.fabric_per_player_spawns$getPlayerMobCountMap();
            int cap = CATEGORY.getMaxInstancesPerChunk();
            int before = cap - 1;
            for (int i = 0; i < before; i++) world.addCow();

            test.assertTrue(NaturalSpawner.getFilteredSpawningCategories(state, true, true).contains(CATEGORY),
                    "the stock addon removes global filtering, not the per-player limit");
            test.assertTrue(ranges.getPlayersInRange(world.key.pack()).iterator().hasNext(), "inclusive simulation-distance edge");
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before, "existing nonpersistent mobs");
            test.assertFalse(access.fabric_per_player_spawns$isAboveChunkCap(CATEGORY, world.key), "one slot is available");

            var explicit = world.state(0);
            var explicitAccess = (SpawnStateAccess) explicit;
            explicitAccess.fabric_per_player_spawns$setChunkManager(source);
            var explicitCounts = explicitAccess.fabric_per_player_spawns$getPlayerMobCountMap();
            explicitAccess.fabric_per_player_spawns$incrementPlayerMobCount(world.player, CATEGORY);
            test.assertValueEqual(explicitCounts.getPlayerMobCount(world.player, CATEGORY), cap, "writable stock holder");
            test.assertTrue(explicitAccess.fabric_per_player_spawns$isAboveChunkCap(CATEGORY, world.key), "explicit increment closes the cap");
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before, "increments do not leak across states");
            world.spawnForChunk(explicit, List.of(CATEGORY), mob -> test.fail("state predicate ignored its explicit count"));

            guardedPlacement(world, access, before, cap);

            ranges.update(List.of(world.player), 1);
            test.assertFalse(ranges.getPlayersInRange(world.key.pack()).iterator().hasNext(), "range-map update shrinks coverage");
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), 0, "shrink removes the out-of-range mobs");
            world.level.getChunkSource().setSimulationDistance(3);
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before, "simulation-distance change restores coverage");
            world.player.setGameMode(GameType.SPECTATOR);
            test.assertTrue(world.player.isSpectator(), "fixture did not switch to spectator");
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), 0, "spectators do not have a cap");
            world.player.setGameMode(GameType.CREATIVE);
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before, "creative players still have caps");
            world.mobs.getFirst().setPersistenceRequired();
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before - 1, "persistence releases the tracked charge");
        }

        private static void guardedPlacement(SpawnWorld world, SpawnStateAccess access, int before, int cap) {
            var test = world.test;
            var counts = access.fabric_per_player_spawns$getPlayerMobCountMap();
            var fail = new IllegalStateException("fixture finalizeSpawn failure");
            try {
                world.attempt(ACCEPT, mob -> {
                    test.assertTrue(access.fabric_per_player_spawns$isAboveChunkCap(CATEGORY, world.key),
                            "custom predicate still reserves before finalizeSpawn");
                    world.attempt(ACCEPT, nested -> test.fail("nested pack bypassed in-flight quota"),
                            (nested, chunk) -> test.fail("nested pack was inserted"));
                    throw fail;
                }, (mob, chunk) -> test.fail("failed finalizeSpawn must not run the after-spawn callback"));
                test.fail("finalizeSpawn failure was swallowed");
            } catch (IllegalStateException ex) {
                if (ex != fail) throw ex;
            }
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before, "failure released the reservation");

            var duplicate = world.mobs.getFirst();
            Mob declined = world.attempt(ACCEPT, mob -> mob.setUUID(duplicate.getUUID()), (mob, chunk) -> {
                test.assertTrue(world.level.getEntity(mob.getUUID()) == duplicate, "duplicate UUID was declined by the world");
                test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before, "declined insert released before callback");
            });
            test.assertTrue(declined != null && world.level.getEntity(declined.getUUID()) == duplicate, "fixture exercised declined insertion");

            Mob persistent = world.attempt(ACCEPT, Mob::setPersistenceRequired, (mob, chunk) -> {
                world.assertInserted(mob);
                test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before,
                        "a successful but non-countable insert frees the reserved slot before the callback");
            });
            world.assertInserted(persistent);
            persistent.discard();

            Mob accepted = world.spawnForChunk(world.state(0), List.of(CATEGORY), mob -> {});
            world.assertInserted(accepted);
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), cap, "successful natural spawn is charged exactly once");

            // Move the accepted mob within its chunk so collision cannot explain denial.
            accepted.snapTo(world.position.offset(3, 0, 0), 0, 0);
            world.attempt(ACCEPT, mob -> test.fail("custom predicate bypassed a full quota"),
                    (mob, chunk) -> test.fail("spawn over cap"));
            Mob debug = world.explicitSpawn();
            world.assertInserted(debug);
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), cap + 1, "explicit debug spawn ignores the gate but still counts");
            debug.discard();
            accepted.discard();
            test.assertValueEqual(counts.getPlayerMobCount(world.player, CATEGORY), before, "removal releases both successful charges");
        }
    }

    private static final class SpawnWorld implements AutoCloseable {
        final GameTestHelper test;
        final ServerLevel level;
        final BlockPos position;
        final ChunkPos key;
        final LevelChunk chunk;
        final ServerPlayer player;
        final EmbeddedChannel channel;
        final List<Mob> mobs = new ArrayList<>();

        SpawnWorld(GameTestHelper test) {
            this.test = test;
            level = test.getLevel();
            BlockPos anchor = test.absolutePos(new BlockPos(3, 3, 3));
            key = ChunkPos.containing(anchor);
            // More than 24 blocks above the world respawn, with a single grass spawn pad.
            position = new BlockPos(key.getMiddleBlockX(), anchor.getY() + 32, key.getMiddleBlockZ());
            chunk = level.getChunk(key.x(), key.z());
            level.setBlockAndUpdate(position.below(), Blocks.GRASS_BLOCK.defaultBlockState());
            level.getChunkSource().setSimulationDistance(2);
            // GameTestHelper's player always reports CREATIVE. Use the normal game mode
            // implementation and the same embedded transport as the vanilla test helper.
            var cookie = CommonListenerCookie.createInitial(new GameProfile(UUID.randomUUID(), "SpawnProbe"), false);
            player = new ServerPlayer(level.getServer(), level, cookie.gameProfile(), cookie.clientInformation());
            var connection = new Connection(PacketFlow.SERVERBOUND);
            channel = new EmbeddedChannel(connection);
            level.getServer().getPlayerList().placeNewPlayer(connection, player, cookie);
            player.setGameMode(GameType.SURVIVAL);
            player.snapTo(position.offset(32, 0, 0), 0, 0);
            level.getChunkSource().move(player);
        }

        NaturalSpawner.SpawnState state(int chunks) {
            return new NaturalSpawner.SpawnState(chunks, new Object2IntOpenHashMap<>(), new PotentialCalculator(),
                    new LocalMobCapCalculator(level.getChunkSource().chunkMap));
        }

        void addCow() {
            var cow = EntityTypes.COW.create(level, EntitySpawnReason.COMMAND);
            cow.snapTo(position.offset(0, 6, 0), 0, 0);
            mobs.add(cow);
            test.assertTrue(level.addFreshEntity(cow), "fixture could not insert a nonpersistent mob");
        }

        Mob spawnForChunk(NaturalSpawner.SpawnState state, List<MobCategory> categories, Consumer<Mob> prepare) {
            return runSpawn(prepare, () -> NaturalSpawner.spawnForChunk(level, chunk, state, categories));
        }

        Mob attempt(NaturalSpawner.SpawnPredicate predicate, Consumer<Mob> prepare, NaturalSpawner.AfterSpawnCallback after) {
            return runSpawn(prepare, () -> NaturalSpawner.spawnCategoryForPosition(CATEGORY, level, chunk, position, predicate, after));
        }

        Mob explicitSpawn() {
            return runSpawn(mob -> {}, () -> NaturalSpawner.spawnCategoryForPosition(CATEGORY, level, position));
        }

        private Mob runSpawn(Consumer<Mob> prepare, Runnable body) {
            Mob[] result = new Mob[1];
            new SpawnFixture(level, position, mob -> {
                test.assertTrue(result[0] == null, "fixture unexpectedly entered a second candidate");
                mobs.add(mob);
                result[0] = mob;
                prepare.accept(mob);
            }).run(body);
            return result[0];
        }

        void assertInserted(Mob mob) {
            test.assertTrue(mob != null && level.getEntity(mob.getUUID()) == mob, "expected a real visible natural spawn");
        }

        @Override public void close() {
            for (Mob mob : mobs) {
                if (level.getEntity(mob.getUUID()) == mob && !mob.isRemoved()) mob.discard();
            }
            level.getServer().getPlayerList().remove(player);
            channel.finishAndReleaseAll();
            level.getChunkSource().setSimulationDistance(level.getServer().getPlayerList().getSimulationDistance());
            level.setBlockAndUpdate(position.below(), Blocks.AIR.defaultBlockState());
        }
    }
}

package com.axalotl.fabrolia.fabric.gametest.mixin;

import com.axalotl.fabrolia.fabric.gametest.SpawnFixture;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnGroupData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;

@Mixin(NaturalSpawner.class)
abstract class NaturalSpawnerFixtureMixin {
    @Unique private static final String POSITION = "spawnCategoryForPosition(Lnet/minecraft/world/entity/MobCategory;"
            + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;"
            + "Lnet/minecraft/world/level/NaturalSpawner$AfterSpawnCallback;)V";

    @WrapOperation(method = "spawnCategoryForChunk", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/NaturalSpawner;getRandomPosWithin(Lnet/minecraft/world/level/Level;"
                    + "Lnet/minecraft/world/level/chunk/LevelChunk;)Lnet/minecraft/core/BlockPos;"))
    private static BlockPos fabrolia$start(Level level, LevelChunk chunk, Operation<BlockPos> original) {
        var fixture = SpawnFixture.current();
        return fixture != null && fixture.level == level ? fixture.position : original.call(level, chunk);
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target = "Lnet/minecraft/util/RandomSource;nextFloat()F", ordinal = 0))
    private static float fabrolia$nonemptyGroup(RandomSource random, Operation<Float> original) {
        var fixture = SpawnFixture.current();
        return fixture == null ? original.call(random) : fixture.packSizeSeed();
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target = "Lnet/minecraft/util/RandomSource;nextInt(I)I"))
    private static int fabrolia$noWander(RandomSource random, int bound, Operation<Integer> original) {
        return SpawnFixture.current() == null ? original.call(random, bound) : 0;
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/NaturalSpawner;getRandomSpawnMobAt(Lnet/minecraft/server/level/ServerLevel;"
                    + "Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/chunk/ChunkGenerator;"
                    + "Lnet/minecraft/world/entity/MobCategory;Lnet/minecraft/util/RandomSource;"
                    + "Lnet/minecraft/core/BlockPos;)Ljava/util/Optional;"))
    private static Optional<MobSpawnSettings.SpawnerData> fabrolia$chooseCow(ServerLevel level, StructureManager structures,
            ChunkGenerator generator, MobCategory category, RandomSource random, BlockPos pos,
            Operation<Optional<MobSpawnSettings.SpawnerData>> original) {
        var fixture = SpawnFixture.current();
        if (fixture != null && fixture.level == level && category == MobCategory.CREATURE) {
            return Optional.of(new MobSpawnSettings.SpawnerData(EntityTypes.COW, ConstantInt.of(1)));
        }
        return original.call(level, structures, generator, category, random, pos);
    }

    // A chosen type replaces the biome, light and block placement lottery.
    // The actual mob position check, supplied predicate, insertion and callbacks still run.
    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/NaturalSpawner;isValidSpawnPostitionForType(Lnet/minecraft/server/level/ServerLevel;"
                    + "Lnet/minecraft/world/entity/MobCategory;Lnet/minecraft/world/level/StructureManager;"
                    + "Lnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/world/level/biome/MobSpawnSettings$SpawnerData;"
                    + "Lnet/minecraft/core/BlockPos$MutableBlockPos;D)Z"))
    private static boolean fabrolia$fixturePlacement(ServerLevel level, MobCategory category, StructureManager structures,
            ChunkGenerator generator, MobSpawnSettings.SpawnerData data, BlockPos.MutableBlockPos pos,
            double distance, Operation<Boolean> original) {
        var fixture = SpawnFixture.current();
        return (fixture != null && fixture.level == level && category == MobCategory.CREATURE)
                || original.call(level, category, structures, generator, data, pos, distance);
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/entity/Mob;finalizeSpawn(Lnet/minecraft/world/level/ServerLevelAccessor;"
                    + "Lnet/minecraft/world/DifficultyInstance;Lnet/minecraft/world/entity/EntitySpawnReason;"
                    + "Lnet/minecraft/world/entity/SpawnGroupData;)Lnet/minecraft/world/entity/SpawnGroupData;"))
    private static SpawnGroupData fabrolia$beforeFinalize(Mob mob, ServerLevelAccessor level, DifficultyInstance difficulty,
            EntitySpawnReason reason, SpawnGroupData data, Operation<SpawnGroupData> original) {
        var fixture = SpawnFixture.current();
        if (fixture != null && fixture.level == level) fixture.beforeFinalize.accept(mob);
        return original.call(mob, level, difficulty, reason, data);
    }
}

package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.axalotl.fabrolia.fabric.spawn.SpawnAttempt;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(NaturalSpawner.class)
abstract class SpawnAdmissionMixin {
    @Unique private static final String POSITION = "spawnCategoryForPosition(Lnet/minecraft/world/entity/MobCategory;"
            + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;"
            + "Lnet/minecraft/world/level/NaturalSpawner$AfterSpawnCallback;)V";

    @WrapOperation(method = "spawnCategoryForPosition(Lnet/minecraft/world/entity/MobCategory;"
            + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/NaturalSpawner;" + POSITION),
            require = 1, allow = 1)
    private static void fabrolia$explicitSpawn(MobCategory category, ServerLevel level, ChunkAccess chunk,
            BlockPos pos, NaturalSpawner.SpawnPredicate test, NaturalSpawner.AfterSpawnCallback after,
            Operation<Void> original) {
        original.call(category, level, chunk, pos, new SpawnAttempt.DebugPredicate(test), after);
    }

    @WrapMethod(method = POSITION, require = 1, allow = 1)
    private static void fabrolia$scope(MobCategory category, ServerLevel level, ChunkAccess chunk,
            BlockPos pos, NaturalSpawner.SpawnPredicate test, NaturalSpawner.AfterSpawnCallback after,
            Operation<Void> original) {
        try (var attempt = new SpawnAttempt(level, test)) {
            original.call(category, level, chunk, pos, test, after);
        }
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;test(Lnet/minecraft/world/entity/EntityType;"
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;)Z"), require = 1, allow = 1)
    private static boolean fabrolia$test(NaturalSpawner.SpawnPredicate predicate, EntityType<?> type,
            ServerLevel level, BlockPos pos, ChunkAccess chunk, Operation<Boolean> original) {
        var attempt = SpawnAttempt.current();
        attempt.beginPredicate(type, ChunkPos.pack(pos));
        try {
            return original.call(predicate, type, level, pos, chunk);
        } finally {
            attempt.endPredicate();
        }
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/NaturalSpawner;isValidPositionForMob("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Mob;D)Z"), require = 1, allow = 1)
    private static boolean fabrolia$admit(ServerLevel level, Mob mob, double distance, Operation<Boolean> original) {
        // Deliberate difference from Per Player Spawns 3.2.2: this gates every natural
        // candidate, including callers that pass a custom predicate (stock does not).
        return original.call(level, mob, distance) && SpawnAttempt.current().admit(mob);
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/server/level/ServerLevel;addFreshEntityWithPassengers(Lnet/minecraft/world/entity/Entity;)V"),
            require = 1, allow = 1)
    private static void fabrolia$insert(ServerLevel level, Entity mob, Operation<Void> original) {
        original.call(level, mob);
        // Tracking converted a successful insertion. This also covers a declined
        // insertion: vanilla's void add method does not say whether it succeeded.
        SpawnAttempt.current().inserted(mob);
    }
}

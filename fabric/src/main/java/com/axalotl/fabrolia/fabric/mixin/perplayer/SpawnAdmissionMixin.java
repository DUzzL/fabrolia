package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.axalotl.fabrolia.fabric.spawn.SpawnAttempt;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(NaturalSpawner.class)
abstract class SpawnAdmissionMixin {
    private static final String POSITION = "spawnCategoryForPosition(Lnet/minecraft/world/entity/MobCategory;"
            + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;"
            + "Lnet/minecraft/world/level/NaturalSpawner$AfterSpawnCallback;)V";

    @WrapMethod(method = POSITION)
    private static void perplayerspawns$scope(MobCategory category, ServerLevel level, ChunkAccess chunk,
            BlockPos pos, NaturalSpawner.SpawnPredicate test, NaturalSpawner.AfterSpawnCallback after,
            Operation<Void> original) {
        try (var attempt = new SpawnAttempt(level)) {
            original.call(category, level, chunk, pos, test, after);
        }
    }

    @Inject(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;test(Lnet/minecraft/world/entity/EntityType;"
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;)Z"), allow = 1)
    private static void perplayerspawns$begin(CallbackInfo ci) {
        SpawnAttempt.beginCandidate();
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/NaturalSpawner;isValidPositionForMob("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Mob;D)Z"), allow = 1)
    private static boolean perplayerspawns$admit(ServerLevel level, Mob mob, double distance,
                                                Operation<Boolean> original) {
        return original.call(level, mob, distance) && SpawnAttempt.admit(mob);
    }

    @WrapOperation(method = POSITION, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/server/level/ServerLevel;addFreshEntityWithPassengers(Lnet/minecraft/world/entity/Entity;)V"), allow = 1)
    private static void perplayerspawns$insert(ServerLevel level, Entity mob, Operation<Void> original) {
        original.call(level, mob);
        // Tracking converted a successful insertion. This also covers a declined
        // insertion: vanilla's void add method does not say whether it succeeded.
        SpawnAttempt.inserted(mob);
    }
}

package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.parallelised.utils.NearestLivingCandidates;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPoiAcquisition;
import com.axalotl.fabrolia.common.utils.FabroliaPoiLoadGate;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.datafixers.kinds.IdF;
import com.mojang.datafixers.kinds.OptionalBox;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.AcquirePoi;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.HarvestFarmland;
import net.minecraft.world.entity.ai.behavior.InteractWithDoor;
import net.minecraft.world.entity.ai.behavior.PoiCompetitorScan;
import net.minecraft.world.entity.ai.behavior.SetLookAndInteract;
import net.minecraft.world.entity.ai.behavior.TradeWithVillager;
import net.minecraft.world.entity.ai.behavior.VillagerMakeLove;
import net.minecraft.world.entity.ai.behavior.WorkAtComposter;
import net.minecraft.world.entity.ai.behavior.YieldJobSite;
import net.minecraft.world.entity.ai.behavior.declarative.BehaviorBuilder;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import org.apache.commons.lang3.mutable.MutableInt;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

@Mixin(SetLookAndInteract.class)
abstract class CrowdPlayerLookMixin {
    @WrapOperation(method = "lambda$create$2", require = 0, allow = 1,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/ai/memory/NearestVisibleLivingEntities;findClosest(Ljava/util/function/Predicate;)Ljava/util/Optional;"))
    private static Optional<LivingEntity> fabrolia$lookForPlayer(NearestVisibleLivingEntities visible,
            Predicate<LivingEntity> filter, Operation<Optional<LivingEntity>> original,
            @Local(argsOnly = true) EntityType<?> type) {
        if (type != EntityTypes.PLAYER || !CrowdPhase.active()) return original.call(visible, filter);
        return original.call(visible, new NearestLivingCandidates.WithoutVillagers(filter));
    }
}

@Mixin(Behavior.class)
abstract class CrowdVillagerBehaviorEffectsMixin {
    @WrapMethod(method = "tryStart")
    private boolean fabrolia$startPairBehavior(ServerLevel level, LivingEntity body, long timestamp, Operation<Boolean> original) {
        Villager partner = fabrolia$partner(body);
        if (partner == null) return original.call(level, body, timestamp);
        if (!CrowdPhase.beginPair((Villager) body, partner, fabrolia$breeds())) {
            return CrowdPhase.callOnCoordinator(() -> original.call(level, body, timestamp));
        }
        try {
            return original.call(level, body, timestamp);
        } finally {
            CrowdPhase.endPair();
        }
    }

    @WrapMethod(method = "tickOrStop")
    private void fabrolia$tickPairBehavior(ServerLevel level, LivingEntity body, long timestamp, Operation<Void> original) {
        Villager partner = fabrolia$partner(body);
        if (partner == null) {
            original.call(level, body, timestamp);
        } else if (fabrolia$givesBirth(timestamp) || !CrowdPhase.beginPair((Villager) body, partner, fabrolia$breeds())) {
            CrowdPhase.runOnCoordinator(() -> original.call(level, body, timestamp));
        } else {
            try {
                original.call(level, body, timestamp);
            } finally {
                CrowdPhase.endPair();
            }
        }
    }

    /** The villager whose brain, gossip or food this behavior can change now, or null. */
    @Unique
    private Villager fabrolia$partner(LivingEntity body) {
        Class<?> type = getClass();
        if (type != VillagerMakeLove.class && type != TradeWithVillager.class) return null;
        if (!CrowdPhase.active() || CrowdPhase.inExclusive() || !(body instanceof Villager)) return null;
        Entity partner = fabrolia$breeds()
                ? body.getBrain().getMemory(MemoryModuleType.BREED_TARGET).orElse(null)
                : body.getBrain().getMemory(MemoryModuleType.INTERACTION_TARGET).orElse(null);
        return partner instanceof Villager villager ? villager : null;
    }

    @Unique
    private boolean fabrolia$breeds() {
        return (Object) this instanceof VillagerMakeLove;
    }

    /** Birth consumes food, changes both ages, takes a bed and adds a child in one turn. */
    @Unique
    private boolean fabrolia$givesBirth(long timestamp) {
        return (Object) this instanceof CrowdBirthAccessor love && timestamp >= love.fabrolia$birthTimestamp();
    }
}

@Mixin(AcquirePoi.class)
abstract class CrowdVillagerAcquirePoiMixin {
    // This is after the scan and path search. Lithium redirects take inside the consumer,
    // not this call site, so the non-crowd branch still invokes the installed consumer.
    @WrapOperation(method = "lambda$create$3",
            at = @At(value = "INVOKE", target = "Ljava/util/Optional;ifPresent(Ljava/util/function/Consumer;)V"))
    private static void fabrolia$claimReachablePoi(Optional<Holder<PoiType>> type, Consumer<Holder<PoiType>> consumer,
            Operation<Void> original, @Local(argsOnly = true) boolean onlyIfAdult,
            @Local(argsOnly = true) Long2ObjectMap<?> retries, @Local(argsOnly = true) Predicate<Holder<PoiType>> typeFilter,
            @Local(argsOnly = true) BiPredicate<ServerLevel, BlockPos> validPoi,
            @Local(argsOnly = true) MemoryAccessor<?, GlobalPos> memory, @Local(argsOnly = true) Optional<Byte> acquisitionEvent,
            @Local(argsOnly = true) ServerLevel level, @Local(argsOnly = true) PathfinderMob body, @Local BlockPos pos) {
        if (!CrowdPhase.active()) {
            original.call(type, consumer);
            return;
        }

        if (type.isEmpty()) return;
        FabroliaPoiLoadGate storage = (FabroliaPoiLoadGate) level.getPoiManager();
        var section = storage.fabrolia$portalSectionSnapshot(SectionPos.asLong(pos));
        if (section == null || section.isEmpty()) return;
        PoiRecord candidate = section.get().recordAt(pos);
        if (candidate == null || !type.get().equals(candidate.getPoiType())) return;

        var slot = (CrowdPoiMemoryAccessor) (Object) memory;
        Brain<?> brain = slot.fabrolia$brain();
        Runnable claim = () -> {
            if (!body.isAlive() || body.level() != level || body.getBrain() != brain || (onlyIfAdult && body.isBaby())
                    || !typeFilter.test(candidate.getPoiType()) || !validPoi.test(level, pos)
                    || !CrowdPoiAcquisition.commit(brain, slot.fabrolia$memoryType(), storage, candidate, level.dimension())) {
                return;
            }
            acquisitionEvent.ifPresent(event -> level.broadcastEntityEvent(body, event));
            retries.clear();
            level.debugSynchronizers().updatePoi(pos);
        };
        if (CrowdPhase.inExclusive()) claim.run();
        else CrowdPhase.runOnCoordinator(claim);
    }
}

@Mixin(PoiCompetitorScan.class)
abstract class CrowdVillagerCompetitorEffectsMixin {
    @WrapMethod(method = "lambda$create$2")
    private static boolean fabrolia$chooseJobWinner(BehaviorBuilder.Instance<Villager> instance,
            MemoryAccessor<IdF.Mu, GlobalPos> site, MemoryAccessor<IdF.Mu, List<LivingEntity>> nearest,
            ServerLevel level, Villager body, long timestamp, Operation<Boolean> original) {
        // Every employed villager gets here each tick. Only a shared job site has a loser to dismiss.
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && fabrolia$hasRival(body, instance.get(site), instance.get(nearest))) {
            return CrowdPhase.callOnCoordinator(() -> body.getBrain().isMemoryValue(MemoryModuleType.JOB_SITE, instance.get(site))
                    && original.call(instance, site, nearest, level, body, timestamp));
        }
        return original.call(instance, site, nearest, level, body, timestamp);
    }

    @Unique
    private static boolean fabrolia$hasRival(Villager body, GlobalPos site, List<LivingEntity> nearest) {
        for (LivingEntity other : nearest) {
            if (other != body && other instanceof Villager villager
                    && villager.getBrain().isMemoryValue(MemoryModuleType.JOB_SITE, site)) return true;
        }
        return false;
    }
}

@Mixin(YieldJobSite.class)
abstract class CrowdVillagerYieldEffectsMixin {
    @WrapMethod(method = "lambda$create$2")
    private static boolean fabrolia$transferJob(BehaviorBuilder.Instance<Villager> instance,
            MemoryAccessor<IdF.Mu, GlobalPos> potential, MemoryAccessor<IdF.Mu, List<LivingEntity>> nearest,
            MemoryAccessor<?, ?> walk, MemoryAccessor<?, ?> look, float speed, ServerLevel level, Villager body,
            long timestamp, Operation<Boolean> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && !body.isBaby()
                && body.getVillagerData().profession().is(VillagerProfession.NONE) && !instance.get(nearest).isEmpty()) {
            GlobalPos site = instance.get(potential);
            // Enclose the candidate's createPath call, before acquiring its navigation monitor.
            return CrowdPhase.callOnCoordinator(() -> body.isAlive()
                    && body.getBrain().isMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE, site)
                    && !body.getBrain().hasMemoryValue(MemoryModuleType.JOB_SITE)
                    && original.call(instance, potential, nearest, walk, look, speed, level, body, timestamp));
        }
        return original.call(instance, potential, nearest, walk, look, speed, level, body, timestamp);
    }
}

@Mixin(InteractWithDoor.class)
abstract class CrowdVillagerDoorEffectsMixin {
    @WrapMethod(method = "lambda$create$2")
    private static boolean fabrolia$openDoor(BehaviorBuilder.Instance<LivingEntity> instance,
            MemoryAccessor<IdF.Mu, Path> pathMemory, MemoryAccessor<OptionalBox.Mu, Set<GlobalPos>> doors,
            MutableObject<Node> last, MutableInt cooldown, MemoryAccessor<OptionalBox.Mu, List<LivingEntity>> nearest,
            ServerLevel level, LivingEntity body, long timestamp, Operation<Boolean> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            Path path = instance.get(pathMemory);
            if (!path.notStarted() && !path.isDone()
                    && (level.getBlockState(path.getPreviousNode().asBlockPos()).is(BlockTags.MOB_INTERACTABLE_DOORS)
                    || level.getBlockState(path.getNextNode().asBlockPos()).is(BlockTags.MOB_INTERACTABLE_DOORS))) {
                return CrowdPhase.callOnCoordinator(() -> original.call(instance, pathMemory, doors, last, cooldown, nearest, level, body, timestamp));
            }
        }
        return original.call(instance, pathMemory, doors, last, cooldown, nearest, level, body, timestamp);
    }

    @WrapMethod(method = "closeDoorsThatIHaveOpenedOrPassedThrough")
    private static void fabrolia$closeDoors(ServerLevel level, LivingEntity body, Node from, Node to,
                                           Set<GlobalPos> doors, Optional<List<LivingEntity>> nearby, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && !doors.isEmpty()) {
            CrowdPhase.runOnCoordinator(() -> original.call(level, body, from, to, doors, nearby));
        } else {
            original.call(level, body, from, to, doors, nearby);
        }
    }
}

@Mixin(HarvestFarmland.class)
abstract class CrowdVillagerHarvestEffectsMixin {
    @Shadow private BlockPos aboveFarmlandPos;
    @Shadow private long nextOkStartTime;

    @WrapMethod(method = "tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/npc/villager/Villager;J)V")
    private void fabrolia$harvest(ServerLevel level, Villager body, long timestamp, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && timestamp > nextOkStartTime
                && aboveFarmlandPos != null && aboveFarmlandPos.closerToCenterThan(body.position(), 1.0)) {
            CrowdPhase.runOnCoordinator(() -> original.call(level, body, timestamp));
        } else {
            original.call(level, body, timestamp);
        }
    }
}

@Mixin(WorkAtComposter.class)
abstract class CrowdVillagerComposterEffectsMixin {
    @WrapMethod(method = "useWorkstation")
    private void fabrolia$compost(ServerLevel level, Villager body, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(() -> original.call(level, body));
        else original.call(level, body);
    }
}

@Mixin(BellBlock.class)
abstract class CrowdBellEffectsMixin {
    @WrapMethod(method = "attemptToRing(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)Z")
    private boolean fabrolia$ringBell(Entity entity, Level level, BlockPos pos, Direction direction,
                                     Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(entity, level, pos, direction))
                : original.call(entity, level, pos, direction);
    }
}

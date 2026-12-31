package com.axalotl.fabrolia.common.compat.mobs;

import com.axalotl.fabrolia.common.compat.mobs.MobProofTest.Base;
import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Pair;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.DoNothing;
import net.minecraft.world.entity.ai.behavior.RunOne;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Ordinary mobs that must not lose their island. */
final class HarmlessMobs {
    private static final EntityType<?> FRIEND = EntityTypes.IRON_GOLEM;

    static final class SmallBrain extends Base {
        @Override public void tick() {
            var idle = new RunOne<LivingEntity>(ImmutableList.of(Pair.of(new DoNothing(20, 40), FRIEND.hashCode())));
            idle.getStatus();
        }
    }

    static final class Tamed extends Base {
        private Optional<EntityReference<LivingEntity>> owner = Optional.empty();
        @Override public void customServerAiStep(ServerLevel level) {
            owner = Optional.ofNullable(level.getPlayerByUUID(getUUID())).map(EntityReference::of);
        }
    }

    static final class Allied extends Base {
        @Override public void customServerAiStep(ServerLevel level) {
            var near = level.getNearestPlayer(this, 8);
            if (near != null && getTeam() != null && getTeam().isAlliedTo(near.getTeam())) heal(1);
        }
    }

    interface Speed { float of(LivingEntity mob); }

    static final class Run extends Goal {
        private final Base mob;
        private Speed speed = _ -> 1;
        Run(Base mob) { this.mob = mob; }
        Run speed(Speed value) { speed = value; return this; }
        @Override public boolean canUse() { return true; }
        @Override public void tick() { mob.setDeltaMovement(new Vec3(speed.of(mob), 0, 0)); }
    }

    static final class BuiltGoal extends Base {
        @Override protected void registerGoals() { goalSelector.addGoal(0, new Run(this).speed(_ -> 2)); }
    }

    static final class Herd extends Base {
        private final List<LivingEntity> herd = new ArrayList<>();
        @Override public void customServerAiStep(ServerLevel level) {
            herd.clear();
            herd.addAll(level.getEntitiesOfClass(LivingEntity.class, getBoundingBox().inflate(8)));
            for (var other : herd) other.push(this);
        }
    }

    static final class Loot extends Base {
        private static final Identifier TABLE = Identifier.parse("pond:gift");
        @Override public void customServerAiStep(ServerLevel level) {
            if (level.getHeight(Heightmap.Types.WORLD_SURFACE, getBlockX(), getBlockZ()) > 0) setCustomName(null);
            if (TABLE.getPath().isEmpty()) level.getServer().reloadableRegistries().lookup();
        }
    }
}

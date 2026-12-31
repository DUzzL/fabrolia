package com.axalotl.fabrolia.common.compat.mobs;

import com.axalotl.fabrolia.common.compat.mobs.MobProofTest.Base;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.ActivityData;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityTypeTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Ways in which a mob changes what another island can reach. */
final class UnsafeMobs {
    @FunctionalInterface interface Change { void apply(Map<Integer, Integer> map, int id); }

    static final class OwnFunction extends Base {
        static final Map<Integer, Integer> SHARED = new HashMap<>();
        private final Change change = (map, id) -> map.put(id, 1);
        @Override public void tick() { change.apply(SHARED, getId()); }
    }

    @Mixin(LevelChunk.class) interface ChunkAccessor { @Accessor("blockEntities") Map<BlockPos, BlockEntity> blocks(); }

    static final class ChunkField extends Base {
        @Override public void tick() { ((ChunkAccessor) level().getChunkAt(blockPosition())).blocks().clear(); }
    }

    static final class EveryPlayer extends Base {
        @Override public void tick() { for (var player : level().getServer().getPlayerList().getPlayers()) player.fallDistance = 0; }
    }

    static final class Storage extends Base {
        @Override public void tick() { level().getServer().getCommandStorage().set(Identifier.parse("pond:state"), new CompoundTag()); }
    }

    interface Tagged { CompoundTag tag(); }

    @Mixin(ServerLevel.class) static final class LevelTag implements Tagged {
        private final CompoundTag tag = new CompoundTag();
        @Override public CompoundTag tag() { return tag; }
    }

    static final class LevelField extends Base {
        @Override public void tick() { ((Tagged) level()).tag().putInt("id", getId()); }
    }

    interface Used { Map<Integer, Integer> uses(); }

    @Mixin(Item.class) static final class ItemUses implements Used {
        private final Map<Integer, Integer> uses = new HashMap<>();
        @Override public Map<Integer, Integer> uses() { return uses; }
    }

    static final class ItemField extends Base {
        @Override public void tick() { ((Used) getMainHandItem().getItem()).uses().put(getId(), 1); }
    }

    static final class FarAttribute extends Base {
        @Override public void customServerAiStep(ServerLevel level) {
            if (level.getEntity(getUUID()) instanceof LivingEntity far) far.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(1);
        }
    }

    static final class MapGoal extends Goal {
        private final Map<Integer, Integer> map;
        MapGoal(Map<Integer, Integer> map) { this.map = map; }
        @Override public boolean canUse() { return true; }
        @Override public void tick() { map.put(1, 1); }
    }

    static final class OneGoal extends Base {
        private static final Goal GOAL = new MapGoal(new HashMap<>());
        @Override protected void registerGoals() { goalSelector.addGoal(0, GOAL); }
    }

    static final class Counts {
        final Map<Integer, Integer> map = new HashMap<>();
        void count(int id) { map.put(id, 1); }
    }

    static final class BoundMethod extends Base {
        static final Counts COUNTS = new Counts();
        static final Consumer<Integer> COUNT = COUNTS::count;
        @Override public void tick() { COUNT.accept(getId()); }
    }

    static final class Varargs extends Base {
        static final Map<Integer, Integer> SHARED = new HashMap<>();
        @SafeVarargs static void touch(Map<Integer, Integer>... maps) { for (var map : maps) map.put(1, 1); }
        @Override public void tick() { touch(SHARED); }
    }

    static final class ListInAList extends Base {
        static final List<Integer> SHARED = new ArrayList<>();
        @Override public void tick() {
            List<List<Integer>> local = new ArrayList<>();
            local.add(SHARED);
            local.getFirst().add(getId());
        }
    }

    static final class View extends Base {
        static final List<Integer> SHARED = new ArrayList<>();
        @Override public void tick() { Lists.reverse(SHARED).add(getId()); }
    }

    static final class RecentlyUsed extends Base {
        static final Map<Integer, Integer> RECENT = new LinkedHashMap<>(16, 0.75f, true);
        @Override public void tick() { RECENT.get(getId()); }
    }

    static final class Collected extends Base {
        static final List<Integer> SHARED = new ArrayList<>();
        @Override public void tick() { List.of(getId()).stream().collect(Collectors.toCollection(() -> SHARED)); }
    }

    enum Phase {
        ONE;
        final Map<Integer, Integer> map = new HashMap<>();
        void enter(int id) { map.put(id, 1); }
    }

    static final class EnumField extends Base {
        @Override public void tick() { Phase.valueOf("ONE").enter(getId()); }
    }

    interface Tracker { void track(int id); }
    static class SeenTracker {
        static final Map<Integer, Integer> SEEN = new HashMap<>();
        public void track(int id) { SEEN.put(id, 1); }
    }
    static final class InheritedTracker extends SeenTracker implements Tracker {}

    static final class InheritedBody extends Base {
        private Tracker tracker;
        @Override public void tick() { if (tracker != null) tracker.track(getId()); }
    }

    static final class Key {
        static final Map<Integer, Integer> SEEN = new HashMap<>();
        @Override public int hashCode() { SEEN.put(1, 1); return 1; }
    }

    static final class KeyCallback extends Base {
        @Override public void tick() { new HashMap<Key, Integer>().put(new Key(), 1); }
    }

    static final class Giver {
        static final Map<Integer, Integer> SHARED = new HashMap<>();
        static void give(Receiver mob) { mob.set(SHARED); }
    }

    static final class Receiver extends Base {
        private Map<Integer, Integer> map;
        void set(Map<Integer, Integer> value) { map = value; }
        @Override public void tick() { if (map != null) map.put(getId(), 1); }
    }

    static final class OtherThread extends Base {
        private int count;
        @Override public void tick() { Util.backgroundExecutor().execute(() -> count++); }
    }

    static final class SharedBehavior extends Behavior<BehaviorFromAFactory> {
        static final Map<Integer, Integer> SEEN = new HashMap<>();
        SharedBehavior() { super(Map.of()); }
        @Override protected void tick(ServerLevel level, BehaviorFromAFactory mob, long time) { SEEN.put(mob.getId(), 1); }
    }

    static final class Brains {
        static Brain.Provider<BehaviorFromAFactory> provider() {
            return Brain.provider(List.of(), mob -> List.of(ActivityData.create(Activity.CORE, 0, ImmutableList.of(new SharedBehavior()))));
        }
    }

    static final class BehaviorFromAFactory extends Base {
        private static final Brain.Provider<BehaviorFromAFactory> BRAIN = Brains.provider();
        @Override protected Brain<BehaviorFromAFactory> makeBrain(Brain.Packed packed) { return BRAIN.makeBrain(this, packed); }
    }

    static final class FarReference extends Base {
        private EntityReference<FarReference> partner;
        @Override public void tick() {
            var other = EntityReference.get(partner, level(), FarReference.class);
            if (other != null) other.fallDistance = 0;
        }
    }

    static final class WholeLevel extends Base {
        @Override public void customServerAiStep(ServerLevel level) {
            for (var other : level.getEntities(EntityTypeTest.forClass(WholeLevel.class), _ -> true)) other.fallDistance = 0;
        }
    }

    static final class Border extends Base {
        @Override public void customServerAiStep(ServerLevel level) { level.getWorldBorder().setSize(100); }
    }

    static final class SaveAll extends Base {
        @Override public void customServerAiStep(ServerLevel level) { level.getDataStorage().saveAndJoin(); }
    }

    static final class CopiedPlayers extends Base {
        @Override public void tick() {
            for (var player : new ArrayList<>(level().getServer().getPlayerList().getPlayers())) player.fallDistance = 0;
        }
    }

    static final class CopiedElements extends Base {
        static final List<Counts> SHARED = List.of(new Counts());
        @Override public void tick() { new ArrayList<>(SHARED).getFirst().count(getId()); }
    }

    static final class SharedDefault extends Base {
        static final List<Integer> NONE = new ArrayList<>();
        @Override public void tick() { new HashMap<Integer, List<Integer>>().getOrDefault(getId(), NONE).add(getId()); }
    }

    static final class MappedEntity extends Base {
        @Override public void customServerAiStep(ServerLevel level) { Optional.of(getUUID()).map(level::getEntity).ifPresent(far -> far.fallDistance = 0); }
    }

    static final class FarVarargs extends Base {
        static void land(ServerPlayer... players) { for (var player : players) player.fallDistance = 0; }
        @Override public void tick() { for (var player : level().getServer().getPlayerList().getPlayers()) land(player); }
    }

    static final class Grid extends Base {
        static final int[][] GRID = new int[4][4];
        @Override public void tick() { GRID.clone()[0][0] = getId(); }
    }

    static final class WeakCache extends Base {
        static final Map<Object, Integer> CACHE = new WeakHashMap<>();
        @Override public void tick() { if (CACHE.get(this) != null) heal(1); }
    }

    interface Marked {
        Map<Integer, Integer> SEEN = new HashMap<>();
        default void mark(int id) { SEEN.put(id, 1); }
    }

    static final class MarkedBlock extends Block implements Marked { MarkedBlock() { super(Properties.of()); } }

    static final class InterfaceBody extends Base {
        @Override public void tick() { if (level().getBlockState(blockPosition()).getBlock() instanceof MarkedBlock block) block.mark(getId()); }
    }

    static final class MethodReference extends Base {
        static final List<Tracker> SHARED = List.of(new InheritedTracker());
        @Override public void tick() { SHARED.forEach(tracker -> tracker.track(getId())); }
    }

    static final class LogFile extends Base {
        @Override public void tick() {
            try {
                Files.writeString(Path.of("mobs.txt"), "x");
            } catch (IOException ignored) {}
        }
    }
}

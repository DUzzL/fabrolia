package com.axalotl.fabrolia.fabric.gametest;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.crowd.CrowdGameEventLevel;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase.Refusal;
import com.mojang.logging.LogUtils;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntitySpawnRequest;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.EquipmentSlotGroup;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents;
import net.minecraft.world.item.enchantment.effects.AllOf;
import net.minecraft.world.item.enchantment.effects.RunFunction;
import net.minecraft.world.level.gameevent.BlockPositionSource;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gameevent.GameEventListener;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class VanillaMobGameTest {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int TICK_TIMEOUT = 80;
    private static final Set<EntityType<?>> CLEAN_TYPES = Set.of(
            EntityTypes.COW, EntityTypes.PIG, EntityTypes.SHEEP, EntityTypes.VILLAGER, EntityTypes.ZOMBIE,
            EntityTypes.CAMEL, EntityTypes.CAMEL_HUSK, EntityTypes.ELDER_GUARDIAN, EntityTypes.GHAST,
            EntityTypes.GIANT, EntityTypes.HAPPY_GHAST, EntityTypes.RAVAGER, EntityTypes.SNIFFER);
    private static final List<EntityType<? extends Mob>> LIVE_TYPES = List.of(
            EntityTypes.COW, EntityTypes.PIG, EntityTypes.SHEEP, EntityTypes.VILLAGER,
            EntityTypes.HUSK, EntityTypes.BEE, EntityTypes.COD, EntityTypes.IRON_GOLEM);

    @GameTest
    public void vanillaMobRegistryAdmission(GameTestHelper test) {
        var registry = BuiltInRegistries.ENTITY_TYPE;
        var coverage = new ArrayList<String>();
        var classes = new HashSet<Class<?>>();
        var failures = new ArrayList<String>();
        // Include disabled types in the classification audit; none of these instances enter the world.
        var request = new EntitySpawnRequest(EntitySpawnReason.COMMAND, true);
        withWorldOwnership(() -> {
            for (var entry : registry.entrySet()) {
                var id = entry.getKey().identifier();
                if (!id.getNamespace().equals("minecraft")) continue;
                var type = entry.getValue();
                if (type == EntityTypes.PLAYER) continue; // The player factory deliberately returns null.
                var entity = type.create(test.getLevel(), request);
                if (entity == null) {
                    failures.add(id + " has no runtime instance");
                    continue;
                }
                var refusal = CrowdPhase.refusal(entity);
                if (entity instanceof Mob) {
                    classes.add(entity.getClass());
                    coverage.add(id + "=" + (refusal == null ? "eligible" : refusal));
                    if (refusal == Refusal.CLASS || (CLEAN_TYPES.contains(type) && refusal != null)) {
                        failures.add(id + " unexpectedly refused: " + refusal);
                    }
                } else if (refusal != Refusal.CLASS) {
                    failures.add(id + " is not a Mob; expected CLASS, got " + refusal);
                }
            }
        });
        coverage.sort(String::compareTo);
        LOGGER.info("Crowd admission classified {} vanilla mob types across {} runtime classes: {}",
                coverage.size(), classes.size(), coverage);
        test.assertFalse(coverage.isEmpty(), "no vanilla mob factories exercised");
        test.assertTrue(failures.isEmpty(), String.join("; ", failures));
        test.succeed();
    }

    @GameTest(maxTicks = TICK_TIMEOUT)
    public void representativeMobsRemainEligibleAfterServerTick(GameTestHelper test) {
        var fixture = new LiveMobFixture(test);
        test.onEachTick(() -> withWorldOwnership(fixture::advance));
        test.runAtTickTime(TICK_TIMEOUT, () -> withWorldOwnership(fixture::timedOut));
    }

    @GameTest
    public void nonMobsModdedMobsAndMountsAreRefused(GameTestHelper test) {
        withWorldOwnership(() -> {
            expectRefusal(test, create(test, EntityTypes.ARMOR_STAND), Refusal.CLASS, "armor stand");
            expectRefusal(test, new ModdedCow(test.getLevel()), Refusal.CLASS, "modded subclass using a vanilla type");
            for (var type : List.of(EntityTypes.OAK_BOAT, EntityTypes.MINECART, EntityTypes.HORSE)) {
                var vehicle = create(test, type);
                var passenger = create(test, EntityTypes.COW);
                expectRefusal(test, passenger, null, "before mounting");
                expectRefusal(test, vehicle, vehicle instanceof Mob ? null : Refusal.CLASS, "before carrying a passenger");
                test.assertTrue(passenger.startRiding(vehicle, true, false), "could not mount " + type);
                expectRefusal(test, passenger, Refusal.MOUNT, "riding " + type);
                expectRefusal(test, vehicle, vehicle instanceof Mob ? Refusal.MOUNT : Refusal.CLASS, "carrying a passenger");
            }
        });
        test.succeed();
    }

    @GameTest
    public void onlyEquippedFunctionEffectsRequireSerialTicks(GameTestHelper test) {
        withWorldOwnership(() -> {
            var cow = create(test, EntityTypes.COW);
            var definition = Enchantment.definition(HolderSet.direct(), 1, 1,
                    Enchantment.constantCost(1), Enchantment.constantCost(1), 1, EquipmentSlotGroup.MAINHAND);
            var sword = new ItemStack(Items.IRON_SWORD);
            sword.enchant(Holder.direct(Enchantment.enchantment(definition)
                    .build(Identifier.parse("pack:ordinary"))), 1);
            cow.setItemSlot(EquipmentSlot.MAINHAND, sword);
            expectRefusal(test, cow, null, "ordinary enchantment");

            sword.enchant(Holder.direct(Enchantment.enchantment(definition)
                    .withEffect(EnchantmentEffectComponents.TICK, new AllOf.EntityEffects(
                            List.of(new RunFunction(Identifier.parse("pack:teleport")))))
                    .build(Identifier.parse("pack:callback"))), 1);
            expectRefusal(test, cow, Refusal.FUNCTION, "nested function added to equipped stack");
            cow.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
            expectRefusal(test, cow, null, "after removing the stack");
        });
        test.succeed();
    }

    @GameTest
    public void unsafeMobStatesAreRefusedIndependently(GameTestHelper test) {
        withWorldOwnership(() -> {
            var cow = create(test, EntityTypes.COW);
            expectRefusal(test, cow, null, "fresh");

            cow.setPortalCooldown(40);
            expectRefusal(test, cow, Refusal.PORTAL, "portal cooldown");
            cow.setPortalCooldown(0);
            expectRefusal(test, cow, null, "after the portal state clears");

            cow.setRemainingFireTicks(20);
            expectRefusal(test, cow, Refusal.FIRE, "burning");
            cow.clearFire();

            test.assertTrue(cow.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 20)), "could not apply slowness");
            expectRefusal(test, cow, Refusal.EFFECT, "active effect");
            cow.removeEffect(MobEffects.SLOWNESS);

            cow.setDeltaMovement(1, 0, 0);
            expectRefusal(test, cow, Refusal.SPEED, "fast movement");
            cow.setDeltaMovement(Vec3.ZERO);

            var normalBox = cow.getBoundingBox();
            cow.setBoundingBox(normalBox.inflate(2));
            expectRefusal(test, cow, Refusal.BOX, "oversized collision box");
            cow.setBoundingBox(normalBox);
            expectRefusal(test, cow, null, "normal box and movement restored");

            cow.discard();
            expectRefusal(test, cow, Refusal.REMOVED, "discarded");
        });
        test.succeed();
    }

    @GameTest
    public void registeredListenerReceivesEventsAcrossSectionEdges(GameTestHelper test) {
        withWorldOwnership(() -> {
            // GameTests run on Main, not in a crowd body. Check the index and live delivery separately.
            var level = test.getLevel();
            var sections = ((CrowdGameEventLevel) level).fabrolia$listenerSections();
            var section = SectionPos.of(test.absolutePos(new BlockPos(2, 3, 2)).above(48));
            var center = section.center();
            // Lithium's dispatcher looks up registries of loaded chunks, not standalone registries.
            var chunk = level.getChunkSource().getChunkNow(section.x(), section.z());
            test.assertTrue(chunk != null, "listener fixture chunk is not loaded");

            var event = GameEvent.ITEM_INTERACT_START; // Not a vanilla vibration; no world mutations needed.
            var context = new GameEvent.Context(null, null);
            int radius = event.value().notificationRadius();
            for (var edge : Direction.values()) {
                int blocksToEdge = edge.getAxisDirection() == Direction.AxisDirection.POSITIVE
                        ? SectionPos.SECTION_HALF_SIZE - 1 : SectionPos.SECTION_HALF_SIZE;
                var listenerPos = center.relative(edge, blocksToEdge);
                // The listener's section is included exactly at the range endpoint along this axis.
                var eventPos = listenerPos.relative(edge, radius);
                var listener = new GameEventListener() {
                    private final BlockPositionSource source = new BlockPositionSource(listenerPos);
                    private int deliveries;

                    @Override
                    public BlockPositionSource getListenerSource() {
                        return source;
                    }

                    @Override
                    public int getListenerRadius() {
                        return radius;
                    }

                    @Override
                    public boolean handleGameEvent(ServerLevel eventLevel, Holder<GameEvent> received,
                                                   GameEvent.Context receivedContext, Vec3 position) {
                        if (received != event || receivedContext != context) return false;
                        deliveries++;
                        return true;
                    }
                };
                // Unregistering the last listener can remove this registry from the chunk.
                var registry = chunk.getListenerRegistry(section.y());
                try {
                    registry.register(listener);
                    test.assertTrue(sections.mayReceive(eventPos.getX(), eventPos.getY(), eventPos.getZ(), radius),
                            "listener section was excluded at the " + edge + " range endpoint");
                    level.gameEvent(event, eventPos, context);
                    test.assertValueEqual(listener.deliveries, 1, "live deliveries across the " + edge + " section edge");
                } finally {
                    registry.unregister(listener);
                }
                level.gameEvent(event, eventPos, context);
                test.assertValueEqual(listener.deliveries, 1, "live deliveries after unregistering at the " + edge + " edge");
            }
        });
        test.succeed();
    }

    private static <E extends Entity> E create(GameTestHelper test, EntityType<E> type) {
        E entity = type.create(test.getLevel(), EntitySpawnReason.COMMAND);
        test.assertTrue(entity != null, "could not construct " + type);
        return entity;
    }

    private static void expectRefusal(GameTestHelper test, Entity entity, Refusal expected, String state) {
        var actual = CrowdPhase.refusal(entity);
        test.assertTrue(actual == expected, entity.getType() + " (" + state + "): expected "
                + (expected == null ? "eligible" : expected) + ", got " + (actual == null ? "eligible" : actual));
    }

    private static void withWorldOwnership(Runnable body) {
        // GameTest callbacks run on Main; a test chunk's autonomous island can still be ticking.
        boolean acquired = IslandCommands.quiesceAllExcept(null);
        try {
            body.run();
        } finally {
            if (acquired) IslandCommands.releaseAllExcept();
        }
    }

    private static final class LiveMobFixture {
        private final GameTestHelper test;
        private final Vec3 spawn;
        private int next;
        private Mob mob;

        LiveMobFixture(GameTestHelper test) {
            this.test = test;
            spawn = test.absoluteVec(new Vec3(3.5, 4.0, 3.5));
        }

        void advance() {
            var level = test.getLevel();
            if (mob != null) {
                if (mob.isAlive() && mob.tickCount == 0) return;
                try {
                    test.assertTrue(mob.isAlive() && level.getEntity(mob.getUUID()) == mob && mob.tickCount > 0,
                            "fixture mob was lost before its first server tick: " + mob.getType());
                    expectRefusal(test, mob, null, "after its first observed server tick");
                    LOGGER.info("Crowd admission eligible after {} live ticks: {}", mob.tickCount, mob.getType());
                } finally {
                    discard();
                }
            }
            if (next == LIVE_TYPES.size()) {
                test.succeed();
                return;
            }
            // One live species at a time so another probe cannot change its AI or admission state.
            var candidate = create(test, LIVE_TYPES.get(next++));
            expectRefusal(test, candidate, null, "fresh");
            candidate.snapTo(spawn.x, spawn.y, spawn.z, 0, 0);
            candidate.setPersistenceRequired();
            test.assertTrue(level.addFreshEntity(candidate), "could not add " + candidate.getType());
            mob = candidate;
        }

        void timedOut() {
            var pending = mob == null ? LIVE_TYPES.get(next) : mob.getType();
            discard();
            test.fail("never observed an eligible server tick for " + pending);
        }

        private void discard() {
            if (mob != null && !mob.isRemoved()) mob.discard();
            mob = null;
        }
    }

    private static final class ModdedCow extends Cow {
        ModdedCow(ServerLevel level) {
            super(EntityTypes.COW, level);
        }
    }
}

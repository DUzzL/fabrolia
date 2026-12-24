package com.axalotl.fabrolia.common.regions.crowd;

import java.util.Optional;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SyncedDataHolder;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.network.syncher.SynchedEntityData.DataItem;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.equine.SkeletonHorse;
import net.minecraft.world.entity.animal.fish.Pufferfish;
import net.minecraft.world.entity.animal.parrot.Parrot;
import net.minecraft.world.entity.npc.wanderingtrader.WanderingTrader;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.getStatic;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrowdPassiveTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void breedingEligibilityGatesTheCowOnlyWhileEitherParentCouldMate() throws Exception {
        Cow cow = allocate(Cow.class);
        assertFalse(CrowdPassive.requiresOwner(cow));
        set(Animal.class, cow, "inLove", 60);
        assertTrue(CrowdPassive.requiresOwner(cow));
        cow.resetLove();
        assertFalse(CrowdPassive.requiresOwner(cow));
    }

    @Test
    void unownedAndSittingParrotsDoNotCreateAnOwnerTransportVisit() throws Exception {
        Parrot parrot = allocate(Parrot.class);
        EntityDataAccessor<Optional<EntityReference<LivingEntity>>> owner = getStatic(TamableAnimal.class, "DATA_OWNERUUID_ID");
        var ownerSlot = installSlot(parrot, owner, Optional.empty());
        assertFalse(CrowdPassive.requiresOwner(parrot));
        ownerSlot.setValue(Optional.of(EntityReference.of(new UUID(0, 1))));
        assertTrue(CrowdPassive.requiresOwner(parrot));
        parrot.setOrderedToSit(true);
        assertFalse(CrowdPassive.requiresOwner(parrot));
    }

    @Test
    void aTrappedSkeletonHorseAndInflatedPufferfishCannotEnterTheWindow() throws Exception {
        SkeletonHorse horse = allocate(SkeletonHorse.class);
        assertFalse(CrowdPassive.requiresOwner(horse));
        set(SkeletonHorse.class, horse, "isTrap", true);
        assertTrue(CrowdPassive.requiresOwner(horse));

        Pufferfish fish = allocate(Pufferfish.class);
        EntityDataAccessor<Integer> puff = getStatic(Pufferfish.class, "PUFF_STATE");
        var puffSlot = installSlot(fish, puff, Pufferfish.STATE_SMALL);
        assertFalse(CrowdPassive.requiresOwner(fish));
        puffSlot.setValue(Pufferfish.STATE_MID);
        assertTrue(CrowdPassive.requiresOwner(fish));
        puffSlot.setValue(Pufferfish.STATE_FULL);
        assertTrue(CrowdPassive.requiresOwner(fish));
    }

    @Test
    void traderKeepsOpenTradeAndLastDespawnTickOnOwner() throws Exception {
        WanderingTrader trader = allocate(WanderingTrader.class);
        EntityDataAccessor<Byte> flags = getStatic(LivingEntity.class, "DATA_LIVING_ENTITY_FLAGS");
        installSlot(trader, flags, (byte) 0);
        trader.setDespawnDelay(2);
        assertFalse(CrowdPassive.requiresOwner(trader));
        trader.setTradingPlayer(allocate(ServerPlayer.class));
        assertTrue(CrowdPassive.requiresOwner(trader));
        trader.setTradingPlayer(null);
        trader.setDespawnDelay(1);
        assertTrue(CrowdPassive.requiresOwner(trader));
    }

    private static <T> DataItem<T> installSlot(Entity actor, EntityDataAccessor<T> accessor, T value) throws Exception {
        // Only this slot participates in the real vanilla getter. The world, network
        // and data-change callbacks are absent; no entity is published or ticked here.
        var slot = new DataItem<>(accessor, value);
        var slots = new DataItem<?>[accessor.id() + 1];
        slots[accessor.id()] = slot;
        var constructor = SynchedEntityData.class.getDeclaredConstructor(SyncedDataHolder.class, DataItem[].class);
        constructor.setAccessible(true);
        set(Entity.class, actor, "entityData", constructor.newInstance(actor, slots));
        return slot;
    }
}

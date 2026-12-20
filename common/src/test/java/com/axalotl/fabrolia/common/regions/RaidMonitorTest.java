package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.entity.RaidMixin;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit D-15: one monitor per raid serialises the cross-region raid mutators. */
final class RaidMonitorTest {

    @Test
    void mutatorsHoldTheRaidMonitor() throws Exception {
        RaidMixin raid = new RaidMixin();
        Method leader = RaidMixin.class.getDeclaredMethod("fabrolia$removeLeader", int.class, Operation.class);
        leader.setAccessible(true);
        Operation<Void> body = arguments -> {
            assertTrue(Thread.holdsLock(raid), "the mutator must run under the raid's monitor");
            return null;
        };
        leader.invoke(raid, 3, body);
        assertFalse(Thread.holdsLock(raid));
    }

    @Test
    void everyCrossRegionMutatorIsWrappedOnTheRaid() throws Exception {
        String text = TestSources.fabroliaSource("common/mixin/entity/RaidMixin.java");
        for (String method : new String[]{"addWaveMob(Lnet/minecraft/server/level/ServerLevel;ILnet/minecraft/world/entity/raid/Raider;Z)Z",
                "addWaveMob(Lnet/minecraft/server/level/ServerLevel;ILnet/minecraft/world/entity/raid/Raider;)Z",
                "removeFromRaid", "setLeader", "removeLeader", "addHeroOfTheVillage", "updateBossbar"}) {
            assertTrue(text.contains("@WrapMethod(method = \"" + method + "\")"), method);
        }
        assertFalse(text.contains("tickLockOr"), "the per-region tick lock differs across a raid's regions");
    }
}

package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.utils.SensorConditions;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobSensorRangeTest {
    @Test
    void delayedSightUsesTheObserverNotTheLastScanOnThisThread() throws ReflectiveOperationException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Observer far = observer(0, 24), near = observer(0, 8), target = observer(12, 8);
        TargetingConditions shared = TargetingConditions.forNonCombat().ignoreLineOfSight().ignoreInvisibilityTesting();
        TargetingConditions conditions = SensorConditions.ofThisThread(shared);
        conditions.range(near.range);
        assertTrue(MobSensorRange.forObserver(conditions, far).test(null, far, target));
        assertFalse(MobSensorRange.forObserver(conditions, near).test(null, near, target));
        conditions.range(far.range);
        assertFalse(MobSensorRange.forObserver(conditions, near).test(null, near, target));
        assertTrue(MobSensorRange.forObserver(conditions, far).test(null, far, target));
    }

    private static Observer observer(double x, double range) throws ReflectiveOperationException {
        Observer body = allocate(Observer.class);
        var position = Entity.class.getDeclaredField("position");
        position.setAccessible(true);
        position.set(body, new Vec3(x, 0, 0));
        body.range = range;
        return body;
    }

    private static final class Observer extends Piglin {
        private double range;
        private Observer() { super(null, null); }
        @Override public boolean canBeSeenByAnyone() { return true; }
        @Override public double getAttributeValue(Holder<Attribute> attribute) { return range; }
    }
}

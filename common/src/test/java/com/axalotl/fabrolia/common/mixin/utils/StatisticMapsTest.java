package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.stats.Stat;
import net.minecraft.stats.StatType;
import net.minecraft.stats.Stats;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Vanilla's statistics and criteria with the maps that the mixins put in. */
@Isolated
class StatisticMapsTest {

    private static final class SharedStatistics extends StatTypeMixin<Item> { }

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void vanillaWorksWithTheSharedMapOfAStatisticType() throws Exception {
        SharedStatistics mixin = new SharedStatistics();
        run(StatTypeMixin.class, "fabrolia$shareStatistics", mixin);
        Object shared = TestUnsafe.get(StatTypeMixin.class, mixin, "map");
        assertInstanceOf(ConcurrentHashMap.class, shared);

        StatType<Item> used = Stats.ITEM_USED;
        Object before = TestUnsafe.get(StatType.class, used, "map");
        TestUnsafe.set(StatType.class, used, "map", shared);
        try {
            assertFalse(used.contains(Items.BOW));
            Stat<Item> bow = used.get(Items.BOW);
            assertSame(bow, used.get(Items.BOW));
            assertSame(Items.BOW, bow.getValue());
            assertSame(bow, used.iterator().next());
            assertSame(bow, ObjectiveCriteria.byName(bow.getName()).orElseThrow(), "an objective finds this one");
        } finally {
            TestUnsafe.set(StatType.class, used, "map", before);
        }
    }

    @Test
    void theCriteriaOfVanillaMoveToTheSharedMap() throws Exception {
        Map<String, ObjectiveCriteria> vanilla = TestUnsafe.getStatic(ObjectiveCriteria.class, "CRITERIA_CACHE");
        TestUnsafe.setStatic(ObjectiveCriteriaMixin.class, "CRITERIA_CACHE", vanilla);
        run(ObjectiveCriteriaMixin.class, "fabrolia$shareCriteria", null);
        Map<String, ObjectiveCriteria> shared = TestUnsafe.getStatic(ObjectiveCriteriaMixin.class, "CRITERIA_CACHE");
        assertInstanceOf(ConcurrentHashMap.class, shared);
        assertEquals(vanilla, shared);
        assertSame(ObjectiveCriteria.DUMMY, shared.get("dummy"));
    }

    private static void run(Class<?> mixin, String handler, Object target) throws Exception {
        Method method = mixin.getDeclaredMethod(handler, CallbackInfo.class);
        method.setAccessible(true);
        method.invoke(target, (Object) null);
    }
}

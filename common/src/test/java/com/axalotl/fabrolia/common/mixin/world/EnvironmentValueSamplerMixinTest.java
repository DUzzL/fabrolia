package com.axalotl.fabrolia.common.mixin.world;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.get;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Main clears the cached value while islands ask for it. */
class EnvironmentValueSamplerMixinTest {

    private final EnvironmentValueSamplerMixin sampler = new EnvironmentValueSamplerMixin() {
        @Override
        protected Object computeValueNotPositional() {
            return true;
        }
    };

    private Object handler(String name, Class<?>[] types, Object... args) throws Exception {
        Method method = EnvironmentValueSamplerMixin.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(sampler, args);
    }

    private Object cached() throws Exception {
        return handler("fabrolia$cachedInThisTick", new Class<?>[]{Object.class}, "vanilla's field");
    }

    private Object compute(Operation<Object> vanilla) throws Exception {
        return handler("fabrolia$keepWithItsTick", new Class<?>[]{Object.class, Operation.class}, sampler, vanilla);
    }

    private void nextTick() throws Exception {
        int tick = (int) get(EnvironmentValueSamplerMixin.class, sampler, "cacheTickId");
        set(EnvironmentValueSamplerMixin.class, sampler, "cacheTickId", tick + 1);
    }

    /** Between the two reads of vanilla's getDimensionValue. */
    @Test
    void aClearedCacheIsComputedAgain() throws Exception {
        Class<?>[] types = {Object.class};
        assertEquals(true, handler("fabrolia$neverTheClearedCache", types, (Object) null));
        assertEquals(false, handler("fabrolia$neverTheClearedCache", types, false), "a cached value is returned as it is");
    }

    @Test
    void aValueHoldsForTheTickItWasWorkedOutIn() throws Exception {
        assertNull(cached(), "nobody has asked yet");
        assertEquals("day", compute(args -> "day"));
        assertEquals("day", cached());
        nextTick();
        assertNull(cached());
    }

    @Test
    void anIslandThatIsLateDoesNotFillTheCacheOfTheNextTick() throws Exception {
        assertEquals("day", compute(args -> {
            try {
                nextTick();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            return "day";
        }), "the island itself is still in its tick");
        assertNull(cached(), "Main's tick is a night one");
        assertEquals("night", compute(args -> "night"));
        assertEquals("night", cached());
    }
}

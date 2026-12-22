package com.axalotl.fabrolia.common.mixin.world;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Main clears the cached value between the two reads of vanilla's getDimensionValue. */
class EnvironmentValueSamplerMixinTest {

    @Test
    void aClearedCacheIsComputedAgain() throws Exception {
        Object sampler = new EnvironmentValueSamplerMixin() {
            @Override
            protected Object computeValueNotPositional() {
                return true;
            }
        };
        Method guard = EnvironmentValueSamplerMixin.class.getDeclaredMethod(
                "fabrolia$neverTheClearedCache", Object.class);
        guard.setAccessible(true);
        assertEquals(true, guard.invoke(sampler, (Object) null));
        assertEquals(false, guard.invoke(sampler, false), "a cached value is returned as it is");
    }
}

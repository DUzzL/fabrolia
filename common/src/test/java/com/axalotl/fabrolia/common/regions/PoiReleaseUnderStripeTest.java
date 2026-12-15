package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Audit D-20: vanilla callers check a POI before {@code release} outside the
 * stripe; the existence check that decides whether to release runs under it.
 */
final class PoiReleaseUnderStripeTest {

    @Test
    void releaseChecksExistenceInsideTheColumnStripe() throws Exception {
        String text = TestSources.fabroliaSource("common/mixin/entity/movement/PoiManagerMixin.java");
        int wrap = text.indexOf("@WrapMethod(method = \"release\")");
        int stripe = text.indexOf("PoiStripes.mutateColumn(", wrap);
        int check = text.indexOf("self.exists(pos, type -> true) && original.call(pos)", stripe);
        int next = text.indexOf("@WrapMethod", wrap + 1);
        assertTrue(wrap >= 0 && stripe > wrap && check > stripe && next > check,
                "a POI removed by another island before release must answer false under the stripe");
    }
}

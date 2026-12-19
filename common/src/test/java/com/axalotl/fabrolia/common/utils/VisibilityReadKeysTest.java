package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap;
import net.minecraft.world.level.entity.Visibility;
import org.junit.jupiter.api.Test;

import static net.minecraft.world.level.entity.Visibility.*;
import static org.junit.jupiter.api.Assertions.assertSame;

class VisibilityReadKeysTest {
    @Test void repeatedContactsSeeChangesUnderTheSameKeyAndOnDifferentLevels() {
        var reader = new Long2ObjectConcurrentHashMap.KeyMemo();
        var level = Long2ObjectConcurrentHashMap.<Visibility>withReadKeys(() -> reader);
        var other = Long2ObjectConcurrentHashMap.<Visibility>withReadKeys(() -> reader);
        level.defaultReturnValue(HIDDEN);
        other.defaultReturnValue(HIDDEN);
        for (long pos : new long[]{0, -1, 0x80000000_00000001L, Long.MAX_VALUE, 0x00000001_80000001L}) {
            assertSame(HIDDEN, level.get(pos));
            level.put(pos, TICKING);
            assertSame(TICKING, level.get(pos));
            assertSame(HIDDEN, other.get(pos));
            level.put(pos, TRACKED);
            assertSame(TRACKED, level.get(pos));
            level.put(pos ^ (1L << 32), TICKING);
            assertSame(TICKING, level.get(pos ^ (1L << 32)));
            assertSame(TRACKED, level.get(pos));
            level.remove(pos);
            assertSame(HIDDEN, level.get(pos));
        }
    }
}

package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.testsupport.TestAsm;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SensorConditionsTest {

    /** A villager looks around on another thread between the warden's range and the warden's look. */
    @Test
    void theRangeOfAnotherThreadsMobChangesNothing() throws Exception {
        TargetingConditions shared = TargetingConditions.forNonCombat().range(16.0).ignoreInvisibilityTesting();
        TargetingConditions mine = SensorConditions.ofThisThread(shared);
        mine.range(24.0);
        List<TargetingConditions> other = new ArrayList<>();
        Thread villager = new Thread(() -> other.add(SensorConditions.ofThisThread(shared).range(12.0)));
        villager.start();
        villager.join();
        assertNotSame(mine, other.getFirst());
        assertSame(mine, SensorConditions.ofThisThread(shared));
        assertEquals(24.0, value(mine, "range"));
        assertEquals(16.0, value(shared, "range"));
        assertEquals(false, value(mine, "testInvisible"));
        assertNotSame(mine, SensorConditions.ofThisThread(TargetingConditions.forCombat()));
    }

    /** Every read of a shared set goes through the mixin, in just the methods it names. */
    @Test
    void theMixinCoversEveryReadOfTheSharedConditions() throws Exception {
        String conditions = Type.getDescriptor(TargetingConditions.class);
        TreeSet<String> methods = new TreeSet<>(), fields = new TreeSet<>();
        int reads = 0;
        for (MethodNode method : TestAsm.readClass(TestAsm.readClassBytes(Sensor.class)).methods) {
            for (var insn : method.instructions) {
                if (insn.getOpcode() != Opcodes.GETSTATIC || !(insn instanceof FieldInsnNode field)
                        || !field.desc.equals(conditions)) continue;
                reads++;
                methods.add(method.name);
                fields.add(field.name);
            }
        }
        String mixin = TestSources.fabroliaSourceOrThrow("common/mixin/entity/sensor/SensorMixin.java");
        assertTrue(mixin.contains("require = " + reads + ","), "vanilla reads them " + reads + " times");
        for (String method : methods) assertTrue(mixin.contains('"' + method + '"'), method);
        assertEquals(fields.size(), TestSources.occurrences(mixin, "@At(value = \"FIELD\""));
        for (String field : fields) assertTrue(mixin.contains('"' + field + '"'), field);
    }

    private static Object value(TargetingConditions conditions, String field) throws ReflectiveOperationException {
        Field declared = TargetingConditions.class.getDeclaredField(field);
        declared.setAccessible(true);
        return declared.get(conditions);
    }
}

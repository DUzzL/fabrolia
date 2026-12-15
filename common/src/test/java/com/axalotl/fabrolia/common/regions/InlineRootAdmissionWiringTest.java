package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;

class InlineRootAdmissionWiringTest {
    private static final String SCHEDULER =
            "com/axalotl/fabrolia/common/regions/RegionScheduler";
    private static final String WORKER_POOL =
            "com/axalotl/fabrolia/common/regions/RegionWorkerPool";
    private static final String PLAYER_TICKS =
            "com/axalotl/fabrolia/common/regions/RegionalPlayerEntityTicksV2";
    private static final String REGION =
            "com/axalotl/fabrolia/common/regions/Region";
    private static final String INLINE_HELPER = "runRootInlineIfHealthy";
    private static final String REGION_INLINE_HELPER =
            "runRegionRootInlineIfHealthy";


    @Test
    void genericGateShapesTakeTheCausalFastPathBeforePoolAdmission()
            throws Exception {
        ClassNode scheduler = readClass(SCHEDULER);
        MethodNode voidGate = method(scheduler, "runSuccessBodyIfHealthy",
                "(Ljava/lang/Runnable;)V");
        assertEquals(0, callCount(voidGate, PLAYER_TICKS, "exactActorPhysicalOwnerOrNull"),
                "the removed exact player actor must not return to the body gate");
        assertCallBefore(voidGate, WORKER_POOL, "currentThreadCausalOwnerOrNull",
                SCHEDULER, "beginSuccessBodyIfHealthy");

        MethodNode booleanGate = method(scheduler, "callSuccessBooleanIfHealthy",
                "(Ljava/util/function/BooleanSupplier;)Z");
        assertEquals(0, callCount(booleanGate, PLAYER_TICKS, "exactActorPhysicalOwnerOrNull"),
                "the removed exact player actor must not return to the body gate");
        assertCallBefore(booleanGate, WORKER_POOL, "currentThreadCausalOwnerOrNull",
                SCHEDULER, "beginSuccessBodyIfHealthy");

        MethodNode commitGate = method(scheduler, "commitSuccessIfHealthy",
                "(Ljava/lang/Runnable;)V");
        assertEquals(1, callCount(commitGate, WORKER_POOL, "currentThreadCausalOwnerOrNull"),
                "a pinned causal commit must bypass both lifecycle monitors");
        assertCallBefore(commitGate, WORKER_POOL, "currentThreadCausalOwnerOrNull",
                SCHEDULER, "failureGateLocked");
    }

    private static void assertInlineCalls(ClassNode owner, String name, String desc,
                                          int expected) {
        MethodNode method = method(owner, name, desc);
        assertEquals(expected, callCount(method, SCHEDULER, INLINE_HELPER),
                name + desc + " lost an inline root admission");
        assertEquals(0, callCount(method, "java/lang/Runnable", "run"),
                name + desc + " contains a check-then-raw-body W race");
    }

    private static void assertRegionInlineCall(
            ClassNode owner, String name, String desc) {
        MethodNode method = method(owner, name, desc);
        assertEquals(1, callCount(method, SCHEDULER, REGION_INLINE_HELPER),
                name + desc + " lost its domain-rebase body receipt");
    }

    private static void assertCallBefore(MethodNode method,
                                         String firstOwner, String firstName,
                                         String secondOwner, String secondName) {
        int first = callIndex(method, firstOwner, firstName);
        int second = callIndex(method, secondOwner, secondName);
        assertTrue(first >= 0, method.name + " lost " + firstName);
        assertTrue(second >= 0, method.name + " lost " + secondName);
        assertTrue(first < second,
                method.name + " must keep its call order");
    }
}

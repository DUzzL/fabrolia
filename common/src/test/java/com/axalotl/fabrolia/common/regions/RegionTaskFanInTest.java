package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.uniqueMethod;

class RegionTaskFanInTest {
    private static final String FAN_IN =
            "com/axalotl/fabrolia/common/regions/RegionTaskFanIn";
    private static final String EXTERNAL_TASK =
            "com/axalotl/fabrolia/common/regions/RegionWorkerPool$ExternalTask";
    private static final String EXTERNAL_PERMIT =
            "com/axalotl/fabrolia/common/regions/RegionWorkerPool$ExternalPermit";
    private static final String CANCELLABLE_ENTRY =
            FAN_IN + "$CancellableQueueEntry";
    private Field activeField;
    private Field orphanFatalField;
    private boolean previousActive;
    private Object previousOrphanFatal;

    @BeforeEach
    void isolateStandaloneFanInModel() throws Exception {
        activeField = RegionScheduler.class.getDeclaredField("active");
        orphanFatalField = RegionScheduler.class.getDeclaredField("orphanFatalFailure");
        activeField.setAccessible(true);
        orphanFatalField.setAccessible(true);
        previousActive = activeField.getBoolean(null);
        previousOrphanFatal = orphanFatalField.get(null);
        activeField.setBoolean(null, false);
        orphanFatalField.set(null, null);
    }

    @AfterEach
    void restoreSchedulerState() throws Exception {
        orphanFatalField.set(null, previousOrphanFatal);
        activeField.setBoolean(null, previousActive);
    }

    @Test
    void healthyRegisteredTaskPublishesOneTerminalAndUnblocksItsCoordinator() {
        RegionTaskFanIn fanIn = new RegionTaskFanIn();
        AtomicInteger bodies = new AtomicInteger();
        RegionTaskFanIn.RegisteredTask task = fanIn.register(bodies::incrementAndGet);

        task.run();
        fanIn.awaitAndRethrow();
        task.run();

        assertEquals(1, bodies.get(), "a terminal helper body must never run twice");
        assertThrows(IllegalStateException.class,
                fanIn::awaitAndRethrow,
                "duplicate delivery must remain a fan-in invariant failure");
    }

    @Test
    void fatalSignalInsideReturningHelperCannotPublishAHealthyBatch() {
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            var batch = new RegionTaskFanIn();
            var primary = new IllegalStateException("generation failed while helper was running");
            var helper = batch.register(() -> RegionScheduler.publishFatalFailure(primary));
            AtomicInteger entries = new AtomicInteger();
            var sibling = batch.register(entries::incrementAndGet);

            helper.run();
            sibling.run();
            assertSame(primary, assertThrows(IllegalStateException.class, batch::awaitAndRethrow));
            assertEquals(0, entries.get());
        });
    }

    @Test
    void productionPoolWrapperCancelsNestedFanInBeforeClosingItsPermit() throws Exception {
        ClassNode wrapper = readClass(EXTERNAL_TASK);
        assertTrue(wrapper.interfaces.contains(CANCELLABLE_ENTRY),
                "pool wrapper must expose cancellation without entering run()");
        MethodNode cancel = uniqueMethod(wrapper, "cancelQueuedBeforeStart");
        int nested = callIndex(cancel, CANCELLABLE_ENTRY, "cancelQueuedBeforeStart");
        int permit = callIndex(cancel, EXTERNAL_PERMIT, "cancelBeforeRun");
        assertTrue(nested >= 0 && permit > nested,
                "queued cancellation must close nested fan-in then the pool permit");
    }
}

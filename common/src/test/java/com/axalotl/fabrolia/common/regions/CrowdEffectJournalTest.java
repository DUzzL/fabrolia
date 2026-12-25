package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrowdEffectJournalTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aSendFromDeliveryStaysAheadOfExternalEffectAndLaterOutput() throws Exception {
        var bodyEntity = TestUnsafe.allocate(Villager.class);
        TestUnsafe.setUnchecked(Entity.class, bodyEntity, "position", Vec3.ZERO);
        var receipt = new FutureTask<>(() -> {
            var worker = (RegionWorkerThread) Thread.currentThread();
            var delivered = new ArrayList<String>();
            new CrowdPhase().run(new Entity[] {bodyEntity}, 0, 1, (body, action) -> {
                var previous = worker.crowdBody;
                worker.crowdBody = body;
                try {
                    action.run();
                } finally {
                    worker.crowdBody = previous;
                }
            }, body -> {
                Runnable downstreamSend = () -> delivered.add("causal send");
                assertTrue(CrowdPhase.journal(() -> {
                    delivered.add("captured send");
                    if (!CrowdPhase.journal(downstreamSend)) downstreamSend.run();
                }));
                CrowdPhase.runOnCoordinator(() -> {
                    CrowdPhase.flushBeforeExternalEffect();
                    delivered.add("external effect");
                });
                assertTrue(CrowdPhase.journal(() -> delivered.add("later send")));
                assertEquals(List.of("captured send", "causal send", "external effect"), delivered);
            }, (window, generation, count) -> window.drainAsCoordinator());
            return delivered;
        });
        var worker = new RegionWorkerThread(receipt, "crowd-journal-test");
        worker.setDaemon(true);
        worker.start();
        try {
            assertEquals(List.of("captured send", "causal send", "external effect", "later send"), receipt.get(5, TimeUnit.SECONDS));
        } finally {
            receipt.cancel(true);
        }
    }
}

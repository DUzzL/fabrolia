package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pins lifecycle cuts to fixed receipt/state writes, never future callbacks. */
final class RegionizedSuccessReceiptWiringTest {

    @Test
    void dispatchPreparesVariableStateBeforeAcceptingOneFixedReceipt() throws Exception {
        String all = source();
        String dispatch = section(all,
                "CompletableFuture<Void> dispatchEntityPhase(",
                "/**\n     * Gated group processing");
        int prepare = dispatch.indexOf("RegionScheduler.runSuccessBodyIfHealthy");
        int prepareCall = dispatch.indexOf("prepareEntityDispatchPlan(", prepare);
        int publicationAdmission = dispatch.indexOf(
                "RegionScheduler.runSuccessBodyIfHealthy", prepareCall);
        int publicationStore = dispatch.indexOf(
                "d.entityDispatchPublication = publication", publicationAdmission);
        int epochAdmission = dispatch.indexOf(
                "RegionScheduler.runSuccessBodyIfHealthy", publicationStore);
        int epochLoop = dispatch.indexOf(
                "active.get(i).region.groupedEpoch = epoch", epochAdmission);
        int cut = dispatch.indexOf(
                "RegionScheduler.commitSuccessIfHealthy(publication::accept)", epochLoop);
        int returnLine = dispatch.indexOf("return result;", cut);
        assertTrue(prepare >= 0 && prepareCall > prepare
                        && publicationAdmission > prepareCall
                        && publicationStore > publicationAdmission
                        && epochAdmission > publicationStore && epochLoop > epochAdmission
                        && cut > epochLoop && returnLine > cut,
                "plan, publication ownership and epoch state "
                        + "must retain their separate W-vs-entry cuts");
        String cutTail = dispatch.substring(cut, returnLine);
        assertFalse(cutTail.contains("System.nanoTime()"));
        assertFalse(cutTail.contains("ColorGate."));
        assertFalse(cutTail.contains(".complete("));
    }

    @Test
    void everyEntityDispatchUsesAnExactRegionCreationCut() throws Exception {
        String server = source();
        String drive = section(server,
                "public CompletableFuture<Void> dispatchPreEntityWork(",
                "/**\n     * A2 core:");
        assertEquals(3, occurrences(
                drive, "snapshotAtEntityDispatchCut(globalDomain)"),
                "sprint, async-global and sync-global dispatches each need one map cut");

        String dispatch = section(server,
                "CompletableFuture<Void> dispatchEntityPhase(",
                "/**\n     * Gated group processing");
        assertTrue(dispatch.contains(
                        "d.entityDispatchCutEpoch != d.epoch"),
                "dispatch must fail closed when a caller omits its membership cut");
    }

    @Test
    void driveHeadSubsystemsAndPerOwnerMutationsHaveFreshSuccessCuts() throws Exception {
        String all = source();
        String drive = section(all,
                "public CompletableFuture<Void> dispatchPreEntityWork(",
                "/**\n     * A2 core:");

        int arrivalsCut = drive.indexOf("RegionScheduler.commitSuccessIfHealthy(() -> {});");
        int arrivals = drive.indexOf("CrossDimArrivals.publishGlobal(this)", arrivalsCut);
        assertTrue(arrivalsCut >= 0 && arrivals > arrivalsCut,
                "a success cut must win before global arrivals are published");
        assertFalse(drive.contains("playerTickV2Batch"),
                "the removed exact-player level batch must not return");

        for (String admittedCall : java.util.List.of(
                "() -> TpsHud.tick(level.getServer(), level)",
                "TemporalControl::tickAcks",
                "CrossDimLinks::mainTick",
                "ChunkDelivery::stressTick",
                "ChunkDelivery::liveness",
                "() -> IslandBlockEntityTicks.preUnitMaintenance(level, this)")) {
            int call = drive.indexOf(admittedCall);
            int gate = drive.lastIndexOf(
                    "RegionScheduler.runSuccessBodyIfHealthy", call);
            assertTrue(call >= 0 && gate >= 0 && call - gate < 180,
                    admittedCall + " lost its dedicated successor admission");
        }

        int dueGate = drive.indexOf("RegionScheduler.runSuccessBodyIfHealthy",
                drive.indexOf("AtomicReference<ArrayList<IslandRegistry.PIsland>> dueRef"));
        int dueSnapshot = drive.indexOf(
                "new ArrayList<>(islandRegistry.islands())", dueGate);
        int dueFreeze = drive.indexOf("p.driveSortCost = p.costNanos", dueSnapshot);
        int dueSort = drive.indexOf("prepared.sort", dueFreeze);
        int duePublish = drive.indexOf("dueRef.set(prepared)", dueSort);
        assertTrue(dueGate >= 0 && dueSnapshot > dueGate && dueFreeze > dueSnapshot
                        && dueSort > dueFreeze && duePublish > dueSort,
                "pacer snapshot/key freeze/sort must be one admitted preparation body");

        int ensure = drive.indexOf("TemporalControl.ensurePaced(this, p)");
        int perIslandGate = drive.lastIndexOf(
                "RegionScheduler.runSuccessBodyIfHealthy", ensure);
        int perIslandLoop = drive.lastIndexOf("for (int i = 0, n = due.size()", ensure);
        assertTrue(perIslandLoop >= 0 && perIslandGate > perIslandLoop
                        && ensure > perIslandGate,
                "each ordinary island drive must win a fresh body permit");

        int adoption = drive.indexOf("if (r.domain != null && r.domain.owner != null");
        int adoptionGate = drive.lastIndexOf(
                "RegionScheduler.runSuccessBodyIfHealthy", adoption);
        int migration = drive.indexOf("assignDomain(r, globalDomain)", adoption);
        int membership = drive.indexOf("globals.add(r)", migration);
        assertTrue(adoptionGate >= 0 && adoption > adoptionGate
                        && migration > adoption && membership > migration,
                "each stale-domain adoption must preserve check -> migration -> membership "
                        + "inside one admitted body");
    }

    @Test
    void groupFutureNormalTerminalIsAnOutsideMonitorSuccessBody() throws Exception {
        String all = source();
        String group = section(all, "private void processGroup(",
                "private Runnable cancellableGroupRoot(");
        int terminalTail = group.indexOf("The group-local body may have returned normally");
        int normalBranch = group.indexOf("if (deferred == null)", terminalTail);
        int admission = group.indexOf(
                "RegionScheduler.runSuccessBodyIfHealthy", normalBranch);
        int complete = group.indexOf("cf.complete(null)", admission);
        assertTrue(terminalTail >= 0 && normalBranch > terminalTail
                && admission > normalBranch && complete > admission);
        assertFalse(group.substring(normalBranch, complete)
                .contains("commitSuccessIfHealthy"),
                "CompletableFuture completion may not execute while lifecycleLock is held");
    }

    private static String source() throws Exception {
        return Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/regions/RegionizedServer.java"));
    }

    private static int occurrences(String source, String needle) {
        int count = 0;
        int from = 0;
        while ((from = source.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    private static String section(String source, String start, String end) {
        int from = source.indexOf(start);
        int to = source.indexOf(end, from + start.length());
        assertTrue(from >= 0 && to > from,
                () -> "source section not found: " + start + " .. " + end);
        return source.substring(from, to);
    }
}

package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCountByName;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndexAfter;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndexByNameAfter;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.calls;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.covers;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.field;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldIndexAfter;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.firstNestedAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.instructionIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.invokedynamicTargetCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.nextReal;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.opcodeCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.opcodeIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.opcodeIndexAfter;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.previousReal;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.previousRealOpcode;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.referenceCompareIndexAfter;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.typeCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.typeIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.uniqueMethod;
import static com.axalotl.fabrolia.common.testsupport.TestSources.commonRegionsSource;
import static com.axalotl.fabrolia.common.testsupport.TestSources.occurrences;
import static com.axalotl.fabrolia.common.testsupport.TestSources.section;

/** Compiled-bytecode pins for Main-membership/island-publication entity tracking. */
class IslandEntityTrackingWiringTest {

    private static final String TRACKING =
            "com/axalotl/fabrolia/common/regions/IslandEntityTracking";
    private static final String TRACKER_ACCESS =
            "com/axalotl/fabrolia/common/regions/IslandTrackedEntityAccess";
    private static final String SERVER_ENTITY = "net/minecraft/server/level/ServerEntity";
    private static final String SERVER_ENTITY_TRACKER =
            "com/axalotl/fabrolia/common/regions/ServerEntityTrackerAccess";
    private static final String SERVER_ENTITY_MIXIN =
            "com/axalotl/fabrolia/common/mixin/server/ServerEntityIslandTrackingMixin";
    private static final String TRACKED_ENTITY_MIXIN =
            "com/axalotl/fabrolia/common/mixin/server/ChunkMapTrackedEntityMixin";
    private static final String PENDING_PAIRING =
            "com/axalotl/fabrolia/common/regions/IslandPendingPairing";
    private static final String PAIRING_INTENT = PENDING_PAIRING + "$Intent";
    /** One thread's publication and commit markers: a region worker's field, a ThreadLocal elsewhere. */
    private static final String SCOPE = TRACKING + "$TrackingScope";
    /** Identity-keyed, insertion-ordered: O(1) per-viewer coalescing with FIFO commit. */
    private static final String PENDING_QUEUE =
            "com/axalotl/fabrolia/common/regions/IslandPairingQueue";
    private static final String P_ISLAND =
            "com/axalotl/fabrolia/common/regions/IslandRegistry$PIsland";
    private static final String REGIONIZED_SERVER =
            "com/axalotl/fabrolia/common/regions/RegionizedServer";
    private static final String REGION_SCHEDULER =
            "com/axalotl/fabrolia/common/regions/RegionScheduler";
    private static final String A5 =
            "com/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks";

    @Test
    void registeredServerEntityWrapperSerializesDeferOrOriginalOnExactTracker()
            throws Exception {
        try (InputStream input = getClass().getClassLoader()
                .getResourceAsStream("fabrolia.common.mixins.json")) {
            assertNotNull(input, "compiled common mixin config");
            String json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(1, occurrences(json, "server.ServerEntityIslandTrackingMixin"),
                    "the ServerEntity publication seam must be registered exactly once");
        }

        ClassNode mixin = readClass(SERVER_ENTITY_MIXIN);
        assertTrue(mixinTargets(mixin, SERVER_ENTITY),
                "the deferral belongs on ServerEntity.sendChanges itself");

        MethodNode wrapper = method(mixin,
                "fabrolia$routeAutonomousEntityPublication",
                "(Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)V");
        AnnotationNode wrap = annotation(wrapper,
                "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
        assertNotNull(wrap, "sendChanges must use an exact required WrapMethod seam");
        assertTrue(annotationValueContains(wrap, "method", "sendChanges"));

        int monitorEnter = opcodeIndex(wrapper, Opcodes.MONITORENTER);
        assertTrue(monitorEnter >= 0, "publication venue selection needs the tracker monitor");
        assertTrue(monitorVariable(wrapper, boundTrackerVariable(wrapper)) >= 0,
                "the monitor must be the exact TrackedEntity");

        int route = callIndex(wrapper, TRACKING, "route",
                "(Ljava/lang/Object;Lnet/minecraft/world/entity/Entity;)L"
                        + TRACKING + "$Route;");
        int beginMain = callIndexAfter(wrapper, TRACKING, "beginMainPublication",
                "(Ljava/lang/Object;Lnet/minecraft/world/entity/Entity;)Z", route);
        int deferDuplicate = callIndexAfter(wrapper, TRACKING,
                "deferDuplicateMainPublication", "(Ljava/lang/Object;)V", beginMain);
        int original = callIndex(wrapper,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;");
        int markPublished = callIndexAfter(wrapper, TRACKER_ACCESS,
                "fabrolia$markIslandTrackingPublished", "()V", original);
        int commitPairings = callIndex(wrapper, TRACKING,
                "commitPendingPairingsAfterMain", "(Ljava/lang/Object;)V");
        int finishMain = callIndexAfter(wrapper, TRACKING,
                "finishMainPublication", "(Ljava/lang/Object;)V", commitPairings);
        assertTrue(route > monitorEnter && beginMain > route
                        && deferDuplicate > beginMain && original > deferDuplicate
                        && hasBranchBetween(wrapper, beginMain, original)
                        && markPublished > original
                        && commitPairings > markPublished && finishMain > commitPairings,
                "Route.MAIN must acquire its per-tick stamp or defer; only an actual original "
                        + "send increments generation, commits membership, and maintains cadence");
        assertEquals(1, callCount(wrapper, TRACKING, "route"));
        assertEquals(1, callCount(wrapper,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation", "call"));
        assertTrue(opcodeCount(wrapper, Opcodes.MONITOREXIT) >= 2
                        && !wrapper.tryCatchBlocks.isEmpty(),
                "the exact tracker monitor must release on normal and exceptional exits");

        for (String fieldName : List.of("entity", "synchronizer")) {
            FieldNode field = field(mixin, fieldName);
            assertNotNull(annotation(field, "Lorg/spongepowered/asm/mixin/Shadow;"));
            assertNotNull(annotation(field, "Lorg/spongepowered/asm/mixin/Final;"));
        }
    }

    @Test
    void aWrappedSynchronizerDoesNotHideTheTracker() throws Exception {
        // Polymer wraps the synchronizer of every tracker. The tracker therefore binds
        // itself, at the end of its constructor and nowhere else.
        List<String> binders = new ArrayList<>();
        for (ClassNode type : commonMainClasses()) {
            for (MethodNode m : type.methods) {
                if (callCount(m, SERVER_ENTITY_TRACKER, "fabrolia$bindTracker") != 0) {
                    binders.add(type.name + "." + m.name);
                }
            }
        }
        assertEquals(List.of(TRACKED_ENTITY_MIXIN + ".fabrolia$initializeIslandTrackingState"), binders);
        MethodNode initialise = uniqueMethod(readClass(TRACKED_ENTITY_MIXIN),
                "fabrolia$initializeIslandTrackingState");
        assertTrue(callIndex(initialise, SERVER_ENTITY_TRACKER, "fabrolia$bindTracker")
                        < callIndex(initialise, TRACKING, "registerPlayerTracker"),
                "a registered player tracker may publish at once");

        // The bound tracker first, vanilla's synchronizer only without one.
        ClassNode mixin = readClass(SERVER_ENTITY_MIXIN);
        assertTrue(mixin.interfaces.contains(SERVER_ENTITY_TRACKER));
        MethodNode read = uniqueMethod(mixin, "fabrolia$tracker");
        assertEquals(1, fieldCount(read, Opcodes.GETFIELD, SERVER_ENTITY_MIXIN, "fabrolia$boundTracker"));
        assertEquals(1, fieldCount(read, Opcodes.GETFIELD, SERVER_ENTITY_MIXIN, "synchronizer"));
        assertTrue(fieldIndex(read, Opcodes.GETFIELD, SERVER_ENTITY_MIXIN, "fabrolia$boundTracker")
                < fieldIndex(read, Opcodes.GETFIELD, SERVER_ENTITY_MIXIN, "synchronizer"));
        for (MethodNode m : mixin.methods) {
            if (m != read) assertEquals(0, fieldCount(m, Opcodes.GETFIELD, SERVER_ENTITY_MIXIN, "synchronizer"),
                    m.name + " asks for the tracker, not for the synchronizer");
        }
    }

    @Test
    void trackerDuckPublishesThroughServerEntityUnderThePairingMonitor()
            throws Exception {
        ClassNode tracker = readClass(TRACKED_ENTITY_MIXIN);
        assertTrue(mixinTargets(tracker, "net/minecraft/server/level/ChunkMap$TrackedEntity"));
        assertTrue(tracker.interfaces.contains(TRACKER_ACCESS),
                "the exact pairing object must also be the persistent island tracker key");

        MethodNode entity = method(tracker, "fabrolia$trackedEntity",
                "()Lnet/minecraft/world/entity/Entity;");
        assertEquals(1, fieldCount(entity, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "entity"));

        MethodNode state = method(tracker, "fabrolia$islandTrackingState", "()I");
        MethodNode viewers = method(tracker, "fabrolia$hasIslandTrackingViewers", "()Z");
        MethodNode pending = method(tracker, "fabrolia$hasPendingIslandPairings", "()Z");
        MethodNode queueBulk = method(tracker, "fabrolia$queueIslandBulkPairingRefresh",
                "()Z");
        MethodNode queue = method(tracker, "fabrolia$queueIslandPairing",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        MethodNode queueRemoval = method(tracker, "fabrolia$queueIslandRemoval",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        MethodNode cancel = method(tracker, "fabrolia$cancelIslandPairing",
                "(Lnet/minecraft/server/level/ServerPlayer;)V");
        MethodNode commit = method(tracker, "fabrolia$commitIslandPairings", "()V");
        MethodNode owner = method(tracker, "fabrolia$islandTrackingOwner",
                "()L" + P_ISLAND + ";");
        MethodNode setOwner = method(tracker, "fabrolia$setIslandTrackingOwner",
                "(L" + P_ISLAND + ";)V");
        MethodNode deactivate = method(tracker, "fabrolia$deactivateIslandTracking", "()V");
        MethodNode tryMain = method(tracker, "fabrolia$tryScheduleMainTracking", "()J");
        MethodNode finishMain = method(tracker, "fabrolia$finishMainTrackingSchedule", "(J)V");
        MethodNode beginMain = method(tracker,
                "fabrolia$tryBeginMainTrackingPublication", "(I)Z");
        MethodNode generation = method(tracker,
                "fabrolia$islandTrackingPublicationGeneration", "()J");
        MethodNode markPublished = method(tracker,
                "fabrolia$markIslandTrackingPublished", "()V");
        MethodNode publish = method(tracker, "fabrolia$sendIslandChanges", "()Z");
        for (MethodNode guarded : List.of(state, viewers, pending, queueBulk, queue, queueRemoval,
                cancel, commit, owner, setOwner, deactivate, tryMain,
                finishMain, beginMain, generation, markPublished, publish)) {
            assertTrue((guarded.access & Opcodes.ACC_SYNCHRONIZED) != 0,
                    guarded.name + " must share the tracker intrinsic monitor");
        }
        assertEquals(1, fieldCount(viewers, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "seenBy"));
        assertEquals(1, callCount(viewers, "java/util/Set", "isEmpty"));
        assertEquals(1, fieldCount(owner, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingOwner"));
        assertEquals(1, fieldCount(setOwner, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingOwner"));
        int generationBefore = fieldIndex(publish, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingPublicationGeneration");
        int exactSend = callIndex(publish, SERVER_ENTITY, "sendChanges", "()V");
        int generationAfter = fieldIndexAfter(publish, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingPublicationGeneration", exactSend);
        assertTrue(generationBefore >= 0 && exactSend > generationBefore
                        && generationAfter > exactSend
                        && opcodeCount(publish, Opcodes.LCMP) == 1,
                "sendIslandChanges reports success only when the wrapped original increments "
                        + "the monotonic publication generation");
        assertEquals(1, callCount(publish, SERVER_ENTITY, "sendChanges"));
        assertEquals(1, fieldCount(publish, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "serverEntity"));
        assertEquals(1, fieldCount(publish, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingState"));

        FieldNode lastMainTick = field(tracker, "fabrolia$lastMainTrackingServerTick");
        FieldNode publicationGeneration = field(tracker,
                "fabrolia$islandTrackingPublicationGeneration");
        assertEquals("I", lastMainTick.desc);
        assertEquals("J", publicationGeneration.desc);
        MethodNode constructorHook = method(tracker,
                "fabrolia$initializeIslandTrackingState",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
        AnnotationNode constructorInject = annotation(constructorHook,
                "Lorg/spongepowered/asm/mixin/injection/Inject;");
        assertNotNull(constructorInject,
                "runtime state must come from a merged target-constructor hook");
        assertTrue(annotationValueContains(constructorInject, "method",
                "<init>(Lnet/minecraft/server/level/ChunkMap;"
                        + "Lnet/minecraft/world/entity/Entity;I"
                        + "Lnet/minecraft/world/entity/UpdateInterval;Z)V"));
        AnnotationNode constructorAt = firstNestedAnnotation(
                constructorInject, "at");
        assertEquals("RETURN", annotationValue(constructorAt, "value"),
                "the target must be fully initialized before Fabrolia state is installed");
        assertEquals(Integer.valueOf(1), annotationValue(constructorInject, "require"),
                "a missing runtime constructor seam must fail mixin application");

        int activeWrite = fieldIndex(constructorHook, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingState");
        int initialTickWrite = fieldIndex(constructorHook, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$lastMainTrackingServerTick");
        AbstractInsnNode initialTick = previousReal(realInstructionAt(
                constructorHook, initialTickWrite));
        int pendingAllocation = typeIndex(constructorHook, Opcodes.NEW, PENDING_QUEUE);
        int pendingConstructor = callIndexAfter(constructorHook,
                PENDING_QUEUE, "<init>", "(I)V", pendingAllocation);
        int pendingWrite = fieldIndex(constructorHook, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$pendingIslandPairings");
        int selfTrackerRegistration = callIndexAfter(constructorHook, TRACKING,
                "registerPlayerTracker", "(L" + TRACKER_ACCESS + ";)V", pendingWrite);
        AbstractInsnNode pendingCapacity = previousReal(realInstructionAt(
                constructorHook, pendingConstructor));
        assertTrue(activeWrite >= 0 && initialTickWrite > activeWrite
                        && pendingAllocation > initialTickWrite
                        && pendingConstructor > pendingAllocation
                        && pendingWrite > pendingConstructor
                        && selfTrackerRegistration > pendingWrite,
                "the exact target-constructor hook must install every non-default tracker value "
                        + "before registering the player's self publisher");
        assertTrue(initialTick instanceof LdcInsnNode constant
                        && Integer.valueOf(Integer.MIN_VALUE).equals(constant.cst),
                "server tick zero must remain a valid first publication generation");
        assertTrue(pendingCapacity != null && pendingCapacity.getOpcode() == Opcodes.ICONST_2,
                "the first login must see the initialized bounded pairing queue");
        MethodNode discardedMixinConstructor = method(tracker, "<init>", "()V");
        assertEquals(0, fieldCount(discardedMixinConstructor, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$pendingIslandPairings"),
                "tests must not rely on the mixin Java initializer discarded at transform time");
        assertEquals(0, fieldCount(discardedMixinConstructor, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$lastMainTrackingServerTick"));
        int beginRead = fieldIndex(beginMain, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$lastMainTrackingServerTick");
        int beginWrite = fieldIndex(beginMain, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$lastMainTrackingServerTick");
        assertTrue(beginRead >= 0 && beginWrite > beginRead
                        && hasBranchBetween(beginMain, beginRead, beginWrite),
                "the exact tracker accepts at most one persistent Main publication stamp per "
                        + "server tick");
        assertEquals(1, fieldCount(generation, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingPublicationGeneration"));
        assertEquals(1, fieldCount(markPublished, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingPublicationGeneration"));
        assertEquals(1, fieldCount(markPublished, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingPublicationGeneration"));

        FieldNode pendingField = field(tracker, "fabrolia$pendingIslandPairings");
        assertEquals("L" + PENDING_QUEUE + ";", pendingField.desc,
                "viewer removal must not scan a per-tracker list; identity keys survive respawn id reuse");
        assertEquals(0, pendingField.access & Opcodes.ACC_FINAL,
                "the exact constructor hook, not a discarded final initializer, owns assignment");
        assertNotNull(pendingField.signature);
        assertTrue(pendingField.signature.contains("L" + PENDING_PAIRING + ";"));
        assertEquals(1, fieldCount(pending, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$pendingIslandPairings"));
        assertEquals(1, fieldCount(pending, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$pendingBulkPairingRefresh"),
                "the one bulk token participates in pending-work lifecycle decisions");
        assertEquals(1, callCount(pending, PENDING_QUEUE, "isEmpty"));

        FieldNode bulkField = field(tracker, "fabrolia$pendingBulkPairingRefresh");
        assertEquals("Z", bulkField.desc,
                "the all-player VMP burst must collapse to one tracker-local bit");
        int bulkQueueState = fieldIndex(queueBulk, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingState");
        int bulkQueueWrite = fieldIndex(queueBulk, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$pendingBulkPairingRefresh");
        assertTrue(bulkQueueState >= 0 && bulkQueueWrite > bulkQueueState,
                "a live tracker publishes exactly one idempotent bulk-refresh obligation");
        assertEquals(0, typeCount(queueBulk, Opcodes.NEW, PENDING_PAIRING),
                "bulk staging must never expand all players into per-session records");

        int queuedEntity = fieldIndex(queue, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "entity");
        int queuedSelfReject = referenceCompareIndexAfter(queue, queuedEntity);
        int queuedIntent = callIndex(queue, PENDING_PAIRING, "present",
                "(Lnet/minecraft/server/level/ServerPlayer;)L" + PENDING_PAIRING + ";");
        assertTrue(queuedEntity >= 0 && queuedSelfReject > queuedEntity
                        && queuedIntent > queuedSelfReject,
                "the tracked ServerPlayer itself is never converted into pending seenBy "
                        + "membership; self publication is a persistent-clock concern");
        assertEquals(1, callCount(queue, PENDING_PAIRING, "matchesExactly"),
                "pending deduplication must include the exact listener session");

        assertEquals(1, callCount(queueRemoval, PENDING_QUEUE, "remove"),
                "desired-ABSENT first coalesces every obligation for the player identity");
        assertEquals(1, callCount(queueRemoval, "java/util/Set", "contains"));
        assertEquals(1, typeCount(queueRemoval, Opcodes.NEW, PENDING_PAIRING));
        assertEquals(1, callCount(queueRemoval, PENDING_QUEUE, "put"));
        assertEquals(1, fieldCount(queueRemoval, Opcodes.GETSTATIC, PAIRING_INTENT, "REMOVE"));

        int retiredClear = callIndex(commit, PENDING_QUEUE, "clear", "()V");
        int bulkCommit = callIndex(commit, TRACKING, "commitBulkPairingRefresh",
                "(L" + TRACKER_ACCESS + ";Ljava/lang/Runnable;)V");
        int bulkClearAfterSuccess = fieldIndexAfter(commit, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$pendingBulkPairingRefresh", bulkCommit);
        int entryAdmission = callIndexAfter(commit, REGION_SCHEDULER,
                "callSuccessBooleanIfHealthy", null, bulkClearAfterSuccess);
        List<MethodNode> entryBodies = tracker.methods.stream()
                .filter(method -> method.name.startsWith(
                        "lambda$fabrolia$commitIslandPairings$"))
                .filter(method -> callCount(method, PENDING_QUEUE,
                        "removeFirst") == 1)
                .toList();
        assertEquals(1, entryBodies.size(),
                "one admitted helper must own pending pairing detach and body");
        MethodNode entryBody = entryBodies.getFirst();
        int exactSession = callIndex(entryBody, PENDING_PAIRING,
                "matchesExactly", "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        int removalPlayer = callIndex(entryBody, PENDING_PAIRING,
                "matchesRemovalPlayer", "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        int removePending = callIndex(entryBody, PENDING_QUEUE, "removeFirst",
                "()Ljava/lang/Object;");
        int commitScope = callIndex(entryBody, TRACKING,
                "commitPairingInAdmittedBody",
                "(L" + TRACKER_ACCESS + ";L" + PENDING_PAIRING
                        + ";Ljava/lang/Runnable;)V");
        int pairingScope = callIndexAfter(entryBody, TRACKING,
                "commitPairingInAdmittedBody",
                "(L" + TRACKER_ACCESS + ";L" + PENDING_PAIRING
                        + ";Ljava/lang/Runnable;)V", exactSession);
        assertTrue(retiredClear >= 0 && bulkCommit > retiredClear
                        && bulkClearAfterSuccess > bulkCommit
                        && entryAdmission > bulkClearAfterSuccess
                        && removePending >= 0
                        && removalPlayer > removePending && commitScope > removalPlayer
                        && exactSession > commitScope && pairingScope > exactSession,
                "retired trackers clear all work; a live bulk bit clears only after successful "
                        + "transformed updatePlayers, then one admitted helper detaches each bounded "
                        + "intent, and commits its removal before its pairing, each behind its own check");
        assertEquals(2, fieldCount(commit, Opcodes.PUTFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$pendingBulkPairingRefresh"),
                "only retirement or a normally returned bulk commit may consume the bit");
        assertEquals(2, callCount(entryBody, TRACKING,
                        "commitPairingInAdmittedBody"),
                "desired-PRESENT and desired-ABSENT both use the admitted commit scope");
        assertEquals(0, callCount(entryBody, "java/util/Set", "contains"),
                "a failed pairing body must escape without rollback publication work");
        List<MethodNode> retryBodies = tracker.methods.stream()
                .filter(method -> method.name.startsWith(
                        "lambda$fabrolia$commitIslandPairings$"))
                .filter(method -> callCount(method, TRACKED_ENTITY_MIXIN,
                        "fabrolia$restagePairing") == 1)
                .toList();
        assertEquals(1, retryBodies.size(),
                "only a still-present REMOVE decline owns one admitted bounded retry");
        MethodNode restage = method(tracker, "fabrolia$restagePairing",
                "(L" + PENDING_PAIRING + ";)V");
        assertEquals(1, callCount(restage, PENDING_QUEUE, "putIfAbsent"),
                "a retry re-arms at the tail and fails stop on a second record for its identity");
        assertEquals(0, callCount(commit, TRACKED_ENTITY_MIXIN,
                "fabrolia$requeueAfterFailure"),
                "a failed transformed body must never schedule a successor retry");
        assertFalse(commit.tryCatchBlocks.stream().anyMatch(block ->
                        "java/lang/RuntimeException".equals(block.type)
                                || "java/lang/Error".equals(block.type)),
                "unchecked pairing failures must propagate directly out of the current ordinal");
        List<MethodNode> pairingBodies = tracker.methods.stream()
                .filter(method -> method.name.startsWith("lambda$fabrolia$commitIslandPairings$"))
                .filter(method -> callCount(method, TRACKED_ENTITY_MIXIN,
                        "updatePlayer") == 1)
                .toList();
        assertEquals(1, pairingBodies.size(),
                "the owner-tail commit must re-enter the exact transformed updatePlayer method");
        List<MethodNode> removalBodies = tracker.methods.stream()
                .filter(method -> method.name.startsWith("lambda$fabrolia$commitIslandPairings$"))
                .filter(method -> callCount(method, TRACKED_ENTITY_MIXIN,
                        "fabrolia$removeCapturedPairing") == 1)
                .toList();
        assertEquals(1, removalBodies.size(),
                "desired-ABSENT must commit through the captured-listener removal seam");
        List<MethodNode> bulkBodies = tracker.methods.stream()
                .filter(method -> method.name.startsWith("lambda$fabrolia$commitIslandPairings$"))
                .filter(method -> callCount(method, TRACKED_ENTITY_MIXIN,
                        "updatePlayers") == 1)
                .toList();
        assertEquals(1, bulkBodies.size(),
                "one bulk token re-enters the exact transformed updatePlayers method");
        int currentPlayers = callIndex(bulkBodies.getFirst(),
                "net/minecraft/server/level/ServerLevel", "players", "()Ljava/util/List;");
        int transformedBulk = callIndexAfter(bulkBodies.getFirst(), TRACKED_ENTITY_MIXIN,
                "updatePlayers", "(Ljava/util/List;)V", currentPlayers);
        assertTrue(currentPlayers >= 0 && transformedBulk > currentPlayers,
                "bulk commit expands the current level SnapshotList, never a captured stale list");

        MethodNode retryIntent = method(tracker, "fabrolia$mustRetry",
                "(L" + PENDING_PAIRING + ";)Z");
        assertEquals(1, callCount(retryIntent, "java/util/Set", "contains"),
                "successful ADD/REVALIDATE declines are terminal; only REMOVE retries while "
                        + "the captured listener remains");
        MethodNode capturedRemoval = method(tracker, "fabrolia$removeCapturedPairing",
                "(L" + PENDING_PAIRING + ";)V");
        assertEquals(1, callCount(capturedRemoval, TRACKED_ENTITY_MIXIN, "removePlayer"),
                "a still-current listener may re-enter the transformed vanilla/VMP removal");
        assertEquals(1, callCount(capturedRemoval, TRACKED_ENTITY_MIXIN,
                "fabrolia$removeCapturedPairingDirect"));
        assertTrue(referenceCompareCount(capturedRemoval) >= 1,
                "session replacement is selected by listener identity");
        MethodNode directRemoval = method(tracker, "fabrolia$removeCapturedPairingDirect",
                "(L" + PENDING_PAIRING + ";)V");
        int removeListener = callIndex(directRemoval, "java/util/Set", "remove",
                "(Ljava/lang/Object;)Z");
        int stopSeen = callIndexAfter(directRemoval,
                "net/minecraft/world/entity/Entity", "stopSeenByPlayer",
                "(Lnet/minecraft/server/level/ServerPlayer;)V", removeListener);
        int removePacket = typeIndex(directRemoval, Opcodes.NEW,
                "net/minecraft/network/protocol/game/ClientboundRemoveEntitiesPacket");
        int sendCaptured = callIndexByNameAfter(directRemoval, "send", removePacket);
        int dropCaptured = callIndexByNameAfter(directRemoval, "dropEntity", sendCaptured);
        assertTrue(removeListener >= 0 && stopSeen > removeListener
                        && removePacket > stopSeen && sendCaptured > removePacket
                        && dropCaptured > sendCaptured,
                "captured REMOVE preserves the exact transformed vanilla operation order");
        assertTrue(directRemoval.tryCatchBlocks.isEmpty(),
                "a failed callback must prevent later destroy/debug bodies from starting");

        MethodNode update = method(tracker, "updatePlayer",
                "(Lnet/minecraft/server/level/ServerPlayer;"
                        + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)V");
        MethodNode updatePlayers = method(tracker, "fabrolia$stageBulkUpdatePlayers",
                "(Ljava/util/List;"
                        + "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)V");
        MethodNode remove = uniqueMethod(tracker, "fabrolia$removePlayer");
        MethodNode teardown = uniqueMethod(tracker, "fabrolia$broadcastRemoved");
        assertTrue(opcodeIndex(update, Opcodes.MONITORENTER) >= 0,
                "the full updatePlayer decision and original body need the tracker monitor");
        assertTrue(opcodeIndex(remove, Opcodes.MONITORENTER) >= 0,
                "pending cancellation and vanilla removal need one tracker transaction");
        assertTrue(opcodeIndex(updatePlayers, Opcodes.MONITORENTER) >= 0,
                "the all-player stage/bypass decision needs the same tracker transaction");
        assertTrue((teardown.access & Opcodes.ACC_SYNCHRONIZED) != 0,
                "broadcast teardown must share the tracker intrinsic monitor");
        AnnotationNode updateWrap = annotation(update,
                "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
        AnnotationNode removeWrap = annotation(remove,
                "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
        AnnotationNode updatePlayersWrap = annotation(updatePlayers,
                "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;");
        assertNotNull(updateWrap);
        assertNotNull(removeWrap);
        assertNotNull(updatePlayersWrap);
        assertTrue(annotationValueContains(updateWrap, "method",
                "updatePlayer(Lnet/minecraft/server/level/ServerPlayer;)V"));
        assertTrue(annotationValueContains(removeWrap, "method",
                "removePlayer(Lnet/minecraft/server/level/ServerPlayer;)V"),
                "the global transformed wrappers must stage every VMP update/remove call site");
        assertTrue(annotationValueContains(updatePlayersWrap, "method",
                "updatePlayers(Ljava/util/List;)V"),
                "VMP all-player staging must pass one global transformed bulk wrapper");
        int bulkUpdateReentry = callIndex(update, TRACKING, "isBulkPairingCommit",
                "(L" + TRACKER_ACCESS + ";)Z");
        int commitReentry = callIndex(update, TRACKING, "isPairingCommit",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        int updateStateGate = fieldIndex(update, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingState");
        int selfViewerGate = referenceCompareIndexAfter(update, updateStateGate);
        int disconnectGate = callIndex(update,
                "net/minecraft/server/level/ServerPlayer", "hasDisconnected", "()Z");
        int listenerPlayerGate = fieldIndexAfter(update, Opcodes.GETFIELD, "net/minecraft/server/network/ServerGamePacketListenerImpl", "player", disconnectGate);
        int firstLevelGate = callIndexByNameAfter(update, "level", listenerPlayerGate);
        int secondLevelGate = callIndexByNameAfter(update, "level", firstLevelGate);
        int levelIdentityGate = referenceCompareIndexAfter(update, secondLevelGate);
        assertTrue(updateStateGate > opcodeIndex(update, Opcodes.MONITORENTER)
                        && selfViewerGate > updateStateGate
                        && disconnectGate > selfViewerGate
                        && listenerPlayerGate > disconnectGate
                        && firstLevelGate > listenerPlayerGate
                        && secondLevelGate > firstLevelGate
                        && levelIdentityGate > secondLevelGate
                        && bulkUpdateReentry > levelIdentityGate
                        && commitReentry > bulkUpdateReentry,
                "under the tracker monitor, RETIRED/self/removed/disconnected/rebound/level-stale "
                        + "viewers must fail closed before either staged or vanilla pairing");
        assertEquals(2, callCountByName(update, "isRemoved"));
        assertEquals(2, fieldCount(update, Opcodes.GETFIELD, "net/minecraft/server/level/ServerPlayer", "connection"));
        int stage = callIndex(update, TRACKING, "stagePairingIfOwned",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        int bulkPlayerOriginal = callIndexAfter(update,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;", bulkUpdateReentry);
        int pairingOriginal = callIndexAfter(update,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;", commitReentry);
        int updateOriginal = callIndexAfter(update,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;", stage);
        int register = callIndex(update, TRACKING, "registerFromPairing",
                "(L" + TRACKER_ACCESS + ";)V");
        int updateMonitorExit = opcodeIndexAfter(update, Opcodes.MONITOREXIT,
                updateOriginal);
        assertTrue(bulkUpdateReentry >= 0 && bulkPlayerOriginal > bulkUpdateReentry
                        && commitReentry > bulkPlayerOriginal && pairingOriginal > commitReentry
                        && stage > pairingOriginal
                        && updateOriginal > stage && hasBranchBetween(update, stage, updateOriginal)
                        && updateMonitorExit > updateOriginal && register > updateMonitorExit,
                "pairing commits/stages/falls through under one lock; a failed original has no "
                        + "rollback/retry body before propagating");
        assertEquals(3, callCount(update,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation", "call"));
        assertFalse(update.tryCatchBlocks.stream().anyMatch(block ->
                        "java/lang/RuntimeException".equals(block.type)
                                || "java/lang/Error".equals(block.type)),
                "unchecked original failures must not enter a compensating publication body");
        int bulkRemovalReentry = callIndex(remove, TRACKING, "isBulkPairingCommit",
                "(L" + TRACKER_ACCESS + ";)Z");
        int removalReentry = callIndex(remove, TRACKING, "isRemovalCommit",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        int stageRemoval = callIndex(remove, TRACKING, "stageRemovalIfOwned",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        int stagedUnregister = callIndex(remove, TRACKING, "unregisterIfIdle",
                "(L" + TRACKER_ACCESS + ";)V");
        int removeOriginal = callIndex(remove,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;");
        int unregister = callIndexAfter(remove, TRACKING, "unregisterIfIdle",
                "(L" + TRACKER_ACCESS + ";)V", removeOriginal);
        int removeMonitorExit = opcodeIndexAfter(remove, Opcodes.MONITOREXIT,
                unregister);
        assertTrue(bulkRemovalReentry >= 0 && removalReentry > bulkRemovalReentry
                        && stageRemoval > removalReentry
                        && stagedUnregister > stageRemoval && removeOriginal > stagedUnregister
                        && unregister > removeOriginal
                        && removeMonitorExit > unregister,
                "removePlayer stages or runs vanilla; unregister follows only a normally "
                        + "returned original under the same lock");
        assertFalse(remove.tryCatchBlocks.stream().anyMatch(block ->
                        "java/lang/RuntimeException".equals(block.type)
                                || "java/lang/Error".equals(block.type)),
                "a failed transformed removal must not start client/debug recovery work");
        assertEquals(0, callCount(remove, TRACKED_ENTITY_MIXIN,
                "fabrolia$cancelIslandPairing"),
                "a visible removal may not be collapsed into cancellation");

        int bulkStateGate = fieldIndex(updatePlayers, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingState");
        int bulkCommitReentry = callIndexAfter(updatePlayers, TRACKING,
                "isBulkPairingCommit", "(L" + TRACKER_ACCESS + ";)Z", bulkStateGate);
        int bulkOriginal = callIndexAfter(updatePlayers,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;", bulkCommitReentry);
        int bulkStage = callIndexAfter(updatePlayers, TRACKING,
                "stageBulkPairingRefreshIfOwned", "(L" + TRACKER_ACCESS + ";)Z",
                bulkOriginal);
        int bulkFallbackOriginal = callIndexAfter(updatePlayers,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;", bulkStage);
        assertTrue(bulkStateGate >= 0 && bulkCommitReentry > bulkStateGate
                        && bulkOriginal > bulkCommitReentry && bulkStage > bulkOriginal
                        && bulkFallbackOriginal > bulkStage,
                "bulk re-entry runs the exact original list once; ordinary VMP bursts stage one "
                        + "bit, while non-island fallback preserves vanilla immediately");
        MethodNode added = method(readClass("com/axalotl/fabrolia/common/mixin/server/ChunkMapMixin"),
                "fabrolia$pairNewEntity",
                "(Lnet/minecraft/world/entity/Entity;"
                        + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
        assertEquals(1, callCount(added, TRACKING, "pairAtOnce"),
                "the owner pairs a new entity before addEntity returns");
        assertEquals(2, callCount(updatePlayers,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation", "call"));

        int retire = callIndex(teardown, TRACKED_ENTITY_MIXIN,
                "fabrolia$deactivateIslandTracking", "()V");
        int detach = callIndex(teardown, TRACKING, "retire",
                "(L" + TRACKER_ACCESS + ";)V");
        int original = callIndex(teardown,
                "com/llamalad7/mixinextras/injector/wrapoperation/Operation",
                "call", "([Ljava/lang/Object;)Ljava/lang/Object;");
        assertTrue(retire >= 0 && detach > retire && original > detach,
                "this generation must retire and detach before remove packets/teardown");

        ClassNode access = readClass(TRACKER_ACCESS);
        assertTrackingConstant(access, "TRACKING_ACTIVE", 0);
        assertTrackingConstant(access, "TRACKING_RETIRED", 1);
        assertNotNull(method(access, "fabrolia$islandTrackingState", "()I"));
        assertNotNull(method(access, "fabrolia$hasIslandTrackingViewers", "()Z"));
        assertNotNull(method(access, "fabrolia$hasPendingIslandPairings", "()Z"));
        assertNotNull(method(access, "fabrolia$queueIslandBulkPairingRefresh", "()Z"));
        assertNotNull(method(access, "fabrolia$queueIslandPairing",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z"));
        assertNotNull(method(access, "fabrolia$queueIslandRemoval",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z"));
        assertNotNull(method(access, "fabrolia$cancelIslandPairing",
                "(Lnet/minecraft/server/level/ServerPlayer;)V"));
        assertNotNull(method(access, "fabrolia$commitIslandPairings", "()V"));
        assertNotNull(method(access, "fabrolia$islandTrackingOwner",
                "()L" + P_ISLAND + ";"));
        assertNotNull(method(access, "fabrolia$setIslandTrackingOwner",
                "(L" + P_ISLAND + ";)V"));
        assertNotNull(method(access, "fabrolia$deactivateIslandTracking", "()V"));
        assertNotNull(method(access, "fabrolia$tryScheduleMainTracking", "()J"));
        assertNotNull(method(access, "fabrolia$finishMainTrackingSchedule", "(J)V"));
        assertNotNull(method(access, "fabrolia$tryBeginMainTrackingPublication", "(I)Z"));
        assertNotNull(method(access,
                "fabrolia$islandTrackingPublicationGeneration", "()J"));
        assertNotNull(method(access, "fabrolia$markIslandTrackingPublished", "()V"));
        assertNotNull(method(access, "fabrolia$sendIslandChanges", "()Z"));
    }

    @Test
    void routeStateMachineUsesStablePlayerOwnershipAndViewerAwarePairing()
            throws Exception {
        ClassNode tracking = readClass(TRACKING);
        String routeType = "L" + TRACKING + "$Route;";
        MethodNode route = method(tracking, "route",
                "(Ljava/lang/Object;Lnet/minecraft/world/entity/Entity;)" + routeType);
        assertEquals(1, callCount(route, TRACKER_ACCESS,
                "fabrolia$islandTrackingState"));
        int state = callIndex(route, TRACKER_ACCESS,
                "fabrolia$islandTrackingState", "()I");
        int retiredDetach = callIndex(route, TRACKING, "detach",
                "(L" + TRACKER_ACCESS + ";)V");
        int retiredDrop = fieldIndexAfter(route, Opcodes.GETSTATIC, TRACKING + "$Route", "DROP", retiredDetach);
        assertTrue(state >= 0 && retiredDetach > state && retiredDrop > retiredDetach,
                "a stale retired generation must detach and DROP, never mutate ServerEntity again");
        int activeOwnerHandoff = callIndex(route, TRACKING,
                "handoffMainPublicationToActiveOwnerLocked",
                "(L" + TRACKER_ACCESS + ";Lnet/minecraft/world/entity/Entity;)Z");
        int activeOwnerDrop = fieldIndexAfter(route, Opcodes.GETSTATIC, TRACKING + "$Route", "DROP", activeOwnerHandoff);
        int runtimeRead = callIndex(route, TRACKING, "runtime",
                "(Lnet/minecraft/world/entity/Entity;)L" + REGIONIZED_SERVER + ";");
        int routingAdmission = callIndexAfter(route, REGIONIZED_SERVER,
                "enterTrackingTopologyRouting", "()V", runtimeRead);
        int topologyReceipt = callIndexAfter(route, REGIONIZED_SERVER,
                "trackingTopologyTransitionReceipt", null, activeOwnerDrop);
        int transitionDetach = callIndexAfter(route, TRACKING, "detach",
                "(L" + TRACKER_ACCESS + ";)V", topologyReceipt);
        int transitionSchedule = callIndexAfter(route, TRACKING,
                "scheduleMainPublication", "(L" + TRACKER_ACCESS + ";)V",
                transitionDetach);
        int runtimeDetach = callIndexAfter(route, TRACKING, "detach",
                "(L" + TRACKER_ACCESS + ";)V", transitionSchedule);
        assertTrue(runtimeRead > retiredDrop && routingAdmission > runtimeRead
                        && activeOwnerHandoff > routingAdmission
                        && activeOwnerDrop > activeOwnerHandoff
                        && topologyReceipt > activeOwnerDrop
                        && transitionDetach > topologyReceipt
                        && transitionSchedule > transitionDetach
                        && runtimeDetach > transitionSchedule,
                "tracker routing must enter the topology admission cut, preserve exact A5 "
                        + "handoff first, then divert a transition-time non-A5 call to one Main "
                        + "successor before runtime-OFF routing");
        assertEquals(0, callCount(route, TRACKING, "activeIslandPlayerOwner"),
                "route must not make a racy owner precheck separate from handoff validation");
        assertEquals(3, callCount(route, TRACKING, "mainRouteOrSchedule"),
                "hard-Main type, forced player, and ineligible non-player all "
                        + "share one claim-aware Main publication gate");
        assertTrue(fieldCount(route, Opcodes.GETSTATIC, TRACKING + "$Route", "MAIN") >= 3
                        && fieldCount(route, Opcodes.GETSTATIC, TRACKING + "$Route", "ISLAND") >= 2
                        && fieldCount(route, Opcodes.GETSTATIC, TRACKING + "$Route", "DROP") >= 3,
                "route must retain distinct physical-Main, island, and stale/no-viewer outcomes");
        assertEquals(1, fieldCount(route, Opcodes.GETFIELD, SCOPE, "publishing"),
                "recursive island publication must re-enter the original under one bypass");
        assertEquals(1, callCount(route, TRACKING, "scope"),
                "route reads the thread's markers through one scope lookup");
        assertEquals(0, callCount(route, "java/lang/ThreadLocal", "get"),
                "a region worker reads its markers from its own field, not a ThreadLocal per check");
        int pairingCommit = fieldIndexAfter(route, Opcodes.GETFIELD, SCOPE, "commitTracker", state);
        int commitIntent = callIndexAfter(route, PENDING_PAIRING, "intent",
                "()L" + PAIRING_INTENT + ";", pairingCommit);
        int removeIntent = fieldIndexAfter(route, Opcodes.GETSTATIC, PAIRING_INTENT, "REMOVE", commitIntent);
        int pairingDrop = fieldIndexAfter(route, Opcodes.GETSTATIC, TRACKING + "$Route", "DROP", removeIntent);
        assertTrue(pairingCommit > state && commitIntent > pairingCommit
                        && removeIntent > commitIntent && pairingDrop > removeIntent
                        && activeOwnerHandoff > pairingDrop,
                "ADD/REVALIDATE re-entry drops VMP's redundant refresh, while REMOVE is "
                        + "allowed to reach the transformed removal body");
        int bulkCommitMarker = fieldIndexAfter(route, Opcodes.GETFIELD, SCOPE, "bulkCommit", pairingDrop);
        int bulkCommitDrop = fieldIndexAfter(route, Opcodes.GETSTATIC, TRACKING + "$Route", "DROP", bulkCommitMarker);
        assertTrue(bulkCommitMarker > pairingDrop && bulkCommitDrop > bulkCommitMarker
                        && activeOwnerHandoff > bulkCommitDrop,
                "the exact bulk transformed re-entry drops its redundant nested sendChanges");

        int hardMainType = callIndexAfter(route, TRACKING, "requiresPersistentMainPublisher",
                "(Lnet/minecraft/world/entity/Entity;)Z", runtimeDetach);
        int hardMainOwner = callIndexAfter(route, REGIONIZED_SERVER,
                "islandOwnerOfChunk", "(J)L" + P_ISLAND + ";", hardMainType);
        int hardMainPending = callIndexAfter(route, TRACKER_ACCESS,
                "fabrolia$hasPendingIslandPairings", "()Z", hardMainOwner);
        int hardMainViewers = callIndexAfter(route, TRACKER_ACCESS,
                "fabrolia$hasIslandTrackingViewers", "()Z", hardMainPending);
        int hardMainEligible = callIndexAfter(route, TRACKING,
                "persistentMainClockEligible",
                "(Lnet/minecraft/world/entity/Entity;L" + REGIONIZED_SERVER + ";)Z",
                hardMainViewers);
        int hardMainAttach = callIndexAfter(route, TRACKING, "attach",
                "(L" + TRACKER_ACCESS + ";L" + P_ISLAND + ";)V", hardMainEligible);
        int hardMainRoute = callIndexAfter(route, TRACKING, "mainRouteOrSchedule",
                null, hardMainAttach);
        assertTrue(hardMainType > runtimeDetach && hardMainOwner > hardMainType
                        && hardMainPending > hardMainOwner
                        && hardMainViewers > hardMainPending
                        && hardMainEligible > hardMainViewers
                        && hardMainAttach > hardMainEligible
                        && hardMainRoute > hardMainAttach,
                "Wither/Dragon keep an island owner only as a persistent cadence token, then "
                        + "route every ServerEntity refresh through claimed physical Main");

        int deferPlayer = callIndex(route,
                "com/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks",
                "shouldDeferTrackingPublication", null);
        int firstAttach = callIndexAfter(route, TRACKING, "attach",
                "(L" + TRACKER_ACCESS + ";L" + P_ISLAND + ";)V", deferPlayer);
        assertTrue(deferPlayer >= 0 && firstAttach > deferPlayer,
                "every exact deferred player phase must retain the persistent self publisher");
        assertEquals(0, callCount(route, A5, "ownsTrackingPublication"),
                "tracker lifetime must not collapse to the transient READY phase");
        assertEquals(1, callCount(route, TRACKER_ACCESS,
                "fabrolia$hasIslandTrackingViewers"),
                "only hard-Main cadence admission is viewer-aware at the route seam");
        assertEquals(1, callCount(route, TRACKER_ACCESS,
                "fabrolia$hasPendingIslandPairings"),
                "only hard-Main cadence admission reads pending work at the route seam");
        assertEquals(1, callCount(route, TRACKING, "requiresPersistentMainPublisher"));
        assertEquals(1, callCount(route, TRACKING, "eligibleNonPlayer"),
                "ordinary non-player routing retains the full ticking-range fence");
        int portalRoot = callIndexAfter(route, TRACKING, "portalDeparturePending",
                "(Lnet/minecraft/world/entity/Entity;)Z", firstAttach);
        int portalEntity = callIndexAfter(route, TRACKING, "portalDeparturePending",
                "(Lnet/minecraft/world/entity/Entity;)Z", portalRoot);
        int portalCompatible = callIndexAfter(route, TRACKING,
                "islandCompatibleNonPlayer",
                "(Lnet/minecraft/world/entity/Entity;L" + P_ISLAND + ";)Z",
                portalEntity);
        int portalAttach = callIndexAfter(route, TRACKING, "attach",
                "(L" + TRACKER_ACCESS + ";L" + P_ISLAND + ";)V", portalCompatible);
        int portalDrop = fieldIndexAfter(route, Opcodes.GETSTATIC, TRACKING + "$Route", "DROP", portalAttach);
        assertTrue(portalRoot > firstAttach && portalEntity > portalRoot
                        && portalCompatible > portalEntity && portalAttach > portalCompatible
                        && portalDrop > portalAttach,
                "portal-pending island-compatible trackers stay attached to the source and DROP "
                        + "instead of escaping to a premature Main refresh");
        assertEquals(4, callCount(route, TRACKING, "attach"),
                "hard-Main cadence, player, portal-retained, and ordinary non-player routes "
                        + "each attach explicitly");

        MethodNode register = method(tracking, "registerFromPairing",
                "(L" + TRACKER_ACCESS + ";)V");
        assertEquals(2, callCount(register, TRACKER_ACCESS,
                "fabrolia$islandTrackingState"),
                "pairing registration revalidates the tracker generation after taking its "
                        + "monitor and topology admission");
        assertEquals(1, callCount(register, TRACKER_ACCESS,
                "fabrolia$hasIslandTrackingViewers"));
        assertEquals(1, callCount(register, TRACKER_ACCESS,
                "fabrolia$hasPendingIslandPairings"));
        assertEquals(2, callCount(register, TRACKING, "attach"),
                "player and non-player pure-vanilla pairing branches must seed the clock");
        assertEquals(1, callCount(register, TRACKING, "requiresPersistentMainPublisher"));
        assertEquals(1, callCount(register, A5, "shouldDeferTrackingPublication"),
                "a paired zero-view player retains its tracker throughout attached ownership");

        MethodNode unregister = method(tracking, "unregisterIfIdle",
                "(L" + TRACKER_ACCESS + ";)V");
        int unregisterMonitor = opcodeIndex(unregister, Opcodes.MONITORENTER);
        assertTrue(unregisterMonitor >= 0,
                "idle observation and detach must be one exact-tracker transaction");
        AbstractInsnNode unregisterEnter = realInstructionAt(unregister, unregisterMonitor);
        AbstractInsnNode unregisterStore = previousReal(unregisterEnter);
        AbstractInsnNode unregisterDup = previousReal(unregisterStore);
        AbstractInsnNode unregisterLoad = previousReal(unregisterDup);
        assertTrue(unregisterStore instanceof VarInsnNode store
                        && store.getOpcode() == Opcodes.ASTORE
                        && unregisterDup != null && unregisterDup.getOpcode() == Opcodes.DUP
                        && unregisterLoad instanceof VarInsnNode load
                        && load.getOpcode() == Opcodes.ALOAD && load.var == 0,
                "unregisterIfIdle must synchronize the exact tracker argument");
        assertEquals(1, callCount(unregister, TRACKER_ACCESS,
                "fabrolia$hasIslandTrackingViewers"));
        assertEquals(1, callCount(unregister, TRACKER_ACCESS,
                "fabrolia$hasPendingIslandPairings"));
        assertEquals(2, callCount(unregister, TRACKING, "detach"),
                "transition-time idle teardown and ordinary idle teardown each detach under the "
                        + "same tracker/topology admission");
        int deferredPlayer = callIndex(unregister,
                "com/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks",
                "shouldDeferTrackingPublication", null);
        int attachedPlayer = callIndexAfter(unregister, A5,
                "hasAttachedOwner", null, deferredPlayer);
        int retainedAttach = callIndexAfter(unregister, TRACKING, "attach",
                "(L" + TRACKER_ACCESS + ";L" + P_ISLAND + ";)V", attachedPlayer);
        int idleUnregister = callIndexAfter(unregister, TRACKING, "detach",
                "(L" + TRACKER_ACCESS + ";)V", retainedAttach);
        int unregisterExit = opcodeIndexAfter(unregister, Opcodes.MONITOREXIT,
                idleUnregister);
        assertTrue(deferredPlayer >= 0 && attachedPlayer > deferredPlayer
                        && retainedAttach > attachedPlayer
                        && idleUnregister > retainedAttach
                        && unregisterExit > idleUnregister,
                "a supported attached player keeps its self-recipient publisher in every owner "
                        + "phase; only an ownerless idle tracker detaches");

        ClassNode a5 = readClass(
                "com/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks");
        MethodNode ownsLocked = method(a5, "ownsTrackingPublicationLocked",
                "(L" + A5 + "$PlayerState;Lnet/minecraft/server/level/ServerPlayer;"
                        + "L" + P_ISLAND + ";)Z");
        assertEquals(1, fieldCount(ownsLocked, Opcodes.GETSTATIC, "com/axalotl/fabrolia/common/regions/IslandPlayerTurnSession$Phase", "ISLAND_READY"),
                "actual packet publication requires the stable ready phase");
        assertEquals(1, callCount(ownsLocked, "java/lang/Thread", "holdsLock"),
                "the stable player predicate must reject an unlocked state read");

        MethodNode runOwned = method(a5, "runTrackingPublicationIfOwned",
                "(Lnet/minecraft/server/level/ServerPlayer;L" + P_ISLAND
                        + ";Ljava/lang/Runnable;)Z");
        int stateMonitor = opcodeIndex(runOwned, Opcodes.MONITORENTER);
        int revalidate = callIndex(runOwned, A5,
                "ownsTrackingPublicationLocked", null);
        int publication = callIndex(runOwned, "java/lang/Runnable", "run", "()V");
        int stateRelease = opcodeIndexAfter(runOwned, Opcodes.MONITOREXIT, publication);
        assertTrue(stateMonitor >= 0 && revalidate > stateMonitor
                        && publication > revalidate && stateRelease > publication,
                "PlayerState ownership must stay locked across the ServerEntity state machine");
        MethodNode shouldDefer = method(a5, "shouldDeferTrackingPublication",
                "(Lnet/minecraft/server/level/ServerPlayer;L" + P_ISLAND + ";)Z");
        assertEquals(1, callCount(shouldDefer, A5,
                "isIslandListenerOwnedPhase"),
                "handoff/early/late phases must still suppress a concurrent Main publisher");

        MethodNode claimedMain = method(tracking, "mainRouteOrSchedule",
                "(L" + TRACKER_ACCESS + ";Lnet/minecraft/world/entity/Entity;L"
                        + REGIONIZED_SERVER + ";)L" + TRACKING + "$Route;");
        int physicalMain = callIndex(claimedMain, TRACKING, "physicalMain",
                "(Lnet/minecraft/world/entity/Entity;)Z");
        int owner = callIndexAfter(claimedMain, REGIONIZED_SERVER,
                "islandOwnerOfChunk", "(J)L" + P_ISLAND + ";", physicalMain);
        int allClaims = callIndexAfter(claimedMain, REGIONIZED_SERVER,
                "currentThreadHoldsAllClaims", "()Z", owner);
        int exactClaim = callIndexAfter(claimedMain,
                "com/axalotl/fabrolia/common/regions/IslandCommands",
                "mainHolds", "(L" + P_ISLAND + ";)Z", allClaims);
        int schedule = callIndexAfter(claimedMain, TRACKING,
                "scheduleMainPublication", "(L" + TRACKER_ACCESS + ";)V", exactClaim);
        int drop = fieldIndexAfter(claimedMain, Opcodes.GETSTATIC, TRACKING + "$Route", "DROP", schedule);
        assertTrue(physicalMain >= 0 && owner > physicalMain && allClaims > owner
                        && exactClaim > allClaims && schedule > exactClaim && drop > schedule,
                "an active async world may return MAIN only while physical Main owns all claims "
                        + "or the entity's exact owner; otherwise it schedules and drops");

        MethodNode beginPublication = method(tracking, "beginMainPublication",
                "(Ljava/lang/Object;Lnet/minecraft/world/entity/Entity;)Z");
        int beginPublishing = fieldIndexAfter(beginPublication, Opcodes.GETFIELD, SCOPE, "crossing", -1);
        int beginBypassBranch = opcodeIndexAfter(beginPublication,
                Opcodes.IF_ACMPNE, beginPublishing);
        int beginBypassReturn = opcodeIndexAfter(beginPublication,
                Opcodes.IRETURN, beginBypassBranch);
        int beginRuntime = callIndexAfter(beginPublication, TRACKING, "runtime",
                "(Lnet/minecraft/world/entity/Entity;)L" + REGIONIZED_SERVER + ";",
                beginBypassReturn);
        int persistentPublisher = callIndexAfter(beginPublication, TRACKING,
                "requiresPersistentMainPublisher",
                "(Lnet/minecraft/world/entity/Entity;)Z", beginRuntime);
        int serverTick = callIndexAfter(beginPublication,
                "net/minecraft/server/MinecraftServer", "getTickCount", "()I",
                persistentPublisher);
        int exactStamp = callIndexAfter(beginPublication, TRACKER_ACCESS,
                "fabrolia$tryBeginMainTrackingPublication", "(I)Z", serverTick);
        assertTrue(beginPublishing >= 0 && beginBypassBranch > beginPublishing
                        && beginBypassReturn > beginBypassBranch
                        && beginRuntime > beginBypassReturn
                        && persistentPublisher > beginRuntime
                        && serverTick > persistentPublisher && exactStamp > serverTick,
                "an authenticated recursive island publication bypasses hard-Main stamping; only "
                        + "a real persistent Main publisher stamps the exact current server tick");

        MethodNode deferDuplicate = method(tracking, "deferDuplicateMainPublication",
                "(Ljava/lang/Object;)V");
        assertEquals(0, callCount(deferDuplicate, TRACKING,
                "scheduleMainPublication"),
                "a same-tick duplicate is terminal and must not replay the caller later");
        assertEquals(0, typeCount(deferDuplicate, Opcodes.NEW,
                "net/minecraft/server/TickTask"));
    }

    /**
     * Vanilla's setCamera moves the player, which pairs it with the entity, and only then sends
     * the camera packet. A client ignores that packet for an entity it does not know.
     */
    @Test
    void cameraTargetIsPairedBeforeTheCameraPacket() throws Exception {
        MethodNode vanilla = method(readClass("net/minecraft/server/level/ServerPlayer"), "setCamera",
                "(Lnet/minecraft/world/entity/Entity;)V");
        int move = callIndex(vanilla, "net/minecraft/server/level/ServerChunkCache", "move",
                "(Lnet/minecraft/server/level/ServerPlayer;)V");
        int send = callIndex(vanilla, "net/minecraft/server/network/ServerGamePacketListenerImpl", "send",
                "(Lnet/minecraft/network/protocol/Packet;)V");
        assertTrue(move >= 0 && send > move);
        MethodNode hook = method(readClass("com/axalotl/fabrolia/common/mixin/server/ServerPlayerMixin"),
                "fabrolia$pairCameraBeforeItsPacket",
                "(Lnet/minecraft/world/entity/Entity;"
                        + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
        AnnotationNode at = firstNestedAnnotation(
                annotation(hook, "Lorg/spongepowered/asm/mixin/injection/Inject;"), "at");
        assertEquals("INVOKE", annotationValue(at, "value"));
        assertEquals("Lnet/minecraft/server/network/ServerGamePacketListenerImpl;"
                + "send(Lnet/minecraft/network/protocol/Packet;)V", annotationValue(at, "target"));
        assertEquals(1, callCount(hook, TRACKING, "pairAtOnce"));
    }

    @Test
    void stagedMembershipUsesExactCommitScopeAndTrackingMainTypeFence() throws Exception {
        ClassNode tracking = readClass(TRACKING);

        MethodNode stage = method(tracking, "stagePairingIfOwned",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        int state = callIndex(stage, TRACKER_ACCESS,
                "fabrolia$islandTrackingState", "()I");
        int queue = callIndex(stage, TRACKER_ACCESS,
                "fabrolia$queueIslandPairing",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        int routeObligation = callIndex(stage, TRACKING, "routeMembershipObligation",
                "(L" + TRACKER_ACCESS + ";Lnet/minecraft/world/entity/Entity;L"
                        + REGIONIZED_SERVER + ";)V");
        assertTrue(state >= 0 && queue > state && routeObligation > queue,
                "a full updatePlayer is suppressed only after its exact session is queued, then "
                        + "the common membership router selects owner or deferred Main");

        MethodNode stageRemoval = method(tracking, "stageRemovalIfOwned",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        int removalState = callIndex(stageRemoval, TRACKER_ACCESS,
                "fabrolia$islandTrackingState", "()I");
        int queueRemoval = callIndex(stageRemoval, TRACKER_ACCESS,
                "fabrolia$queueIslandRemoval",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        int routeRemoval = callIndex(stageRemoval, TRACKING, "routeMembershipObligation",
                "(L" + TRACKER_ACCESS + ";Lnet/minecraft/world/entity/Entity;L"
                        + REGIONIZED_SERVER + ";)V");
        assertTrue(removalState >= 0 && queueRemoval > removalState
                        && routeRemoval > queueRemoval,
                "removePlayer uses the same lossless staged owner protocol as updatePlayer");

        MethodNode stageBulk = method(tracking, "stageBulkPairingRefreshIfOwned",
                "(L" + TRACKER_ACCESS + ";)Z");
        int bulkMonitor = opcodeIndex(stageBulk, Opcodes.MONITORENTER);
        int bulkState = callIndexAfter(stageBulk, TRACKER_ACCESS,
                "fabrolia$islandTrackingState", "()I", bulkMonitor);
        int bulkQueue = callIndexAfter(stageBulk, TRACKER_ACCESS,
                "fabrolia$queueIslandBulkPairingRefresh", "()Z", bulkState);
        int bulkRoute = callIndexAfter(stageBulk, TRACKING, "routeMembershipObligation",
                "(L" + TRACKER_ACCESS + ";Lnet/minecraft/world/entity/Entity;L"
                        + REGIONIZED_SERVER + ";)V", bulkQueue);
        assertTrue(bulkMonitor >= 0 && bulkState > bulkMonitor
                        && bulkQueue > bulkState && bulkRoute > bulkQueue,
                "direct all-player VMP staging must hold one tracker transaction while it "
                        + "revalidates, publishes the bulk token and selects its owner/Main venue");
        assertEquals(1, opcodeCount(stageBulk, Opcodes.MONITORENTER),
                "bulk staging must not expose a queue-to-routing monitor gap");

        MethodNode isBulkCommit = method(tracking, "isBulkPairingCommit",
                "(L" + TRACKER_ACCESS + ";)Z");
        assertEquals(1, fieldCount(isBulkCommit, Opcodes.GETFIELD, SCOPE, "bulkCommit"));
        assertEquals(1, callCount(isBulkCommit, TRACKING, "scope"));
        assertTrue(referenceCompareCount(isBulkCommit) >= 1,
                "bulk bypass authenticates the exact tracker identity");

        MethodNode bulkCommitScope = method(tracking, "commitBulkPairingRefresh",
                "(L" + TRACKER_ACCESS + ";Ljava/lang/Runnable;)V");
        int bulkLockProof = callIndex(bulkCommitScope, "java/lang/Thread", "holdsLock",
                "(Ljava/lang/Object;)Z");
        int bulkEnter = fieldIndex(bulkCommitScope, Opcodes.PUTFIELD, SCOPE, "bulkCommit");
        int bulkBody = callIndex(bulkCommitScope, REGION_SCHEDULER,
                "runSuccessBodyIfHealthy", "(Ljava/lang/Runnable;)V");
        int bulkLeave = fieldIndexAfter(bulkCommitScope, Opcodes.PUTFIELD, SCOPE, "bulkCommit", bulkBody);
        assertTrue(bulkLockProof >= 0 && bulkEnter > bulkLockProof
                        && bulkBody > bulkEnter && bulkLeave > bulkBody,
                "BulkPairingCommit must hold the exact tracker across transformed updatePlayers");
        assertEquals(1, fieldCount(bulkCommitScope, Opcodes.GETFIELD, SCOPE, "bulkCommit"),
                "bulk commit rejects nesting with a bulk commit");
        assertEquals(1, fieldCount(bulkCommitScope, Opcodes.GETFIELD, SCOPE, "commitTracker"),
                "bulk commit rejects nesting with a per-player commit");
        assertEquals(2, fieldCount(bulkCommitScope, Opcodes.PUTFIELD, SCOPE, "bulkCommit"),
                "the unified cleanup edge clears the bulk bypass after either outcome");

        MethodNode exactCommit = method(tracking, "isPairingCommit",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        assertEquals(1, fieldCount(exactCommit, Opcodes.GETFIELD, SCOPE, "commitTracker"));
        assertEquals(1, callCount(exactCommit, PENDING_PAIRING, "intent"));
        assertEquals(1, fieldCount(exactCommit, Opcodes.GETSTATIC, PAIRING_INTENT, "REMOVE"),
                "only desired-PRESENT may re-enter updatePlayer");
        MethodNode exactSession = method(tracking, "pairingCommitStillCurrent",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        assertEquals(1, callCount(exactSession, PENDING_PAIRING, "matchesExactly"),
                "updatePlayer authenticates the captured listener immediately before its body");
        MethodNode removalCommit = method(tracking, "isRemovalCommit",
                "(L" + TRACKER_ACCESS
                        + ";Lnet/minecraft/server/level/ServerPlayer;)Z");
        assertEquals(1, fieldCount(removalCommit, Opcodes.GETSTATIC, PAIRING_INTENT, "REMOVE"));
        assertEquals(1, callCount(removalCommit, PENDING_PAIRING,
                "matchesRemovalPlayer"),
                "remove re-entry deliberately survives listener/player lifecycle rebinding");

        MethodNode admittedCommit = method(tracking, "commitPairingInAdmittedBody",
                "(L" + TRACKER_ACCESS + ";L" + PENDING_PAIRING
                        + ";Ljava/lang/Runnable;)V");
        int lockProof = callIndex(admittedCommit, "java/lang/Thread", "holdsLock",
                "(Ljava/lang/Object;)Z");
        int body = callIndex(admittedCommit, "java/lang/Runnable", "run", "()V");
        assertTrue(lockProof >= 0 && body > lockProof,
                "the transformed update/remove body requires the exact tracker lock");
        assertEquals(0, callCount(admittedCommit, REGION_SCHEDULER,
                "runSuccessBodyIfHealthy"),
                "an already-detached pairing body must not face a second refusal cut");

        MethodNode mainOwned = method(tracking, "mainOwnedEntityType",
                "(Lnet/minecraft/world/entity/Entity;)Z");
        assertEquals(1, typeCount(mainOwned, Opcodes.INSTANCEOF,
                "net/minecraft/world/entity/boss/wither/WitherBoss"));
        assertEquals(1, typeCount(mainOwned, Opcodes.INSTANCEOF,
                "net/minecraft/world/entity/boss/enderdragon/EnderDragon"));

        MethodNode persistentMain = method(tracking, "requiresPersistentMainPublisher",
                "(Lnet/minecraft/world/entity/Entity;)Z");
        assertEquals(1, callCount(persistentMain, TRACKING, "mainOwnedEntityType"),
                "Wither/Dragon are the direct hard-Main publisher set");
        assertEquals(1, typeCount(persistentMain, Opcodes.INSTANCEOF,
                "net/minecraft/server/level/ServerPlayer"));
        int removedPlayer = callIndex(persistentMain,
                "net/minecraft/server/level/ServerPlayer", "isRemoved", "()Z");
        int disconnectedPlayer = callIndexAfter(persistentMain,
                "net/minecraft/server/level/ServerPlayer", "hasDisconnected", "()Z",
                removedPlayer);
        int attachedSupported = callIndexAfter(persistentMain, A5,
                "supportsIslandPlayerType", "(Lnet/minecraft/server/level/ServerPlayer;)Z",
                disconnectedPlayer);
        int attachedOwner = callIndexAfter(persistentMain, A5,
                "hasAttachedOwner", "(Lnet/minecraft/server/level/ServerPlayer;)Z",
                attachedSupported);
        int supportedPlayer = callIndexAfter(persistentMain, A5,
                "supportsIslandPlayerType", "(Lnet/minecraft/server/level/ServerPlayer;)Z",
                attachedOwner);
        int playerRuntime = callIndexAfter(persistentMain, TRACKING, "runtime",
                "(Lnet/minecraft/world/entity/Entity;)L" + REGIONIZED_SERVER + ";",
                supportedPlayer);
        int playerOwner = callIndexAfter(persistentMain, TRACKING, "currentOwner",
                "(L" + REGIONIZED_SERVER
                        + ";Lnet/minecraft/world/entity/Entity;)L" + P_ISLAND + ";",
                playerRuntime);
        int deferSupported = callIndexAfter(persistentMain, A5,
                "shouldDeferTrackingPublication",
                "(Lnet/minecraft/server/level/ServerPlayer;L" + P_ISLAND + ";)Z",
                playerOwner);
        assertTrue(removedPlayer >= 0 && disconnectedPlayer > removedPlayer
                        && attachedSupported > disconnectedPlayer
                        && attachedOwner > attachedSupported && supportedPlayer > attachedOwner
                        && playerRuntime > supportedPlayer
                        && playerOwner > playerRuntime && deferSupported > playerOwner,
                "removed/disconnected players stop; an attached supported A5 owner is never "
                        + "reclassified Main by a spatial crossing, while unsupported or "
                        + "durably non-deferred players retain the hard-Main path");
        assertEquals(2, callCount(persistentMain, A5, "supportsIslandPlayerType"));
        assertEquals(1, callCount(persistentMain,
                "net/minecraft/world/entity/Entity", "getRootVehicle"));
        assertEquals(2, callCount(persistentMain,
                "com/axalotl/fabrolia/common/ParallelProcessor", "requiresMainThread"),
                "non-player persistent Main publication follows both root and exact entity "
                        + "simulation affinity");

        ClassNode parallel = readClass(
                "com/axalotl/fabrolia/common/ParallelProcessor");
        MethodNode recursiveHardMain = method(parallel,
                "containsMainOwnedTrackingEntity",
                "(Lnet/minecraft/world/entity/Entity;)Z");
        assertEquals(1, typeCount(recursiveHardMain, Opcodes.INSTANCEOF,
                "net/minecraft/world/entity/boss/wither/WitherBoss"));
        assertEquals(1, typeCount(recursiveHardMain, Opcodes.INSTANCEOF,
                "net/minecraft/world/entity/boss/enderdragon/EnderDragon"));
        assertEquals(1, callCount(recursiveHardMain,
                "net/minecraft/world/entity/Entity", "getPassengers"));
        assertEquals(1, callCount(recursiveHardMain, parallel.name,
                "containsMainOwnedTrackingEntity"),
                "Wither/Dragon hard-Main authority must cover the full passenger tree");
        MethodNode synchronousTick = method(parallel, "shouldTickSynchronously",
                "(Lnet/minecraft/world/entity/Entity;)Z");
        assertEquals(1, callCount(synchronousTick, parallel.name,
                "containsMainOwnedTrackingEntity"),
                "Wither and Dragon simulation/tracking remain recursively hard Main");

        ClassNode pending = readClass(PENDING_PAIRING);
        assertEquals("Lnet/minecraft/server/level/ServerPlayer;",
                field(pending, "player").desc);
        assertEquals("Lnet/minecraft/server/network/ServerGamePacketListenerImpl;",
                field(pending, "listener").desc);
        assertEquals("L" + PAIRING_INTENT + ";", field(pending, "intent").desc);
        ClassNode intent = readClass(PAIRING_INTENT);
        for (String name : List.of("PRESENT", "REMOVE")) {
            FieldNode constant = field(intent, name);
            assertEquals("L" + PAIRING_INTENT + ";", constant.desc);
            assertTrue((constant.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC
                    | Opcodes.ACC_FINAL | Opcodes.ACC_ENUM))
                    == (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC
                    | Opcodes.ACC_FINAL | Opcodes.ACC_ENUM));
        }
        MethodNode matches = method(pending, "matchesExactly",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        assertTrue(referenceCompareCount(matches) >= 3,
                "the staged record must authenticate candidate, connection, and listener.player "
                        + "by identity");
        MethodNode removalMatches = method(pending, "matchesRemovalPlayer",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        assertEquals(1, referenceCompareCount(removalMatches),
                "desired-ABSENT is anchored only to captured player identity, not live session");
    }

    @Test
    void mainPassAsksTheIslandBeforeVanillasRangeRead() throws Exception {
        // Vanilla's pass body: if (sectionPosChanged || entity.needsSync
        // || distanceManager.inEntityTickingRange(...)) { serverEntity.sendChanges();
        // sectionPosChanged = false; }. The range wrapper is exact only for this shape.
        String tracked = "net/minecraft/server/level/ChunkMap$TrackedEntity";
        String distance = "net/minecraft/server/level/ChunkMap$DistanceManager";
        MethodNode vanilla = method(readClass(tracked), "sendChanges", "()V");
        int changed = fieldIndex(vanilla, Opcodes.GETFIELD, tracked, "sectionPosChanged");
        int sync = fieldIndex(vanilla, Opcodes.GETFIELD, "net/minecraft/world/entity/Entity",
                "needsSync");
        int range = callIndex(vanilla, distance, "inEntityTickingRange", "(J)Z");
        int publish = callIndex(vanilla, SERVER_ENTITY, "sendChanges", "()V");
        int clear = fieldIndex(vanilla, Opcodes.PUTFIELD, tracked, "sectionPosChanged");
        assertTrue(changed >= 0 && sync > changed && range > sync && publish > range
                && clear > publish, "vanilla's pass reads both flags, then the range");
        assertEquals(1, callCount(vanilla, distance, "inEntityTickingRange"));
        assertEquals(1, callCount(vanilla, SERVER_ENTITY, "sendChanges"));
        assertEquals(1, fieldCount(vanilla, Opcodes.PUTFIELD, tracked, "sectionPosChanged"));
        assertEquals(Opcodes.ICONST_0, previousRealOpcode(vanilla, clear));
        AbstractInsnNode afterChanged = nextReal(vanilla.instructions.get(changed));
        AbstractInsnNode afterSync = nextReal(vanilla.instructions.get(sync));
        AbstractInsnNode afterRange = nextReal(vanilla.instructions.get(range));
        assertTrue(afterChanged instanceof JumpInsnNode changedJump
                        && changedJump.getOpcode() == Opcodes.IFNE
                        && afterSync instanceof JumpInsnNode syncJump
                        && syncJump.getOpcode() == Opcodes.IFNE
                        && syncJump.label == changedJump.label
                        && instructionIndex(vanilla, changedJump.label) > range
                        && instructionIndex(vanilla, changedJump.label) < publish,
                "either flag must jump straight into the publication body");
        assertTrue(afterRange instanceof JumpInsnNode rangeJump
                        && rangeJump.getOpcode() == Opcodes.IFEQ
                        && instructionIndex(vanilla, rangeJump.label) > clear,
                "a false range read must skip the publication body");

        String operation = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
        ClassNode mixin = readClass(TRACKED_ENTITY_MIXIN);
        MethodNode rangeWrapper = method(mixin, "fabrolia$islandPublishedBeforeRangeRead",
                "(Ljava/lang/Object;JL" + operation + ";)Z");
        MethodNode publishWrapper = method(mixin, "fabrolia$skipIslandPublishedTracker",
                "(L" + SERVER_ENTITY + ";L" + operation + ";)V");
        for (MethodNode wrapper : List.of(rangeWrapper, publishWrapper)) {
            AnnotationNode wrap = annotation(wrapper,
                    "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;");
            assertNotNull(wrap, wrapper.name);
            assertTrue(annotationValueContains(wrap, "method", "sendChanges()V"));
            assertEquals(Integer.valueOf(1), annotationValue(wrap, "require"));
            AnnotationNode at = firstNestedAnnotation(wrap, "at");
            assertEquals("INVOKE", annotationValue(at, "value"));
            assertEquals(wrapper == rangeWrapper
                            ? "L" + distance + ";inEntityTickingRange(J)Z"
                            : "L" + SERVER_ENTITY + ";sendChanges()V",
                    annotationValue(at, "target"));
            // The range read asks the monitor-free check, the rarer routed call the locked one.
            String asked = wrapper == rangeWrapper ? "ownerPublishesForMainPass" : "islandPublishesForMainPass";
            String other = wrapper == rangeWrapper ? "islandPublishesForMainPass" : "ownerPublishesForMainPass";
            int check = callIndex(wrapper, TRACKING, asked);
            int original = callIndex(wrapper, operation, "call");
            assertTrue(check >= 0 && original > check && hasBranchBetween(wrapper, check, original),
                    wrapper.name + " may call the original only when no island publishes");
            assertEquals(1, callCount(wrapper, TRACKING, asked));
            assertEquals(0, callCount(wrapper, TRACKING, other));
            assertEquals(1, callCount(wrapper, operation, "call"));
        }
        int ownerRead = fieldIndex(rangeWrapper, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN,
                "fabrolia$islandTrackingOwner");
        int ownerCheck = callIndex(rangeWrapper, TRACKING, "ownerPublishesForMainPass");
        assertTrue(ownerRead >= 0 && ownerCheck > ownerRead
                        && hasBranchBetween(rangeWrapper, ownerRead, ownerCheck),
                "a tracker without an island owner keeps vanilla's range read");
        AbstractInsnNode branch = nextReal(rangeWrapper.instructions.get(ownerCheck));
        AbstractInsnNode answer = nextReal(branch);
        assertTrue(branch instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFEQ
                        && answer != null && answer.getOpcode() == Opcodes.ICONST_0
                        && nextReal(answer) != null && nextReal(answer).getOpcode() == Opcodes.IRETURN,
                "an island-published tracker reads as outside the range");
    }

    @Test
    void theRangeReadCheckReadsTheOwnerBeforeTheStateWithoutTheMonitor() throws Exception {
        // ownerPublishesForMainPass answers what the locked check answers at the owner read:
        // the owner is one read of a field only the synchronized setter writes (pinned in
        // theTrackerOwnerNamesOnlyAnIslandWhoseCadenceSetHoldsIt), and the state, read after
        // it, only goes from ACTIVE to RETIRED, so ACTIVE then was ACTIVE at the owner read.
        ClassNode mixin = readClass(TRACKED_ENTITY_MIXIN);
        for (String name : List.of("fabrolia$islandTrackingOwner", "fabrolia$islandTrackingState")) {
            FieldNode declared = field(mixin, name);
            assertTrue((declared.access & Opcodes.ACC_VOLATILE) != 0, name + " is read without the monitor");
            assertTrue((declared.access & Opcodes.ACC_PRIVATE) != 0, name + " is written only by the mixin");
        }
        String operation = "com/llamalad7/mixinextras/injector/wrapoperation/Operation";
        MethodNode range = method(mixin, "fabrolia$islandPublishedBeforeRangeRead",
                "(Ljava/lang/Object;JL" + operation + ";)Z");
        assertEquals(1, fieldCount(range, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingOwner"));
        assertEquals(1, fieldCount(range, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingState"));
        int owner = fieldIndex(range, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingOwner");
        int state = fieldIndex(range, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN, "fabrolia$islandTrackingState");
        String checkDesc = "(L" + P_ISLAND + ";ILnet/minecraft/world/entity/Entity;)Z";
        int check = callIndex(range, TRACKING, "ownerPublishesForMainPass", checkDesc);
        assertTrue(owner >= 0 && state > owner && check > state, "the owner is read before the state");
        // The owner passed is the one read: stored once and loaded as the first argument,
        // right before this tracker's state.
        AbstractInsnNode store = nextReal(range.instructions.get(owner));
        assertTrue(store instanceof VarInsnNode kept && kept.getOpcode() == Opcodes.ASTORE,
                "the owner read is kept in a local");
        int slot = ((VarInsnNode) store).var;
        int stores = 0;
        for (AbstractInsnNode insn : range.instructions) {
            if (insn instanceof VarInsnNode local && local.var == slot && local.getOpcode() == Opcodes.ASTORE) stores++;
        }
        assertEquals(1, stores, "the owner local is never reassigned");
        AbstractInsnNode receiver = previousReal(range.instructions.get(state));
        AbstractInsnNode first = previousReal(receiver);
        assertTrue(receiver instanceof VarInsnNode self && self.getOpcode() == Opcodes.ALOAD && self.var == 0
                        && first instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD
                        && load.var == slot,
                "the check gets the owner read, then this tracker's state");
        ClassNode tracking = readClass(TRACKING);
        MethodNode unlocked = method(tracking, "ownerPublishesForMainPass", checkDesc);
        assertTrue((unlocked.access & Opcodes.ACC_STATIC) != 0);
        // Its own conditions come before the shared entity half: ACTIVE (0, so IFNE on the
        // state parameter), no player, and physical Main, the only thread whose owner writes
        // inside one hold can pass through an island and back (its own, never read here).
        assertEquals(0, IslandTrackedEntityAccess.TRACKING_ACTIVE);
        AbstractInsnNode head = unlocked.instructions.getFirst();
        while (head != null && head.getOpcode() < 0) head = head.getNext();
        assertTrue(head instanceof VarInsnNode stateLoad && stateLoad.getOpcode() == Opcodes.ILOAD
                        && stateLoad.var == 1 && nextReal(head).getOpcode() == Opcodes.IFNE,
                "the check leaves first unless the state read after the owner is ACTIVE");
        int notPlayer = typeIndex(unlocked, Opcodes.INSTANCEOF, "net/minecraft/server/level/ServerPlayer");
        int onMain = callIndex(unlocked, TRACKING, "physicalMain");
        int shared = callIndex(unlocked, TRACKING, "ownerKeepsPublication");
        assertTrue(notPlayer >= 0 && onMain > notPlayer && shared > onMain,
                "players and other threads leave before the entity half");
        // Both checks share the one entity half, so neither gains a condition alone.
        assertEquals(1, callCount(unlocked, TRACKING, "ownerKeepsPublication"));
        assertEquals(1, callCount(method(tracking, "islandPublishesForMainPass"), TRACKING,
                "ownerKeepsPublication"));
        // No monitor and no tracker accessor (the mixin's accessors are synchronized) in the
        // wrapper, the check, or any method of this class the check reaches.
        List<MethodNode> reached = reachableWithin(tracking, unlocked);
        List<String> reachedNames = reached.stream().map(m -> m.name).toList();
        assertTrue(reachedNames.containsAll(List.of("ownerKeepsPublication", "physicalMain", "arrivalPending",
                        "runtime", "eligibleNonPlayer", "islandCompatibleNonPlayer", "portalDeparturePending",
                        "mainOwnedEntityType")), "reached: " + reachedNames);
        List<MethodNode> lockFree = new ArrayList<>(reached);
        lockFree.add(range);
        for (MethodNode checked : lockFree) {
            assertEquals(0, opcodeCount(checked, Opcodes.MONITORENTER), checked.name);
            assertEquals(0, checked.access & Opcodes.ACC_SYNCHRONIZED, checked.name);
            for (MethodInsnNode call : calls(checked)) {
                assertFalse(call.owner.equals(TRACKER_ACCESS) || call.owner.equals(TRACKED_ENTITY_MIXIN),
                        checked.name + " calls " + call.name);
            }
        }
        // The arrival and portal flags it reads are volatile, and the classes that take a
        // tracker monitor never write them.
        assertTrue((field(readClass("com/axalotl/fabrolia/common/regions/EntityTickLease"), "arrivalPending")
                .access & Opcodes.ACC_VOLATILE) != 0, "arrival flag read without its lock");
        assertTrue((field(readClass("com/axalotl/fabrolia/common/mixin/entity/EntityMixin"),
                "fabrolia$portalPending").access & Opcodes.ACC_VOLATILE) != 0, "portal flag read without its lock");
        for (String holder : List.of(TRACKING, TRACKED_ENTITY_MIXIN, SERVER_ENTITY_MIXIN)) {
            for (MethodNode m : readClass(holder).methods) {
                for (MethodInsnNode call : calls(m)) {
                    assertFalse(call.name.equals("setArrivalPending") || call.name.equals("fabrolia$setPortalPending"),
                            holder + "." + m.name + " writes a flag the unlocked check reads");
                }
            }
        }

        // The state goes only from ACTIVE (0, also the default) to RETIRED: across common its
        // only writes are the constructor injection's ACTIVE and the deactivation's RETIRED,
        // and no class names either field as a string (reflection, VarHandle).
        List<String> writes = new ArrayList<>();
        List<String> named = new ArrayList<>();
        List<String> initCalls = new ArrayList<>();
        for (ClassNode type : commonMainClasses()) {
            String simple = type.name.substring(type.name.lastIndexOf('/') + 1);
            for (MethodNode m : type.methods) {
                for (AbstractInsnNode insn : m.instructions) {
                    if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD
                            && f.name.equals("fabrolia$islandTrackingState")) {
                        writes.add(simple + "." + m.name + ":" + previousReal(insn).getOpcode());
                    } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof String text
                            && (text.equals("fabrolia$islandTrackingState")
                            || text.equals("fabrolia$islandTrackingOwner"))) {
                        named.add(simple + "." + m.name);
                    } else if (insn instanceof MethodInsnNode call
                            && call.name.equals("fabrolia$initializeIslandTrackingState")) {
                        initCalls.add(simple + "." + m.name);
                    }
                }
            }
        }
        writes.sort(null);
        assertEquals(List.of("ChunkMapTrackedEntityMixin.fabrolia$deactivateIslandTracking:" + Opcodes.ICONST_1,
                "ChunkMapTrackedEntityMixin.fabrolia$initializeIslandTrackingState:" + Opcodes.ICONST_0), writes);
        assertEquals(List.of(), named);
        assertEquals(List.of(), initCalls, "only the constructor injection writes ACTIVE, never a later call");
        AnnotationNode inject = annotation(method(mixin, "fabrolia$initializeIslandTrackingState"),
                "Lorg/spongepowered/asm/mixin/injection/Inject;");
        assertNotNull(inject);
        assertTrue(annotationValue(inject, "method") instanceof List<?> targets && targets.size() == 1
                        && String.valueOf(targets.getFirst()).startsWith("<init>("),
                "ACTIVE is written only while the tracker is constructed");
        assertEquals("RETURN", annotationValue(firstNestedAnnotation(inject, "at"), "value"));
    }

    @Test
    void theTrackerOwnerNamesOnlyAnIslandWhoseCadenceSetHoldsIt() throws Exception {
        // Main's pass checks rely on this instead of probing the owner's set.
        ClassNode trackingClass = readClass(TRACKING);
        for (String check : List.of("islandPublishesForMainPass", "ownerPublishesForMainPass",
                "ownerKeepsPublication")) {
            assertEquals(0, callCountByName(method(trackingClass, check), "contains"), check);
        }
        String tracking = commonRegionsSource("IslandEntityTracking.java");
        assertEquals(2, occurrences(tracking, "fabrolia$setIslandTrackingOwner("));
        String attach = section(tracking, "private static void attachCadence(",
                "private static void detach(");
        int holds = attach.indexOf("Thread.holdsLock(tracker)");
        int removePrior = attach.indexOf("if (prior != null) prior.pendingEntityUpdates.remove(tracker);");
        int setOwner = attach.indexOf("tracker.fabrolia$setIslandTrackingOwner(island);");
        int add = attach.indexOf("island.pendingEntityUpdates.add(tracker);");
        assertTrue(holds >= 0 && removePrior > holds && setOwner > removePrior && add > setOwner,
                "a new owner leaves the prior set and joins its own under the monitor");
        String detach = section(tracking, "private static void detach(", "\n    }\n");
        int lock = detach.indexOf("synchronized (tracker)");
        int leave = detach.indexOf("prior.pendingEntityUpdates.remove(tracker);");
        int clearOwner = detach.indexOf("tracker.fabrolia$setIslandTrackingOwner(null);");
        assertTrue(lock >= 0 && leave > lock && clearOwner > leave);
        String stale = section(tracking, "if (tracker.fabrolia$islandTrackingOwner() != island) {",
                "return false;");
        assertTrue(stale.contains("island.pendingEntityUpdates.remove(tracker);"),
                "the flush removes a tracker only from a set that is not its owner's");

        // Every class of common, in bytecode: what each load of a cadence set does first,
        // every write of the owner field and every call of its setter. An alias, an
        // argument or a new mutation shows up as an entry of its own.
        List<String> uses = new ArrayList<>();
        List<String> ownerWrites = new ArrayList<>();
        List<String> setters = new ArrayList<>();
        for (ClassNode type : commonMainClasses()) {
            String owner = type.name.substring(type.name.lastIndexOf('/') + 1);
            for (MethodNode m : type.methods) {
                String at = owner + "." + (m.name.startsWith("lambda$") ? "lambda" : m.name);
                for (AbstractInsnNode insn : m.instructions) {
                    if (insn instanceof FieldInsnNode f && f.name.equals("pendingEntityUpdates")) {
                        String use = f.getOpcode() == Opcodes.GETFIELD ? firstUse(f) : "write";
                        if (!use.equals("contains")) uses.add(at + ":" + use);
                    } else if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD
                            && f.name.equals("fabrolia$islandTrackingOwner")) {
                        ownerWrites.add(at);
                    } else if (insn instanceof MethodInsnNode call
                            && call.name.equals("fabrolia$setIslandTrackingOwner")) {
                        setters.add(at);
                    }
                }
            }
        }
        uses.sort(null);
        setters.sort(null);
        assertEquals(List.of("IslandEntityTracking.attachCadence:add",
                "IslandEntityTracking.attachCadence:remove", "IslandEntityTracking.detach:remove",
                "IslandEntityTracking.flush:iterator", "IslandEntityTracking.flushFrozen:iterator",
                "IslandEntityTracking.publishCurrent:remove", "IslandRegistry$PIsland.<init>:write",
                "RegionizedServer.lambda:return",
                "RegionizedServer.publishFrozenIslandTracking:isEmpty"), uses,
                "cadence sets change only in attachCadence, detach and the flush's stale removal");
        assertEquals(List.of("ChunkMapTrackedEntityMixin.fabrolia$setIslandTrackingOwner"), ownerWrites,
                "only the synchronized setter writes the owner field");
        assertEquals(List.of("IslandEntityTracking.attachCadence", "IslandEntityTracking.detach"), setters);
        // The lambda hands the sets to the topology snapshot as Iterables. Without
        // Iterator.remove or a cast to a collection type it cannot change them.
        MethodNode capture = method(readClass("com/axalotl/fabrolia/common/regions/TrackerTopologySnapshot"),
                "capture");
        assertEquals(0, callCount(capture, "java/util/Iterator", "remove"));
        List<String> casts = new ArrayList<>();
        for (AbstractInsnNode insn : capture.instructions) {
            if (insn instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST) casts.add(cast.desc);
        }
        assertEquals(List.of("java/lang/Iterable"), casts, "the topology snapshot only reads the cadence sets");
    }

    @Test
    void publicationSkipsOnlySuccessBodiesThatWouldDoNothing() throws Exception {
        ClassNode tracking = readClass(TRACKING);
        String persistent = "requiresPersistentMainPublisher";
        String persistentDesc = "(Lnet/minecraft/world/entity/Entity;)Z";
        String runBody = "runSuccessBodyIfHealthy";
        String runnable = "(Ljava/lang/Runnable;)V";

        // The cadence body changes state only after its persistent-publisher read.
        MethodNode entered = method(tracking, "finishMainPublicationEntered",
                "(L" + TRACKER_ACCESS + ";)V");
        int enteredCheck = callIndex(entered, TRACKING, persistent, persistentDesc);
        assertEquals(1, callCount(entered, TRACKING, persistent));
        for (String effect : List.of("attach", "detach")) {
            assertTrue(enteredCheck >= 0 && callIndex(entered, TRACKING, effect) > enteredCheck,
                    effect + " follows the body's persistent-publisher read");
        }
        AbstractInsnNode enteredSkip = nextReal(entered.instructions.get(enteredCheck));
        assertTrue(enteredSkip instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFNE,
                "a false persistent-publisher read leaves the body");
        AbstractInsnNode exit = nextReal(enteredSkip);
        while (exit != null && exit.getOpcode() != Opcodes.RETURN) {
            assertTrue(exit.getOpcode() == Opcodes.ALOAD || exit.getOpcode() == Opcodes.MONITOREXIT,
                    "only the monitor exit runs before the body's no-publisher return");
            exit = nextReal(exit);
        }
        assertNotNull(exit);
        MethodNode finish = method(tracking, "finishMainPublication", "(Ljava/lang/Object;)V");
        int crossing = fieldIndex(finish, Opcodes.GETFIELD, SCOPE, "crossing");
        int check = callIndex(finish, TRACKING, persistent, persistentDesc);
        int body = callIndex(finish, REGION_SCHEDULER, runBody, runnable);
        assertTrue(crossing >= 0 && check > crossing && body > check);
        assertEquals(1, callCount(finish, TRACKING, persistent));
        AbstractInsnNode skip = nextReal(finish.instructions.get(check));
        assertTrue(skip instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFNE
                        && nextReal(jump).getOpcode() == Opcodes.RETURN
                        && instructionIndex(finish, jump.label) < body,
                "an entity without a persistent Main publisher returns before the admission");

        // The commit body returns before any effect when nothing is staged.
        MethodNode commit = method(readClass(TRACKED_ENTITY_MIXIN),
                "fabrolia$commitIslandPairings", "()V");
        int bulk = fieldIndex(commit, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN,
                "fabrolia$pendingBulkPairingRefresh");
        int empty = callIndex(commit, PENDING_QUEUE, "isEmpty");
        int noWork = opcodeIndex(commit, Opcodes.RETURN);
        assertTrue(bulk >= 0 && empty > bulk && noWork > empty
                        && previousRealOpcode(commit, noWork) == Opcodes.IFEQ,
                "the commit's first return is its nothing-staged exit");
        for (int index = 0; index < noWork; index++) {
            AbstractInsnNode instruction = commit.instructions.get(index);
            assertFalse(instruction.getOpcode() == Opcodes.PUTFIELD
                            || index != empty && instruction.getOpcode() >= Opcodes.INVOKEVIRTUAL
                            && instruction.getOpcode() <= Opcodes.INVOKEDYNAMIC,
                    "nothing before the nothing-staged exit writes or calls out");
        }
        // The tail enters it only with staged membership: hasPendingIslandPairings
        // reads the same two fields under the monitor the caller holds.
        MethodNode hasPending = method(readClass(TRACKED_ENTITY_MIXIN),
                "fabrolia$hasPendingIslandPairings", "()Z");
        assertTrue((hasPending.access & Opcodes.ACC_SYNCHRONIZED) != 0
                        && fieldIndex(hasPending, Opcodes.GETFIELD, TRACKED_ENTITY_MIXIN,
                        "fabrolia$pendingBulkPairingRefresh") >= 0
                        && callIndex(hasPending, PENDING_QUEUE, "isEmpty") >= 0,
                "the tail's guard reads the two fields of the commit's nothing-staged exit");
        MethodNode publishAndPair = method(tracking, "publishAndPairHeld",
                "(L" + TRACKER_ACCESS + ";L" + TRACKING + "$MainTrackingTask;)Z");
        int publish = callIndex(publishAndPair, TRACKING, "publishHeld");
        int pending = callIndexAfter(publishAndPair, TRACKER_ACCESS,
                "fabrolia$hasPendingIslandPairings", "()Z", publish);
        int commitBody = callIndexAfter(publishAndPair, REGION_SCHEDULER, runBody, runnable, pending);
        int cadence = callIndexAfter(publishAndPair, TRACKING, "finishMainPublication",
                "(Ljava/lang/Object;)V", commitBody);
        AbstractInsnNode gate = nextReal(publishAndPair.instructions.get(pending));
        assertTrue(publish >= 0 && pending > publish && commitBody > pending && cadence > commitBody
                        && gate instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.IFEQ
                        && instructionIndex(publishAndPair, jump.label) > commitBody
                        && instructionIndex(publishAndPair, jump.label) < cadence,
                "only staged membership enters the commit body");
        assertEquals(1, callCount(publishAndPair, TRACKER_ACCESS, "fabrolia$hasPendingIslandPairings"));
        assertEquals(1, callCount(publishAndPair, REGION_SCHEDULER, runBody));
    }

    @Test
    void trackerPublicationProvesItsMonitorAtBuildTime() throws Exception {
        // route and the island's per-tracker publication run no Thread.holdsLock: on
        // macOS/AArch64 the native call toggles the JIT write protection twice, per
        // tracker and tick. Their monitor is proven here: every caller in common, each
        // call inside a synchronized block on the exact tracker it passes.
        ClassNode tracking = readClass(TRACKING);
        String trackerDesc = "L" + TRACKER_ACCESS + ";";
        String pairDesc = "(" + trackerDesc + "L" + TRACKING + "$MainTrackingTask;)Z";
        String singleDesc = "(" + trackerDesc + ")Z";
        String wrapperName = "fabrolia$routeAutonomousEntityPublication";
        String wrapperDesc = "(Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)V";
        // One body each, so no overload can stand in for a proven call.
        assertEquals("(Ljava/lang/Object;Lnet/minecraft/world/entity/Entity;)L" + TRACKING + "$Route;",
                uniqueMethod(tracking, "route").desc);
        MethodNode pairHeldBody = uniqueMethod(tracking, "publishAndPairHeld");
        assertEquals(pairDesc, pairHeldBody.desc);
        assertEquals(singleDesc, uniqueMethod(tracking, "publishHeld").desc);
        MethodNode current = uniqueMethod(tracking, "publishCurrent");

        List<String> route = new ArrayList<>();
        List<String> pairHeld = new ArrayList<>();
        List<String> held = new ArrayList<>();
        List<String> escapes = new ArrayList<>();
        List<String> names = List.of("route", "publishAndPairHeld", "publishHeld");
        for (ClassNode type : commonMainClasses()) {
            boolean trackingItself = type.name.equals(TRACKING) || type.name.startsWith(TRACKING + "$");
            for (MethodNode m : type.methods) {
                String caller = type.name + "." + m.name + m.desc;
                for (AbstractInsnNode insn : m.instructions) {
                    if (insn instanceof MethodInsnNode call && call.owner.equals(TRACKING)) {
                        switch (call.name) {
                            case "route" -> route.add(caller);
                            case "publishAndPairHeld" -> pairHeld.add(caller);
                            case "publishHeld" -> held.add(caller);
                            default -> { }
                        }
                    } else if (insn instanceof InvokeDynamicInsnNode indy) {
                        for (Object arg : indy.bsmArgs) {
                            if (arg instanceof Handle handle && handle.getOwner().equals(TRACKING)
                                    && names.contains(handle.getName())) {
                                escapes.add(caller + " handle " + handle.getName());
                            }
                        }
                    } else if (insn instanceof LdcInsnNode ldc && (ldc.cst instanceof Handle handle
                            && handle.getOwner().equals(TRACKING) && names.contains(handle.getName())
                            || !trackingItself && (ldc.cst instanceof Type literal
                            && literal.getSort() == Type.OBJECT && literal.getInternalName().equals(TRACKING)
                            || ldc.cst instanceof String text && (text.contains(TRACKING)
                            || text.contains(TRACKING.replace('/', '.')))))) {
                        // A class literal or name outside the class is the start of a reflective call.
                        escapes.add(caller + " constant " + ldc.cst);
                    } else if (insn instanceof FieldInsnNode write && write.getOpcode() == Opcodes.PUTFIELD
                            && write.name.equals("synchronizer")
                            && (write.owner.equals(SERVER_ENTITY) || write.owner.equals(SERVER_ENTITY_MIXIN))) {
                        escapes.add(caller + " writes ServerEntity.synchronizer");
                    }
                }
            }
        }
        pairHeld.sort(null);
        held.sort(null);
        assertEquals(List.of(SERVER_ENTITY_MIXIN + "." + wrapperName + wrapperDesc),
                route, "route's only caller is the sendChanges wrapper");
        assertEquals(List.of(TRACKING + ".publishAndPairUnderTrackerLock" + pairDesc,
                TRACKING + ".publishCurrent" + current.desc), pairHeld);
        assertEquals(List.of(TRACKING + ".publishAndPairHeld" + pairDesc,
                TRACKING + ".publishUnderTrackerLock" + singleDesc), held);
        assertEquals(List.of(), escapes, "no method handle, reflection or synchronizer write escapes the proof");

        // route is public: no other module may call into IslandEntityTracking unproven. Every
        // source set except unit tests counts (fabric's gametest classes run in a server).
        // common's build.gradle declares these sources as inputs of this test task.
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("common/src/main/java"))) {
            root = root.getParent();
        }
        assertNotNull(root, "repository root with common/src/main/java");
        int scanned = 0;
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : (Iterable<Path>) modules::iterator) {
                Path src = module.resolve("src");
                if (module.getFileName().toString().equals("common") || !Files.isDirectory(src)) continue;
                try (Stream<Path> sets = Files.list(src)) {
                    for (Path set : (Iterable<Path>) sets::iterator) {
                        Path sources = set.resolve("java");
                        if (set.getFileName().toString().equals("test") || !Files.isDirectory(sources)) continue;
                        try (Stream<Path> files = Files.walk(sources)) {
                            for (Path file : (Iterable<Path>) files
                                    .filter(p -> p.toString().endsWith(".java"))::iterator) {
                                scanned++;
                                assertFalse(Files.readString(file).contains("IslandEntityTracking"),
                                        file + " reaches IslandEntityTracking; extend the monitor proof to it");
                            }
                        }
                    }
                }
            }
        }
        assertTrue(scanned > 0, "the other modules' sources were found");

        // The checked entries test the monitor before anything else and throw without it.
        MethodNode pairChecked = method(tracking, "publishAndPairUnderTrackerLock", pairDesc);
        MethodNode singleChecked = method(tracking, "publishUnderTrackerLock", singleDesc);
        for (MethodNode checked : List.of(pairChecked, singleChecked)) {
            AbstractInsnNode load = nextReal(checked.instructions.getFirst());
            if (checked.instructions.getFirst().getOpcode() >= 0) load = checked.instructions.getFirst();
            AbstractInsnNode holds = nextReal(load);
            AbstractInsnNode branch = nextReal(holds);
            AbstractInsnNode fail = nextReal(branch);
            assertTrue((checked.access & Opcodes.ACC_STATIC) != 0
                            && load instanceof VarInsnNode local && local.getOpcode() == Opcodes.ALOAD && local.var == 0
                            && holds instanceof MethodInsnNode call && call.owner.equals("java/lang/Thread")
                            && call.name.equals("holdsLock")
                            && branch.getOpcode() == Opcodes.IFNE
                            && fail instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW
                            && type.desc.equals("java/lang/IllegalStateException"),
                    checked.name + " checks the tracker monitor first");
            JumpInsnNode jump = (JumpInsnNode) branch;
            for (AbstractInsnNode insn = branch.getNext(); insn != jump.label; insn = insn.getNext()) {
                assertNotNull(insn, checked.name + ": the held branch target follows the failure path");
                assertFalse(insn instanceof JumpInsnNode || insn instanceof TableSwitchInsnNode
                                || insn instanceof LookupSwitchInsnNode || insn.getOpcode() == Opcodes.RETURN
                                || insn.getOpcode() == Opcodes.IRETURN,
                        checked.name + ": the failure path cannot continue");
            }
            assertEquals(Opcodes.ATHROW, previousReal(jump.label).getOpcode(),
                    checked.name + " throws when the monitor is not held");
        }
        // Every unchecked call forwards the exact tracker its caller checked or locked.
        assertForwardsTracker(pairChecked, "publishAndPairHeld", 2);
        assertForwardsTracker(singleChecked, "publishHeld", 1);
        assertForwardsTracker(pairHeldBody, "publishHeld", 1);

        // publishCurrent: its one unchecked call passes the tracker it synchronizes on.
        Type[] currentArguments = Type.getArgumentTypes(current.desc);
        assertTrue((current.access & Opcodes.ACC_STATIC) != 0
                        && currentArguments[0].getSize() == 1 && currentArguments[1].getSize() == 1,
                "publishCurrent is static with one-slot first arguments");
        assertEquals(trackerDesc, currentArguments[2].getDescriptor());
        int trackerSlot = 2;
        int monitor = monitorVariable(current, trackerSlot);
        assertTrue(monitor >= 0, "publishCurrent synchronizes on its tracker parameter");
        int stores = 0;
        for (AbstractInsnNode insn : current.instructions) {
            if (insn instanceof VarInsnNode local && local.getOpcode() == Opcodes.ASTORE) {
                assertTrue(local.var != trackerSlot, "publishCurrent never reassigns its tracker");
                if (local.var == monitor) stores++;
            }
        }
        assertEquals(1, stores, "the monitor variable holds only the tracker");
        assertEquals(1, callCount(current, TRACKING, "publishAndPairHeld"));
        MethodInsnNode tail = (MethodInsnNode) current.instructions.get(
                callIndex(current, TRACKING, "publishAndPairHeld"));
        AbstractInsnNode noContinuation = previousReal(tail);
        AbstractInsnNode trackerArg = previousReal(noContinuation);
        assertTrue(noContinuation.getOpcode() == Opcodes.ACONST_NULL
                        && trackerArg instanceof VarInsnNode local && local.getOpcode() == Opcodes.ALOAD
                        && local.var == trackerSlot && insideSynchronized(current, tail, monitor),
                "the unchecked publication runs inside synchronized (tracker) on that tracker");
        assertFalse(insideSynchronized(current, realInstructionAt(current,
                        opcodeIndex(current, Opcodes.MONITORENTER)), monitor),
                "negative control: the monitor entry itself lies outside the held range");

        // The sendChanges wrapper: route receives the tracker it synchronizes on, one local
        // that is read once and never reassigned.
        ClassNode serverEntityMixin = readClass(SERVER_ENTITY_MIXIN);
        MethodNode wrapper = method(serverEntityMixin, wrapperName, wrapperDesc);
        assertEquals(0, wrapper.access & Opcodes.ACC_STATIC, "the wrapper is an instance method");
        assertEquals(1, opcodeCount(wrapper, Opcodes.MONITORENTER), "the wrapper enters one monitor");
        int boundTracker = boundTrackerVariable(wrapper);
        int wrapperMonitor = monitorVariable(wrapper, boundTracker);
        assertTrue(wrapperMonitor >= 0, "the wrapper synchronizes on its tracker");
        AbstractInsnNode enter = realInstructionAt(wrapper, opcodeIndex(wrapper, Opcodes.MONITORENTER));
        MethodInsnNode routeCall = (MethodInsnNode) wrapper.instructions.get(
                callIndex(wrapper, TRACKING, "route"));
        AbstractInsnNode entityArg = previousReal(routeCall);
        AbstractInsnNode thisForEntity = previousReal(entityArg);
        AbstractInsnNode routedTracker = previousReal(thisForEntity);
        assertTrue(routedTracker instanceof VarInsnNode local && local.getOpcode() == Opcodes.ALOAD
                        && local.var == boundTracker
                        && entityArg instanceof FieldInsnNode entity && entity.name.equals("entity")
                        && thisForEntity instanceof VarInsnNode self && self.getOpcode() == Opcodes.ALOAD
                        && self.var == 0
                        && insideSynchronized(wrapper, routeCall, wrapperMonitor),
                "route runs inside synchronized (tracker) on that tracker");
        assertFalse(insideSynchronized(wrapper, enter, wrapperMonitor),
                "negative control: the monitor entry itself lies outside the held range");
        int wrapperStores = 0;
        int trackerStores = 0;
        for (AbstractInsnNode insn : wrapper.instructions) {
            if (!(insn instanceof VarInsnNode local) || local.getOpcode() != Opcodes.ASTORE) continue;
            if (local.var == wrapperMonitor) wrapperStores++;
            if (local.var == boundTracker) trackerStores++;
        }
        assertEquals(1, wrapperStores, "the wrapper's monitor variable holds only the tracker");
        assertEquals(1, trackerStores, "the wrapper reads its tracker once");
    }

    /** The local that holds {@code this.fabrolia$tracker()} in the sendChanges wrapper. */
    private static int boundTrackerVariable(MethodNode wrapper) {
        AbstractInsnNode read = realInstructionAt(wrapper,
                callIndex(wrapper, SERVER_ENTITY_MIXIN, "fabrolia$tracker"));
        AbstractInsnNode self = previousReal(read);
        AbstractInsnNode store = nextReal(read);
        assertTrue(self instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == 0
                        && store instanceof VarInsnNode write && write.getOpcode() == Opcodes.ASTORE,
                "the wrapper keeps its own tracker in a local");
        return ((VarInsnNode) store).var;
    }

    /** Every class of common's main output (the Gradle main-class directory). */
    /** {@code start} and every method of {@code owner} it reaches through direct calls. */
    private static List<MethodNode> reachableWithin(ClassNode owner, MethodNode start) {
        List<MethodNode> reached = new ArrayList<>(List.of(start));
        for (int i = 0; i < reached.size(); i++) {
            for (MethodInsnNode call : calls(reached.get(i))) {
                if (!call.owner.equals(owner.name)) continue;
                MethodNode target = owner.methods.stream()
                        .filter(m -> m.name.equals(call.name) && m.desc.equals(call.desc))
                        .findFirst().orElseThrow(() -> new AssertionError("missing " + call.name + call.desc));
                if (!reached.contains(target)) reached.add(target);
            }
        }
        return reached;
    }

    private static List<ClassNode> commonMainClasses() throws Exception {
        Path classes = Path.of(IslandTrackedEntityAccess.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        assertTrue(Files.isDirectory(classes), "expected Gradle main-class directory: " + classes);
        List<ClassNode> all = new ArrayList<>();
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".class"))::iterator) {
                all.add(readClass(Files.readAllBytes(file)));
            }
        }
        return all;
    }

    /**
     * The static method never reassigns its tracker parameter (slot 0) and passes it as the
     * first of {@code arguments} one-instruction arguments to its only call of {@code target}.
     */
    private static void assertForwardsTracker(MethodNode method, String target, int arguments) {
        assertTrue((method.access & Opcodes.ACC_STATIC) != 0, method.name + " is static");
        for (AbstractInsnNode insn : method.instructions) {
            assertFalse(insn instanceof VarInsnNode local && local.getOpcode() == Opcodes.ASTORE && local.var == 0,
                    method.name + " never reassigns its tracker");
        }
        assertEquals(1, callCount(method, TRACKING, target), method.name + " calls " + target + " once");
        AbstractInsnNode argument = method.instructions.get(callIndex(method, TRACKING, target));
        for (int i = 0; i < arguments; i++) {
            argument = previousReal(argument);
            assertTrue(argument instanceof VarInsnNode local && local.getOpcode() == Opcodes.ALOAD,
                    method.name + " passes plain locals to " + target);
        }
        assertEquals(0, ((VarInsnNode) argument).var, method.name + " passes its own tracker to " + target);
    }

    /** The local javac stores the monitor of {@code synchronized (slot)} in, or -1. */
    private static int monitorVariable(MethodNode method, int slot) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn.getOpcode() != Opcodes.MONITORENTER) continue;
            AbstractInsnNode store = previousReal(insn);
            AbstractInsnNode dup = previousReal(store);
            AbstractInsnNode load = previousReal(dup);
            if (store instanceof VarInsnNode s && s.getOpcode() == Opcodes.ASTORE
                    && dup != null && dup.getOpcode() == Opcodes.DUP
                    && load instanceof VarInsnNode l && l.getOpcode() == Opcodes.ALOAD && l.var == slot) {
                return s.var;
            }
        }
        return -1;
    }

    /**
     * The instruction lies in a range whose catch-any handler first releases the given
     * monitor variable: javac's translation of the body of a synchronized block.
     */
    private static boolean insideSynchronized(MethodNode method, AbstractInsnNode instruction, int monitor) {
        int at = instructionIndex(method, instruction);
        for (TryCatchBlockNode block : method.tryCatchBlocks) {
            if (block.type != null || !covers(method, block, at)) continue;
            AbstractInsnNode store = nextReal(block.handler);
            AbstractInsnNode load = nextReal(store);
            AbstractInsnNode exit = nextReal(load);
            if (store != null && store.getOpcode() == Opcodes.ASTORE
                    && load instanceof VarInsnNode local && local.getOpcode() == Opcodes.ALOAD && local.var == monitor
                    && exit != null && exit.getOpcode() == Opcodes.MONITOREXIT) {
                return true;
            }
        }
        return false;
    }

    /** The first instruction that consumes a loaded value: a call's name, or how it escapes. */
    private static String firstUse(AbstractInsnNode load) {
        for (AbstractInsnNode next = nextReal(load); next != null; next = nextReal(next)) {
            if (next instanceof MethodInsnNode call) return call.name;
            switch (next.getOpcode()) {
                case Opcodes.ASTORE, Opcodes.PUTFIELD, Opcodes.PUTSTATIC, Opcodes.AASTORE -> {
                    return "store";
                }
                case Opcodes.ARETURN -> {
                    return "return";
                }
                case Opcodes.INVOKEDYNAMIC -> {
                    return "capture";
                }
                default -> {
                }
            }
        }
        return "none";
    }

    private static boolean mixinTargets(ClassNode type, String internalName) {
        AnnotationNode mixin = annotation(type, "Lorg/spongepowered/asm/mixin/Mixin;");
        if (mixin == null || mixin.values == null) return false;
        for (Object value : mixin.values) {
            if (value instanceof Type target
                    && internalName.equals(target.getInternalName())) return true;
            if (value instanceof List<?> targets) {
                for (Object target : targets) {
                    if (target instanceof Type targetType
                            && internalName.equals(targetType.getInternalName())) return true;
                }
            }
        }
        return false;
    }

    private static boolean annotationValueContains(AnnotationNode annotation,
                                                   String name, String expected) {
        Object value = annotationValue(annotation, name);
        if (expected.equals(value)) return true;
        return value instanceof List<?> values && values.contains(expected);
    }

    private static void assertTrackingConstant(ClassNode access, String name, int value) {
        FieldNode field = field(access, name);
        assertEquals("I", field.desc);
        assertEquals(Integer.valueOf(value), field.value);
        assertTrue((field.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL))
                        == (Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL),
                name + " must remain an inlinable interface state constant");
    }

    private static int referenceCompareCount(MethodNode method) {
        return opcodeCount(method, Opcodes.IF_ACMPEQ)
                + opcodeCount(method, Opcodes.IF_ACMPNE);
    }

    private static AbstractInsnNode realInstructionAt(MethodNode method, int index) {
        return method.instructions.get(index);
    }

    private static boolean hasBranchBetween(MethodNode method, int from, int to) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > from && index < to) {
                if (instruction instanceof JumpInsnNode jump
                        && jump.getOpcode() != Opcodes.GOTO
                        && jump.getOpcode() != Opcodes.JSR) return true;
                if (instruction instanceof TableSwitchInsnNode
                        || instruction instanceof LookupSwitchInsnNode) return true;
            }
            index++;
        }
        return false;
    }
}

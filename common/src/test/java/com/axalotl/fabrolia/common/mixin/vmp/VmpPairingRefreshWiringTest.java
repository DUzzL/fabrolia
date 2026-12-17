package com.axalotl.fabrolia.common.mixin.vmp;

import com.axalotl.fabrolia.common.mixin.utils.MixinCanceller;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.assertMixinTarget;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.atAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.requireAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.uniqueMethod;
import static com.axalotl.fabrolia.common.testsupport.TestSources.occurrences;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** VMP's refresh before the first viewer, and Fabrolia's skip of it inside a staged pairing commit. */
class VmpPairingRefreshWiringTest {

    private static final String VMP_PACKAGE =
            "com/ishland/vmp/mixins/playerwatching/optimize_nearby_entity_tracking_lookups/";
    private static final String VMP_ENTRY = VMP_PACKAGE + "MixinEntityTrackerEntry";
    private static final String VMP_TRACKER = VMP_PACKAGE + "MixinThreadedAnvilChunkStorageEntityTracker";
    private static final String VMP_EXTENSION =
            "com/ishland/vmp/common/playerwatching/EntityTrackerEntryExtension";
    private static final String MIXIN =
            "com/axalotl/fabrolia/common/mixin/vmp/FabroliaVmpPairingRefreshMixin";
    private static final String TRACKING = "com/axalotl/fabrolia/common/regions/IslandEntityTracking";
    private static final String MIXIN_ANNOTATION = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";

    @Test
    void vmpWritesTrackerStateBeforeItsNestedSendChanges() throws Exception {
        ClassNode tracker = readClass(VMP_TRACKER);
        MethodNode before = uniqueMethod(tracker, "beforeStartTracking");
        AnnotationNode inject = requireAnnotation(before, INJECT);
        assertEquals(List.of("updatePlayer(Lnet/minecraft/server/level/ServerPlayer;)V"),
                annotationValue(inject, "method"));
        assertEquals("Ljava/util/Set;add(Ljava/lang/Object;)Z",
                annotationValue(atAnnotation(inject), "target"));
        assertEquals(1, callCount(before, VMP_EXTENSION, "vmp$tickAlways"));

        ClassNode entry = readClass(VMP_ENTRY);
        assertNull(annotationValue(annotation(entry, MIXIN_ANNOTATION), "priority"),
                "VMP merges vmp$tickAlways at the default priority");
        MethodNode tickAlways = uniqueMethod(entry, "vmp$tickAlways");
        int send = callIndex(tickAlways, VMP_ENTRY, "sendChanges");
        int[] writes = {
                fieldIndex(tickAlways, Opcodes.PUTFIELD, VMP_ENTRY, "tickCount"),
                fieldIndex(tickAlways, Opcodes.PUTFIELD, VMP_ENTRY, "teleportDelay"),
                fieldIndex(tickAlways, Opcodes.PUTFIELD, "net/minecraft/world/entity/Entity", "needsSync")};
        assertTrue(send >= 0, "vmp$tickAlways ends in sendChanges");
        for (int write : writes) {
            assertTrue(write >= 0 && write < send,
                    "the state writes precede the nested sendChanges: dropping only that call keeps them");
        }
    }

    @Test
    void fabroliaSkipsTheWholeRefreshInsideItsCommitScope() throws Exception {
        ClassNode mixin = readClass(MIXIN);
        assertMixinTarget(mixin, "Lnet/minecraft/server/level/ServerEntity;");
        assertEquals(1600, annotationValue(annotation(mixin, MIXIN_ANNOTATION), "priority"),
                "only a mixin above VMP's priority may inject into its merged method");
        MethodNode handler = uniqueMethod(mixin, "fabrolia$skipCommittedPairingRefresh");
        AnnotationNode inject = requireAnnotation(handler, INJECT);
        assertEquals(List.of("vmp$tickAlways"), annotationValue(inject, "method"));
        assertEquals("HEAD", annotationValue(atAnnotation(inject), "value"));
        assertEquals(Boolean.TRUE, annotationValue(inject, "cancellable"));
        assertEquals(1, annotationValue(inject, "require"));
        assertEquals(1, callCount(handler, TRACKING, "skipsVmpPairingRefresh"));
        assertEquals(1, callCount(handler,
                "org/spongepowered/asm/mixin/injection/callback/CallbackInfo", "cancel"));
    }

    @Test
    void registrationIsVmpGated() throws Exception {
        String shortName = "vmp.FabroliaVmpPairingRefreshMixin";
        try (InputStream input = getClass().getClassLoader()
                .getResourceAsStream("fabrolia.common.mixins.json")) {
            assertNotNull(input);
            String config = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(1, occurrences(config, "\"" + shortName + "\""));
        }
        String name = "com.axalotl.fabrolia.common.mixin." + shortName;
        List<String> target = List.of("net.minecraft.server.level.ServerEntity");
        assertTrue(new MixinCanceller().shouldCancel(target, name),
                "without VMP there is no vmp$tickAlways to bind");
        MixinCanceller present = new MixinCanceller();
        assertFalse(present.shouldCancel(target, VMP_ENTRY.replace('/', '.')),
                "VMP's own refresh mixin stays active");
        assertFalse(present.shouldCancel(target, name));
    }
}

package com.axalotl.fabrolia.common.mixin.carpet;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.annotationValueNonNull;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.firstNestedAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.hasAnnotation;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.method;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.previousRealOpcode;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClassBytes;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readJarClass;

/** Exact-artifact, wiring and cooldown-model proof for Carpet spear attacks. */
class CarpetPiercingAttackCompatTest {

    private static final String MIXIN =
            "com/axalotl/fabrolia/common/mixin/carpet/CarpetPiercingAttackMixin";
    private static final String HELPER =
            "com/axalotl/fabrolia/common/parallelised/utils/CarpetPiercingAttackCompat";
    private static final String PLAYER = "net/minecraft/server/level/ServerPlayer";
    private static final String PIERCING =
            "net/minecraft/world/item/component/PiercingWeapon";
    private static final String CALLBACK =
            "org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";

    @Test
    void pseudoMixinCancelsAtTheOnePreBranchCarpetFieldRead() throws Exception {
        ClassNode mixin = readClass(MIXIN);
        assertTrue(hasAnnotation(mixin, "Lorg/spongepowered/asm/mixin/Pseudo;"));
        AnnotationNode target = annotation(mixin, "Lorg/spongepowered/asm/mixin/Mixin;");
        assertEquals(List.of("carpet.helpers.EntityPlayerActionPack$ActionType$2"),
                annotationValueNonNull(target, "targets"));
        assertEquals(Boolean.FALSE, annotationValueNonNull(target, "remap"));

        MethodNode handler = method(mixin, "fabrolia$useCanonicalPiercingAttack",
                "(Lnet/minecraft/server/level/ServerPlayer;Ljava/lang/Object;L" + CALLBACK
                        + ";)V");
        AnnotationNode inject = annotation(handler,
                "Lorg/spongepowered/asm/mixin/injection/Inject;");
        assertEquals(List.of("execute(Lnet/minecraft/server/level/ServerPlayer;"
                        + "Lcarpet/helpers/EntityPlayerActionPack$Action;)Z"),
                annotationValueNonNull(inject, "method"));
        assertEquals(Boolean.TRUE, annotationValueNonNull(inject, "cancellable"));
        assertEquals(1, annotationValueNonNull(inject, "require"));
        assertEquals(1, annotationValueNonNull(inject, "allow"));

        AnnotationNode at = firstNestedAnnotation(inject, "at");
        assertEquals("FIELD", annotationValueNonNull(at, "value"));
        assertEquals("Lcarpet/helpers/EntityPlayerActionPack$Action;isContinuous:Z",
                annotationValueNonNull(at, "target"));
        assertEquals(Opcodes.GETFIELD, annotationValueNonNull(at, "opcode"));
        assertEquals(0, annotationValueNonNull(at, "ordinal"));
        assertEquals(Boolean.FALSE, annotationValueNonNull(at, "remap"));
        assertTrue(hasParameterAnnotation(handler, 1,
                "Lorg/spongepowered/asm/mixin/injection/Coerce;"),
                "the absent optional Carpet Action argument must be @Coerce Object");

        assertEquals(1, callCount(handler, HELPER, "tryHandleAttack"));
        assertEquals(1, callCount(handler, CALLBACK, "setReturnValue"));
        assertEquals(0, callCount(handler, PLAYER, "attack"));
    }

    @Test
    void helperIsTheCanonicalSinglePiercingAttackAndHasNoCarpetLinkage() throws Exception {
        byte[] bytes = readClassBytes(HELPER);
        assertFalse(new String(bytes, StandardCharsets.ISO_8859_1)
                        .contains("carpet/helpers/"),
                "the always-loaded helper may not link an optional Carpet class");
        ClassNode helper = readClass(bytes);
        MethodNode attack = method(helper, "tryHandleAttack",
                "(Lnet/minecraft/server/level/ServerPlayer;)Z");
        assertTrue((attack.access & Opcodes.ACC_PUBLIC) != 0);
        assertTrue((attack.access & Opcodes.ACC_STATIC) != 0);

        int hand = callIndex(attack, PLAYER, "getItemInHand");
        int component = fieldIndex(attack, Opcodes.GETSTATIC,
                "net/minecraft/core/component/DataComponents", "PIERCING_WEAPON");
        int activity = callIndex(attack, PLAYER, "resetLastActionTime");
        int gate = callIndex(attack, PLAYER, "cannotAttackWithItem");
        int piercing = callIndex(attack, PIERCING, "attack");
        assertTrue(hand >= 0 && component > hand && activity > component
                        && gate > activity && piercing > gate,
                "piercing attacks must preserve activity, pass the vanilla gate, then attack");
        assertEquals(Opcodes.ICONST_5, previousRealOpcode(attack, gate),
                "the canonical 26.2 piercing grace argument is five ticks");
        assertEquals(1, callCount(attack, PLAYER, "cannotAttackWithItem"));
        assertEquals(1, callCount(attack, PIERCING, "attack"));
        assertEquals(0, callCount(attack, PLAYER, "attack"));
        assertEquals(0, callCount(attack, PLAYER, "swing"));
        assertEquals(0, callCount(attack, PLAYER, "resetAttackStrengthTicker"),
                "a rejected stab must retain its accumulated cooldown");
    }

    @Test
    void exactCarpetArtifactStillHasTheAuditedBrokenEntityArm() throws Exception {
        try (ZipFile zip = AuditedCarpet.open()) {
            ClassNode action = readJarClass(zip,
                    "carpet/helpers/EntityPlayerActionPack$ActionType$2");
            MethodNode execute = method(action, "execute",
                    "(Lnet/minecraft/server/level/ServerPlayer;"
                            + "Lcarpet/helpers/EntityPlayerActionPack$Action;)Z");
            int continuous = fieldIndex(execute, Opcodes.GETFIELD,
                    "carpet/helpers/EntityPlayerActionPack$Action", "isContinuous");
            int playerAttack = callIndex(execute, PLAYER, "attack");
            int swing = callIndex(execute, PLAYER, "swing");
            int resetAttack = callIndex(execute, PLAYER, "resetAttackStrengthTicker");
            int resetActivity = callIndex(execute, PLAYER, "resetLastActionTime");
            assertTrue(continuous >= 0 && playerAttack > continuous && swing > playerAttack
                            && resetAttack > swing && resetActivity > resetAttack,
                    "the exact entity arm changed; re-audit the pre-branch injection seam");
            assertEquals(1, fieldCount(execute, Opcodes.GETFIELD, "carpet/helpers/EntityPlayerActionPack$Action", "isContinuous"));
            assertEquals(1, callCount(execute, PLAYER, "attack"));
            assertEquals(2, callCount(execute, PLAYER, "swing"),
                    "one swing belongs to the entity arm and one to the block arm");
            assertEquals(1, callCount(execute, PLAYER, "resetAttackStrengthTicker"));
            assertEquals(0, callCount(execute, PLAYER, "cannotAttackWithItem"));
            assertEquals(0, callCount(execute, PIERCING, "attack"));
            assertEquals(0, fieldCount(execute, Opcodes.GETSTATIC, "net/minecraft/core/component/DataComponents", "PIERCING_WEAPON"));
        }
    }

    @Test
    void onceIntervalAndContinuousPiercingModesKeepMaturingTheirCooldown() {
        assertEquals(new Outcome(1, 0, 1), simulate(Mode.ONCE, true, 100, 5));
        assertEquals(new Outcome(5, 0, 20), simulate(Mode.INTERVAL, true, 100, 5));
        assertEquals(new Outcome(6, 0, 100), simulate(Mode.CONTINUOUS, true, 100, 5));

        // Non-piercing behavior remains Carpet's exact 26.4 behavior, including its
        // deliberate continuous-entity skip.
        assertEquals(new Outcome(0, 1, 1), simulate(Mode.ONCE, false, 100, 5));
        assertEquals(new Outcome(0, 20, 20), simulate(Mode.INTERVAL, false, 100, 5));
        assertEquals(new Outcome(0, 0, 100), simulate(Mode.CONTINUOUS, false, 100, 5));
    }

    /** MC-free model of the seam: accepted attacks reset, rejected attempts do not. */
    private static Outcome simulate(Mode mode, boolean piercing, int ticks, int interval) {
        int attackTicker = 18;
        int piercingAttacks = 0;
        int playerAttacks = 0;
        int attempts = 0;
        for (int tick = 0; tick < ticks; tick++) {
            boolean attempt = switch (mode) {
                case ONCE -> tick == 0;
                case INTERVAL -> tick % interval == 0;
                case CONTINUOUS -> true;
            };
            if (attempt) {
                attempts++;
                if (piercing) {
                    if (attackTicker >= 18) {
                        piercingAttacks++;
                        attackTicker = 0;
                    }
                } else if (mode != Mode.CONTINUOUS) {
                    playerAttacks++;
                    attackTicker = 0;
                } else {
                    // Carpet reaches its unconditional reset without attacking.
                    attackTicker = 0;
                }
            }
            attackTicker++;
        }
        return new Outcome(piercingAttacks, playerAttacks, attempts);
    }

    private enum Mode { ONCE, INTERVAL, CONTINUOUS }

    private record Outcome(int piercingAttacks, int playerAttacks, int attempts) {
    }

    private static boolean hasParameterAnnotation(MethodNode method, int parameter, String desc) {
        return hasParameterAnnotation(method.visibleParameterAnnotations, parameter, desc)
                || hasParameterAnnotation(method.invisibleParameterAnnotations, parameter, desc);
    }

    private static boolean hasParameterAnnotation(List<AnnotationNode>[] annotations,
                                                  int parameter, String desc) {
        return annotations != null && parameter < annotations.length
                && annotation(annotations[parameter], desc) != null;
    }
}

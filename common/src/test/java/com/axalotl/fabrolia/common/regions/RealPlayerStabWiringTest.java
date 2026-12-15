package com.axalotl.fabrolia.common.regions;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.callIndexAfter;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldCount;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.fieldIndexAfter;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.nextReal;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.opcodeIndexAfter;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.previousReal;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.readClass;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.typeIndex;
import static com.axalotl.fabrolia.common.testsupport.TestAsm.uniqueMethod;

/** Exact 26.3 client-wire and server-body pins for a real-player spear stab. */
class RealPlayerStabWiringTest {

    private static final String PACKET =
            "net/minecraft/network/protocol/game/ServerboundPlayerActionPacket";
    private static final String ACTION = PACKET + "$Action";
    private static final String CLIENT_GAME_MODE =
            "net/minecraft/client/multiplayer/MultiPlayerGameMode";
    private static final String SERVER_LISTENER =
            "net/minecraft/server/network/ServerGamePacketListenerImpl";
    private static final String PIERCING =
            "net/minecraft/world/item/component/PiercingWeapon";

    @Test
    void clientStabWireUsesTheDocumentedDummyPosition() throws Exception {
        MethodNode stab = uniqueMethod(readClass(CLIENT_GAME_MODE), "piercingAttack", "(Lnet/minecraft/world/item/component/SwingAnimation;L" + PIERCING + ";)V");
        int carried = callIndex(stab, CLIENT_GAME_MODE,
                "ensureHasSentCarriedItem", "()V");
        int allocation = typeIndex(stab, Opcodes.NEW, PACKET);
        int action = fieldIndexAfter(stab, Opcodes.GETSTATIC, ACTION, "STAB", allocation);
        int zero = fieldIndexAfter(stab, Opcodes.GETSTATIC,
                "net/minecraft/core/BlockPos", "ZERO", action);
        int down = fieldIndexAfter(stab, Opcodes.GETSTATIC,
                "net/minecraft/core/Direction", "DOWN", zero);
        int construct = callIndexAfter(stab, PACKET, "<init>",
                "(L" + ACTION + ";Lnet/minecraft/core/BlockPos;"
                        + "Lnet/minecraft/core/Direction;)V", down);
        int send = callIndexAfter(stab,
                "net/minecraft/client/multiplayer/ClientPacketListener", "send",
                "(Lnet/minecraft/network/protocol/Packet;)V", construct);
        int localAttack = callIndexAfter(stab,
                "net/minecraft/client/player/LocalPlayer", "onAttack", "()V", send);
        int localPost = callIndexAfter(stab,
                "net/minecraft/client/player/LocalPlayer", "postPiercingAttack", "()V",
                localAttack);
        int sound = callIndexAfter(stab, PIERCING, "makeSound",
                "(Lnet/minecraft/world/entity/Entity;)V", localPost);
        assertTrue(carried >= 0 && allocation > carried && action > allocation
                        && zero > action && down > zero && construct > down && send > construct
                        && localAttack > send && localPost > localAttack && sound > localPost,
                "real-player STAB is a self attack whose wire BlockPos.ZERO is only padding");
        assertEquals(1, fieldCount(stab, Opcodes.GETSTATIC, ACTION, "STAB"));
        assertEquals(1, fieldCount(stab, Opcodes.GETSTATIC,
                "net/minecraft/core/BlockPos", "ZERO"));
        assertEquals(1, callCount(stab, PACKET, "<init>",
                "(L" + ACTION + ";Lnet/minecraft/core/BlockPos;"
                        + "Lnet/minecraft/core/Direction;)V"));
    }

    @Test
    void serverStabCaseIgnoresDummyPositionAndAppliesCanonicalLungeToSource()
            throws Exception {
        ClassNode switchMap = readClass(SERVER_LISTENER + "$1");
        MethodNode initializeSwitch = uniqueMethod(switchMap, "<clinit>", "()V");
        int stabConstant = fieldIndex(initializeSwitch, Opcodes.GETSTATIC, ACTION, "STAB");
        int stabOrdinal = callIndexAfter(initializeSwitch, ACTION, "ordinal", "()I",
                stabConstant);
        AbstractInsnNode caseNumber = nextReal(instructionAt(initializeSwitch, stabOrdinal));
        AbstractInsnNode storeCase = nextReal(caseNumber);
        assertTrue(stabConstant >= 0 && stabOrdinal > stabConstant
                        && caseNumber != null && caseNumber.getOpcode() == Opcodes.ICONST_1
                        && storeCase != null && storeCase.getOpcode() == Opcodes.IASTORE,
                "the synthetic 26.3 switch must continue mapping STAB to case one");

        MethodNode handler = uniqueMethod(readClass(SERVER_LISTENER), "handlePlayerAction", "(L" + PACKET + ";)V");
        int ensure = callIndex(handler,
                "net/minecraft/network/protocol/PacketUtils", "ensureRunningOnSameThread",
                null);
        int loaded = callIndexAfter(handler, SERVER_LISTENER, "hasClientLoaded", "()Z",
                ensure);
        int dummyRead = callIndexAfter(handler, PACKET, "getPos",
                "()Lnet/minecraft/core/BlockPos;", loaded);
        int activity = callIndexAfter(handler,
                "net/minecraft/server/level/ServerPlayer", "resetLastActionTime", "()V",
                dummyRead);
        int actionRead = callIndexAfter(handler, PACKET, "getAction",
                "()L" + ACTION + ";", activity);

        TableSwitchInsnNode actionSwitch = firstTableSwitch(handler);
        assertEquals(1, actionSwitch.min);
        // 26.3 added CHANGE_DESTROY_DIRECTION (ninth action), 26.4 CANCEL_USE_ITEM (tenth).
        assertEquals(10, actionSwitch.max);
        int stabCase = handler.instructions.indexOf(actionSwitch.labels.getFirst());
        int nextCase = handler.instructions.indexOf(actionSwitch.labels.get(1));
        int cooldown = callIndexAfter(handler,
                "net/minecraft/server/level/ServerPlayer", "cannotAttackWithItem",
                "(Lnet/minecraft/world/item/ItemStack;I)Z", stabCase);
        int component = fieldIndexAfter(handler, Opcodes.GETSTATIC,
                "net/minecraft/core/component/DataComponents", "PIERCING_WEAPON", cooldown);
        int componentRead = callIndexAfter(handler, "net/minecraft/world/item/ItemStack", "get",
                "(Lnet/minecraft/core/component/DataComponentType;)Ljava/lang/Object;", component);
        int attack = callIndexAfter(handler, PIERCING, "attack",
                "(Lnet/minecraft/world/entity/LivingEntity;"
                        + "Lnet/minecraft/world/entity/EquipmentSlot;)V", componentRead);
        // 26.4 compiles the switch with one shared return after it: the STAB case
        // ends in a goto to that return (26.3: its own return).
        int stabReturn = opcodeIndexAfter(handler, Opcodes.GOTO, attack);
        AbstractInsnNode stabExit = instructionAt(handler, stabReturn);
        assertTrue(stabExit instanceof JumpInsnNode jump
                        && nextReal(jump.label) != null
                        && nextReal(jump.label).getOpcode() == Opcodes.RETURN,
                "the STAB case must leave the handler without running another case");
        assertTrue(ensure >= 0 && loaded > ensure && dummyRead > loaded
                        && activity > dummyRead && actionRead > activity
                        && stabCase > actionRead && cooldown > stabCase
                        && component > cooldown && componentRead > component
                        && attack > componentRead && stabReturn > attack
                        && stabReturn < nextCase,
                "case-one STAB must run the canonical cooldown/component/Lunge body only");
        assertEquals(0, variableOpcodeCountBetween(handler, Opcodes.ALOAD, 2,
                stabCase, stabReturn),
                "the STAB case must not consume the packet's dummy BlockPos local");

        AbstractInsnNode cooldownTicks = previousReal(instructionAt(handler, cooldown));
        assertNotNull(cooldownTicks);
        assertEquals(Opcodes.ICONST_5, cooldownTicks.getOpcode(),
                "server authority uses the canonical five-tick spear gate");
        AbstractInsnNode slot = previousReal(instructionAt(handler, attack));
        AbstractInsnNode sourcePlayer = previousReal(slot);
        assertTrue(slot instanceof FieldInsnNode equipment
                        && equipment.getOpcode() == Opcodes.GETSTATIC
                        && "net/minecraft/world/entity/EquipmentSlot".equals(equipment.owner)
                        && "MAINHAND".equals(equipment.name)
                        && sourcePlayer instanceof FieldInsnNode player
                        && player.getOpcode() == Opcodes.GETFIELD
                        && SERVER_LISTENER.equals(player.owner)
                        && "player".equals(player.name),
                "PiercingWeapon.attack must target the listener's source player and main hand");
        assertEquals(1, callCount(handler, PIERCING, "attack",
                "(Lnet/minecraft/world/entity/LivingEntity;"
                        + "Lnet/minecraft/world/entity/EquipmentSlot;)V"));
    }

    private static int variableOpcodeCountBetween(MethodNode method, int opcode, int variable,
                                                  int start, int end) {
        int count = 0;
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > start && index < end && instruction instanceof VarInsnNode load
                    && load.getOpcode() == opcode && load.var == variable) count++;
            index++;
        }
        return count;
    }

    private static TableSwitchInsnNode firstTableSwitch(MethodNode method) {
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof TableSwitchInsnNode table) return table;
        }
        throw new AssertionError("missing player-action switch");
    }

    private static AbstractInsnNode instructionAt(MethodNode method, int index) {
        return method.instructions.get(index);
    }
}

package com.axalotl.fabrolia.common.utils;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.Arrays;

/**
 * Whether the composed {@code Entity} names a score holder by the string of the UUID it is filed
 * under. Runs while classes are transformed: it must not name a Minecraft type.
 */
public final class SelectorNameTransform {
    private static final String ENTITY = "net/minecraft/world/entity/Entity";
    private static volatile boolean uuidNames;

    private SelectorNameTransform() {}

    public static void after(ClassNode type, boolean last) {
        if (type.name.equals(ENTITY)) uuidNames = last && nativeNames(type);
    }

    static boolean uuidNames() {
        return uuidNames;
    }

    static boolean nativeNames(ClassNode type) {
        boolean getter = false;
        for (MethodNode method : type.methods) {
            if (!method.name.equals("getScoreboardName") || !method.desc.equals("()Ljava/lang/String;")) continue;
            AbstractInsnNode[] ops = Arrays.stream(method.instructions.toArray())
                    .filter(op -> op.getOpcode() >= 0).toArray(AbstractInsnNode[]::new);
            getter = ops.length == 3 && ops[0] instanceof VarInsnNode load && load.var == 0
                    && load.getOpcode() == Opcodes.ALOAD && ops[1] instanceof FieldInsnNode field
                    && field.getOpcode() == Opcodes.GETFIELD && field.name.equals("stringUUID")
                    && ops[2].getOpcode() == Opcodes.ARETURN;
        }
        return getter;
    }
}

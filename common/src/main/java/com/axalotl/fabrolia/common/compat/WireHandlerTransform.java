package com.axalotl.fabrolia.common.compat;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.List;

/** The two class changes behind {@link ThreadWireHandlers}. */
final class WireHandlerTransform {

    private static final String HANDLER = "alternate/current/wire/WireHandler";
    private static final String CONFIG = "alternate/current/wire/Config";
    private static final String LEVEL = "net/minecraft/server/level/ServerLevel";
    private static final String STORAGE = "net/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess";
    private static final String CONSTRUCTOR = "(L" + LEVEL + ";L" + STORAGE + ";)V";
    private static final String COPY_CONSTRUCTOR = "(L" + LEVEL + ";L" + STORAGE + ";L" + CONFIG + ";)V";

    private WireHandlerTransform() {
    }

    /** {@code getWireHandler()} returns {@code ThreadWireHandlers.forCurrentThread(<its value>)}. */
    static void changeLevel(ClassNode level, List<String> missing) {
        MethodNode getter = method(level, "alternate_current$getWireHandler", "()L" + HANDLER + ";");
        if (getter == null) {
            missing.add("alternate_current$getWireHandler()");
            return;
        }
        for (AbstractInsnNode node : getter.instructions.toArray()) {
            if (node.getOpcode() == Opcodes.ARETURN) {
                InsnList own = new InsnList();
                own.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                        "com/axalotl/fabrolia/common/compat/ThreadWireHandlers", "forCurrentThread",
                        "(Ljava/lang/Object;)Ljava/lang/Object;", false));
                own.add(new TypeInsnNode(Opcodes.CHECKCAST, HANDLER));
                getter.instructions.insertBefore(node, own);
            }
        }
    }

    /**
     * Adds a constructor that takes the configuration instead of reading it from disk, and
     * {@code fabrolia$newThreadHandler()}, which calls it. The new constructor is the mod's
     * own with the two configuration calls replaced, so it sets up whatever else the mod's
     * version sets up.
     */
    static void changeHandler(ClassNode handler, List<String> missing) {
        MethodNode constructor = method(handler, "<init>", CONSTRUCTOR);
        FieldNode level = field(handler, "level", "L" + LEVEL + ";");
        FieldNode config = field(handler, "config", "L" + CONFIG + ";");
        if (constructor == null || constructor.maxLocals != 3 || level == null || config == null) {
            missing.add("constructor for a level");
            return;
        }
        MethodNode copy = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", COPY_CONSTRUCTOR, null, null);
        constructor.accept(copy);
        copy.localVariables = null;
        copy.maxLocals = 4;
        int created = 0;
        int loaded = 0;
        for (AbstractInsnNode node : copy.instructions.toArray()) {
            if (!(node instanceof MethodInsnNode call) || !call.owner.equals(CONFIG)) {
                continue;
            }
            if (call.getOpcode() == Opcodes.INVOKESTATIC && call.name.equals("forLevel")
                    && call.desc.equals("(L" + LEVEL + ";L" + STORAGE + ";)L" + CONFIG + ";")) {
                copy.instructions.insertBefore(call, new InsnNode(Opcodes.POP2));
                copy.instructions.set(call, new VarInsnNode(Opcodes.ALOAD, 3));
                created++;
            } else if (call.name.equals("load") && call.desc.equals("()V")) {
                copy.instructions.set(call, new InsnNode(Opcodes.POP));
                loaded++;
            }
        }
        if (created != 1 || loaded != 1) {
            missing.add("constructor that loads the configuration once");
            return;
        }
        handler.methods.add(copy);

        MethodNode factory = new MethodNode(Opcodes.ACC_PUBLIC, "fabrolia$newThreadHandler",
                "()Ljava/lang/Object;", null, null);
        InsnList body = factory.instructions;
        body.add(new TypeInsnNode(Opcodes.NEW, HANDLER));
        body.add(new InsnNode(Opcodes.DUP));
        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
        body.add(new FieldInsnNode(Opcodes.GETFIELD, HANDLER, level.name, level.desc));
        body.add(new InsnNode(Opcodes.ACONST_NULL));
        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
        body.add(new FieldInsnNode(Opcodes.GETFIELD, HANDLER, config.name, config.desc));
        body.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, HANDLER, "<init>", COPY_CONSTRUCTOR, false));
        body.add(new InsnNode(Opcodes.ARETURN));
        factory.maxStack = 5;
        factory.maxLocals = 1;
        handler.methods.add(factory);
    }

    private static MethodNode method(ClassNode owner, String name, String desc) {
        for (MethodNode method : owner.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return method;
            }
        }
        return null;
    }

    private static FieldNode field(ClassNode owner, String name, String desc) {
        for (FieldNode field : owner.fields) {
            if (field.name.equals(name) && field.desc.equals(desc)) {
                return field;
            }
        }
        return null;
    }
}

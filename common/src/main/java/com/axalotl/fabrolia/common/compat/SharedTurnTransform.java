package com.axalotl.fabrolia.common.compat;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.List;

/** The class change behind {@link SharedTurn}. */
final class SharedTurnTransform {

    private static final String TURN = "com/axalotl/fabrolia/common/compat/SharedTurn";

    private SharedTurnTransform() {
    }

    /**
     * Every method called {@code name} runs between {@code SharedTurn.begin()} and {@code end()}: its body moves to a
     * new method, and a method with the old name calls it.
     *
     * @return the number of such methods
     */
    static int wrap(ClassNode owner, String name) {
        int wrapped = 0;
        for (MethodNode body : List.copyOf(owner.methods)) {
            if (!body.name.equals(name) || (body.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                continue;
            }
            MethodNode caller = new MethodNode(body.access, body.name, body.desc, body.signature,
                    body.exceptions.toArray(String[]::new));
            body.name = "fabrolia$inTurn$" + name;
            body.access = body.access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_FINAL)
                    | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC;
            write(caller, owner, body);
            owner.methods.add(caller);
            wrapped++;
        }
        return wrapped;
    }

    private static void write(MethodNode caller, ClassNode owner, MethodNode body) {
        boolean isStatic = (body.access & Opcodes.ACC_STATIC) != 0;
        LabelNode start = new LabelNode();
        LabelNode end = new LabelNode();
        LabelNode failed = new LabelNode();
        InsnList code = caller.instructions;
        code.add(call("begin"));
        code.add(start);
        int local = 0;
        if (!isStatic) {
            code.add(new VarInsnNode(Opcodes.ALOAD, local++));
        }
        for (Type argument : Type.getArgumentTypes(body.desc)) {
            code.add(new VarInsnNode(argument.getOpcode(Opcodes.ILOAD), local));
            local += argument.getSize();
        }
        code.add(new MethodInsnNode(isStatic ? Opcodes.INVOKESTATIC : Opcodes.INVOKESPECIAL,
                owner.name, body.name, body.desc, (owner.access & Opcodes.ACC_INTERFACE) != 0));
        code.add(end);
        code.add(call("end"));
        Type result = Type.getReturnType(body.desc);
        code.add(new InsnNode(result.getOpcode(Opcodes.IRETURN)));
        code.add(failed);
        code.add(new FrameNode(Opcodes.F_SAME1, 0, null, 1, new Object[]{"java/lang/Throwable"}));
        code.add(call("end"));
        code.add(new InsnNode(Opcodes.ATHROW));
        caller.tryCatchBlocks.add(new TryCatchBlockNode(start, end, failed, null));
        caller.maxLocals = local;
        caller.maxStack = Math.max(local, Math.max(result.getSize(), 1));
    }

    private static MethodInsnNode call(String name) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, TURN, name, "()V", false);
    }
}

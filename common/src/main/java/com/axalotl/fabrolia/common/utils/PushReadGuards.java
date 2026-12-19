package com.axalotl.fabrolia.common.utils;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.Arrays;

/** A broader predicate or observable access in the pruned part of a modded
 * iteration must see the original cursor. Never gate the selector itself. */
public final class PushReadGuards {
    private static final String BOX = "net/minecraft/world/phys/AABB";
    private static final String ENTITY = "net/minecraft/world/entity/Entity";
    private static volatile boolean nativeEntity, section, group, nativeBoxes;

    private PushReadGuards() {}

    public static boolean allowed(boolean lithium) {
        return nativeEntity && nativeBoxes && (lithium ? group : section);
    }

    static void after(ClassNode type, boolean last) {
        switch (type.name) {
            case ENTITY -> nativeEntity = last && observeBounds(type);
            case BOX -> nativeBoxes = last && nativeIntersections(type);
            case "net/minecraft/world/level/entity/EntitySection" -> section = last && type.methods.stream()
                    .anyMatch(m -> m.name.equals("getEntities") && m.desc.equals("(L" + BOX
                            + ";Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/Continuation;")
                            && isBoxLoop(m, "fabrolia$pushCandidates"));
            case "net/caffeinemc/mods/lithium/common/world/WorldHelper" -> group = last && type.methods.stream()
                    .anyMatch(m -> m.name.equals("lambda$getEntitiesOfEntityGroupWithoutDragonPieces$0")
                            && isBoxLoop(m, "fabrolia$pushGroup"));
        }
    }

    /** Only the two native overloads: six final coordinates and strict interval overlap.
     * A pre-Mixin replacement (e.g. tolerant contact) also invalidates the proof. */
    static boolean nativeIntersections(ClassNode type) {
        String[] coordinates = {"minX", "minY", "minZ", "maxX", "maxY", "maxZ"};
        AbstractInsnNode[] args = null, test = null;
        for (MethodNode m : type.methods) {
            if (!m.name.equals("intersects")) continue;
            if (!m.desc.equals("(L" + BOX + ";)Z") && !m.desc.equals("(DDDDDD)Z")) continue;
            if ((m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_SYNCHRONIZED)) != 0 || !m.tryCatchBlocks.isEmpty()) return false;
            if (m.desc.equals("(DDDDDD)Z")) test = instructions(m);
            else args = instructions(m);
        }
        if (args == null || args.length != 15 || test == null || test.length != 34 || !load(args[0], 0)) return false;
        for (int i = 0; i < coordinates.length; i++) {
            String name = coordinates[i];
            if (type.fields.stream().noneMatch(f -> f.name.equals(name) && f.desc.equals("D")
                    && (f.access & (Opcodes.ACC_FINAL | Opcodes.ACC_STATIC)) == Opcodes.ACC_FINAL)) return false;
            if (!load(args[2 * i + 1], 1) || !coordinate(args[2 * i + 2], name)) return false;
            boolean min = (i & 1) == 0;
            int p = i * 5;
            if (!load(test[p], 0) || !coordinate(test[p + 1], coordinates[i / 2 + (min ? 0 : 3)])
                    || !(test[p + 2] instanceof VarInsnNode v) || v.getOpcode() != Opcodes.DLOAD
                    || v.var != 1 + (i & ~1) + (min ? 6 : 0)
                    || test[p + 3].getOpcode() != (min ? Opcodes.DCMPG : Opcodes.DCMPL)
                    || !(test[p + 4] instanceof JumpInsnNode jump) || jump.getOpcode() != (min ? Opcodes.IFGE : Opcodes.IFLE)
                    || target(jump) != test[32]) return false;
        }
        return args[13] instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                && call.owner.equals(BOX) && call.name.equals("intersects") && call.desc.equals("(DDDDDD)Z")
                && args[14].getOpcode() == Opcodes.IRETURN && test[30].getOpcode() == Opcodes.ICONST_1
                && test[31] instanceof JumpInsnNode done && done.getOpcode() == Opcodes.GOTO && target(done) == test[33]
                && test[32].getOpcode() == Opcodes.ICONST_0 && test[33].getOpcode() == Opcodes.IRETURN;
    }

    private static boolean coordinate(AbstractInsnNode op, String name) {
        return op instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD && f.owner.equals(BOX)
                && f.name.equals(name) && f.desc.equals("D");
    }

    /** Attach directly to the confirmed physical store, after argument modifiers.
     * No callback allocation, gap for reentry, or required hook on a replaced setter. */
    static boolean observeBounds(ClassNode type) {
        if (type.fields.stream().noneMatch(f -> f.name.equals("bb") && f.desc.equals("L" + BOX + ";")
                && (f.access & Opcodes.ACC_PRIVATE) != 0)) return false;
        boolean getter = false;
        MethodNode setter = null;
        AbstractInsnNode store = null;
        for (MethodNode m : type.methods) {
            if (m.name.equals("getBoundingBox") && m.desc.equals("()L" + BOX + ";")) {
                var ops = instructions(m);
                getter = (m.access & (Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_FINAL)) == Opcodes.ACC_FINAL
                        && ops.length == 3 && load(ops[0], 0) && boxField(ops[1], Opcodes.GETFIELD)
                        && ops[2].getOpcode() == Opcodes.ARETURN;
            }
            if (m.name.equals("<init>")) continue;
            for (var op : m.instructions) {
                if (!boxField(op, Opcodes.PUTFIELD)) continue;
                if (store != null || !m.name.equals("setBoundingBox") || !m.desc.equals("(L" + BOX + ";)V")
                        || !load(op.getPrevious(), 1) || !load(op.getPrevious().getPrevious(), 0)) return false;
                setter = m;
                store = op;
            }
        }
        if (!getter || store == null) return false;
        var notify = new InsnList();
        notify.add(new VarInsnNode(Opcodes.ALOAD, 0));
        notify.add(new VarInsnNode(Opcodes.ALOAD, 1));
        notify.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/axalotl/fabrolia/common/regions/PushCandidates",
                "moved", "(L" + ENTITY + ";L" + BOX + ";)V", false));
        setter.instructions.insert(store, notify); // same stack depth as PUTFIELD
        return true;
    }

    private static boolean boxField(AbstractInsnNode op, int code) {
        return op instanceof FieldInsnNode f && f.getOpcode() == code && f.owner.equals(ENTITY)
                && f.name.equals("bb") && f.desc.equals("L" + BOX + ";");
    }

    private static boolean load(AbstractInsnNode op, int slot) {
        return op instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == slot;
    }

    private static AbstractInsnNode[] instructions(MethodNode m) {
        return Arrays.stream(m.instructions.toArray()).filter(op -> op.getOpcode() >= 0).toArray(AbstractInsnNode[]::new);
    }

    private static AbstractInsnNode target(JumpInsnNode jump) {
        AbstractInsnNode op = jump.label;
        while (op != null && op.getOpcode() < 0) op = op.getNext();
        return op;
    }

    static boolean isBoxLoop(MethodNode method, String producer) {
        String receiver = (method.access & Opcodes.ACC_STATIC) == 0
                ? "net/minecraft/world/level/entity/EntityAccess" : ENTITY;
        var ops = instructions(method);
        int next = -1;
        for (int i = 0; i < ops.length; i++) {
            if (ops[i] instanceof VarInsnNode v && v.var == 1 && v.getOpcode() != Opcodes.ALOAD) return false;
            if (ops[i] instanceof MethodInsnNode call && call.name.equals("next")
                    && call.owner.equals("java/util/Iterator")) {
                if (next != -1) return false;
                next = i;
            }
        }
        int i = next;
        return i >= 6 && i + 7 < ops.length
                && ops[i - 6] instanceof MethodInsnNode source && source.name.endsWith(producer)
                && source.desc.endsWith(")Ljava/util/Iterator;")
                && ops[i - 5] instanceof VarInsnNode iterator && iterator.getOpcode() == Opcodes.ASTORE
                && load(ops[i - 4], iterator.var) && ops[i - 3] instanceof MethodInsnNode has
                && has.owner.equals("java/util/Iterator") && has.name.equals("hasNext")
                && ops[i - 2].getOpcode() == Opcodes.IFEQ && load(ops[i - 1], iterator.var)
                && ops[i + 1] instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST && cast.desc.equals(receiver)
                && ops[i + 2] instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE
                && load(ops[i + 3], store.var) && ops[i + 4] instanceof MethodInsnNode get
                && get.owner.equals(receiver) && get.name.equals("getBoundingBox") && get.desc.equals("()L" + BOX + ";")
                && load(ops[i + 5], 1) && ops[i + 6] instanceof MethodInsnNode test
                && test.owner.equals(BOX) && test.name.equals("intersects") && test.desc.equals("(L" + BOX + ";)Z")
                && ops[i + 7] instanceof JumpInsnNode miss && miss.getOpcode() == Opcodes.IFEQ
                && target(miss) instanceof JumpInsnNode retry && retry.getOpcode() == Opcodes.GOTO
                && target(retry) == ops[i - 4];
    }
}

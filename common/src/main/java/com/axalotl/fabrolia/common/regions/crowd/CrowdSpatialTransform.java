package com.axalotl.fabrolia.common.regions.crowd;

import java.util.Arrays;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Fail closed unless the final transforms preserve the operations the masks can omit. */
public final class CrowdSpatialTransform implements Opcodes {
    private static final String BOX = "net/minecraft/world/phys/AABB";
    private static final String ENTITY = "net/minecraft/world/entity/Entity";
    private static final String TYPE = "net/minecraft/world/entity/EntityType";
    private static final String TEST = "net/minecraft/world/level/entity/EntityTypeTest";
    /** The anonymous class behind EntityTypeTest.forClass. */
    private static final String CLASS_TEST = TEST + "$1";
    private static final String CLASS_TEST_NAME = CLASS_TEST.replace('/', '.');
    private static final String LOOKUP = "net/minecraft/world/level/entity/EntityLookup";
    private static final String IDS = "it/unimi/dsi/fastutil/ints/Int2ObjectMap";
    private static final String VALUES = "it/unimi/dsi/fastutil/objects/ObjectCollection";
    private static final String CURSOR = "it/unimi/dsi/fastutil/objects/ObjectIterator";
    private static final String ACCESS = "net/minecraft/world/level/entity/EntityAccess";
    private static final String SECTION = "net/minecraft/world/level/entity/EntitySection";
    private static final String STORAGE = "net/minecraft/util/ClassInstanceMultiMap";
    private static final String CONSUMER = "net/minecraft/util/AbortableIterationConsumer";
    private static final String CONTINUATION = "net/minecraft/util/Continuation";
    private static final String ITERATOR = "java/util/Iterator";
    private static final String COLLECTION = "java/util/Collection";
    private static final String CLASS_TYPE = "Ljava/lang/Class;";
    private static final String SPATIAL = "com/axalotl/fabrolia/common/regions/crowd/CrowdSpatial";
    private static final String BOX_TYPE = "L" + BOX + ";";
    private static volatile boolean bounds, intersections, section, classSection, classTest;
    private static volatile boolean immutableType, identityCast, tagAccess, directTypeHolder;

    private CrowdSpatialTransform() {}

    static boolean supported() {
        return bounds && intersections && (section || classSection && classTest);
    }

    /** Both section queries report their pinned iterators to {@link CrowdSpatial#filter}. */
    static boolean queriesHooked() {
        return section && classSection;
    }

    /** True only for the runtime class whose final bytecode was verified. */
    static boolean pureClassTest(Class<?> type) {
        return classTest && type.getName().equals(CLASS_TEST_NAME);
    }

    public static void after(ClassNode type, boolean last) {
        switch (type.name) {
            case ENTITY -> {
                bounds = last && observeBounds(type);
                immutableType = last && nativeTypeGetter(type);
                directTypeHolder = last && nativeTypeHolder(type);
                tagAccess = last && nativeTagAccess(type);
            }
            case TYPE -> identityCast = last && nativeTypeCast(type);
            case LOOKUP -> { if (last) attachLookup(type); }
            case BOX -> intersections = last && nativeIntersections(type);
            case SECTION -> {
                section = last && attachSection(type);
                classSection = last && attachClassSection(type);
            }
            case CLASS_TEST -> classTest = last && nativeClassTest(type);
            default -> { }
        }
    }

    static boolean typePagesSupported() {
        return immutableType && identityCast;
    }

    /** The composed {@code Entity} assigns its tag set only in its constructor and hands it out as is. */
    public static boolean nativeTagAccess() {
        return tagAccess;
    }

    /** Another mod's accessor that writes the tag field, or a changed {@code entityTags()}, fails this. */
    static boolean nativeTagAccess(ClassNode type) {
        int writes = 0;
        boolean getter = false;
        for (MethodNode m : type.methods) {
            for (var op : m.instructions) {
                if (field(op, PUTFIELD, ENTITY, "tags", "Ljava/util/Set;")) {
                    if (!m.name.equals("<init>")) return false;
                    writes++;
                }
            }
            if (m.name.equals("entityTags") && m.desc.equals("()Ljava/util/Set;")) {
                var i = instructions(m);
                getter = i.length == 3 && local(i[0], ALOAD, 0)
                        && field(i[1], GETFIELD, ENTITY, "tags", "Ljava/util/Set;") && i[2].getOpcode() == ARETURN;
            }
        }
        return getter && writes == 1;
    }

    static boolean nativeTypeHolder() {
        return directTypeHolder;
    }

    // Positive type tags use TypedInstance.is, not EntityType.tryCast.
    static boolean nativeTypeHolder(ClassNode type) {
        for (MethodNode m : type.methods) {
            if (!m.name.equals("typeHolder") || !m.desc.equals("()Lnet/minecraft/core/Holder;")) continue;
            var i = instructions(m);
            return (m.access & (ACC_STATIC | ACC_SYNCHRONIZED)) == 0 && m.tryCatchBlocks.isEmpty()
                    && i.length == 4 && local(i[0], ALOAD, 0)
                    && field(i[1], GETFIELD, ENTITY, "type", "L" + TYPE + ";")
                    && call(i[2], INVOKEVIRTUAL, TYPE, "builtInRegistryHolder", "()Lnet/minecraft/core/Holder$Reference;")
                    && i[3].getOpcode() == ARETURN;
        }
        return false;
    }

    static boolean nativeTypeGetter(ClassNode type) {
        if (type.fields.stream().noneMatch(f -> f.name.equals("type") && f.desc.equals("L" + TYPE + ";")
                && (f.access & (ACC_STATIC | ACC_FINAL)) == ACC_FINAL)) return false;
        for (MethodNode m : type.methods) {
            if (!m.name.equals("getType") || !m.desc.equals("()L" + TYPE + ";")) continue;
            var i = instructions(m);
            return (m.access & (ACC_STATIC | ACC_SYNCHRONIZED)) == 0 && m.tryCatchBlocks.isEmpty()
                    && i.length == 3 && local(i[0], ALOAD, 0)
                    && field(i[1], GETFIELD, ENTITY, "type", "L" + TYPE + ";") && i[2].getOpcode() == ARETURN;
        }
        return false;
    }

    static boolean nativeTypeCast(ClassNode type) {
        boolean bridge = false, cast = false;
        String typed = "(L" + ENTITY + ";)L" + ENTITY + ";";
        for (MethodNode m : type.methods) {
            if (!m.name.equals("tryCast")) continue;
            if ((m.access & (ACC_STATIC | ACC_SYNCHRONIZED)) != 0 || !m.tryCatchBlocks.isEmpty()) return false;
            var i = instructions(m);
            if (m.desc.equals("(Ljava/lang/Object;)Ljava/lang/Object;")) {
                bridge = i.length == 5 && local(i[0], ALOAD, 0) && local(i[1], ALOAD, 1)
                        && checkcast(i[2], ENTITY) && call(i[3], INVOKEVIRTUAL, TYPE, "tryCast", typed)
                        && i[4].getOpcode() == ARETURN;
            } else if (m.desc.equals(typed)) {
                cast = i.length == 8 && local(i[0], ALOAD, 1)
                        && call(i[1], INVOKEVIRTUAL, ENTITY, "getType", "()L" + TYPE + ";")
                        && local(i[2], ALOAD, 0) && jump(i[3], IF_ACMPNE, i[6])
                        && local(i[4], ALOAD, 1) && jump(i[5], GOTO, i[7])
                        && i[6].getOpcode() == ACONST_NULL && i[7].getOpcode() == ARETURN;
            }
        }
        return bridge && cast;
    }

    /** Replace only the source of the unmodified global type walk. Mod callbacks,
     * custom filters, the consumer's abort and every positive test stay vanilla. */
    static boolean attachLookup(ClassNode type) {
        for (MethodNode m : type.methods) {
            if (!m.name.equals("getEntities") || !m.desc.equals("(L" + TEST + ";L" + CONSUMER + ";)V")) continue;
            var i = instructions(m);
            if ((m.access & (ACC_STATIC | ACC_SYNCHRONIZED)) != 0 || !m.tryCatchBlocks.isEmpty()
                    || i.length != 27 || !local(i[0], ALOAD, 0) || !field(i[1], GETFIELD, LOOKUP, "byId", "L" + IDS + ";")
                    || !call(i[2], INVOKEINTERFACE, IDS, "values", "()L" + VALUES + ";")
                    || !call(i[3], INVOKEINTERFACE, VALUES, "iterator", "()L" + CURSOR + ";")
                    || !local(i[4], ASTORE, 3) || !local(i[5], ALOAD, 3)
                    || !call(i[6], INVOKEINTERFACE, ITERATOR, "hasNext", "()Z") || !jump(i[7], IFEQ, i[26])
                    || !local(i[8], ALOAD, 3) || !call(i[9], INVOKEINTERFACE, ITERATOR, "next", "()Ljava/lang/Object;")
                    || !checkcast(i[10], ACCESS) || !local(i[11], ASTORE, 4)
                    || !local(i[12], ALOAD, 1) || !local(i[13], ALOAD, 4)
                    || !call(i[14], INVOKEINTERFACE, TEST, "tryCast", "(Ljava/lang/Object;)Ljava/lang/Object;")
                    || !checkcast(i[15], ACCESS) || !local(i[16], ASTORE, 5)
                    || !local(i[17], ALOAD, 5) || !jump(i[18], IFNULL, i[25])
                    || !local(i[19], ALOAD, 2) || !local(i[20], ALOAD, 5)
                    || !call(i[21], INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)L" + CONTINUATION + ";")
                    || !call(i[22], INVOKEVIRTUAL, CONTINUATION, "shouldAbort", "()Z")
                    || !jump(i[23], IFEQ, i[25]) || i[24].getOpcode() != RETURN
                    || !jump(i[25], GOTO, i[5]) || i[26].getOpcode() != RETURN) return false;
            m.instructions.set(i[2], new VarInsnNode(ALOAD, 1));
            m.instructions.set(i[3], new MethodInsnNode(INVOKESTATIC,
                    "com/axalotl/fabrolia/common/regions/crowd/EntityTypePages", "candidates",
                    "(L" + IDS + ";L" + TEST + ";)L" + CURSOR + ";", false));
            return true;
        }
        return false;
    }

    private static boolean checkcast(AbstractInsnNode op, String type) {
        return op instanceof TypeInsnNode t && t.getOpcode() == CHECKCAST && t.desc.equals(type);
    }

    static boolean observeBounds(ClassNode type) {
        if (!type.interfaces.contains(SPATIAL + "$Member") || type.fields.stream().noneMatch(f -> f.name.equals("bb")
                && f.desc.equals(BOX_TYPE) && (f.access & (ACC_PRIVATE | ACC_STATIC)) == ACC_PRIVATE)) return false;
        boolean getter = false;
        MethodNode setter = null;
        FieldInsnNode store = null;
        for (MethodNode m : type.methods) {
            if (m.name.equals("getBoundingBox") && m.desc.equals("()" + BOX_TYPE)) {
                var ops = instructions(m);
                getter = (m.access & (ACC_SYNCHRONIZED | ACC_FINAL | ACC_STATIC)) == ACC_FINAL
                        && m.tryCatchBlocks.isEmpty() && ops.length == 3 && local(ops[0], ALOAD, 0)
                        && field(ops[1], GETFIELD, ENTITY, "bb", BOX_TYPE) && ops[2].getOpcode() == ARETURN;
            }
            if (m.name.equals("<init>")) continue;
            for (var op : m.instructions) {
                if (!field(op, PUTFIELD, ENTITY, "bb", BOX_TYPE)) continue;
                if (store != null || !m.name.equals("setBoundingBox") || !m.desc.equals("(" + BOX_TYPE + ")V")
                        || !local(op.getPrevious(), ALOAD, 1) || !local(op.getPrevious().getPrevious(), ALOAD, 0)) return false;
                setter = m;
                store = (FieldInsnNode) op;
            }
        }
        if (!getter || store == null) return false;
        // Duplicate the actual receiver/value pair, after every argument modifier and before the write.
        var hook = new InsnList();
        hook.add(new InsnNode(DUP2));
        hook.add(new MethodInsnNode(INVOKESTATIC, SPATIAL, "beforeBoundsWrite", "(L" + ENTITY + ";" + BOX_TYPE + ")V", false));
        setter.instructions.insertBefore(store, hook);
        setter.maxStack += 2;
        return true;
    }

    static boolean attachSection(ClassNode type) {
        for (MethodNode m : type.methods) {
            if (!m.name.equals("getEntities") || !m.desc.equals("(" + BOX_TYPE + "L" + CONSUMER + ";)L" + CONTINUATION + ";")) continue;
            var ops = instructions(m);
            if (!nativeWalk(m, ops)) return false;
            hookIterator(m, ops[2], false);
            return true;
        }
        return false;
    }

    /** The class-bucket walk. Its test argument is checked at runtime. */
    static boolean attachClassSection(ClassNode type) {
        for (MethodNode m : type.methods) {
            if (!m.name.equals("getEntities")
                    || !m.desc.equals("(L" + TEST + ";" + BOX_TYPE + "L" + CONSUMER + ";)L" + CONTINUATION + ";")) continue;
            var ops = instructions(m);
            if (!nativeClassWalk(m, ops)) return false;
            hookIterator(m, ops[12], true);
            return true;
        }
        return false;
    }

    private static void hookIterator(MethodNode m, AbstractInsnNode iterator, boolean tested) {
        var hook = new InsnList();
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new VarInsnNode(ALOAD, 0));
        hook.add(new FieldInsnNode(GETFIELD, SECTION, "storage", "L" + STORAGE + ";"));
        hook.add(new VarInsnNode(ALOAD, 1));
        if (tested) hook.add(new VarInsnNode(ALOAD, 2));
        hook.add(new MethodInsnNode(INVOKESTATIC, SPATIAL, "filter", "(L" + ITERATOR + ";L" + SECTION + ";L" + STORAGE
                + (tested ? ";L" + TEST + ";" : ";") + BOX_TYPE + ")L" + ITERATOR + ";", false));
        m.instructions.insert(iterator, hook);
        m.maxStack = Math.max(m.maxStack, tested ? 5 : 4);
    }

    private static boolean nativeClassWalk(MethodNode m, AbstractInsnNode[] i) {
        return (m.access & (ACC_SYNCHRONIZED | ACC_STATIC)) == 0 && m.tryCatchBlocks.isEmpty() && i.length == 43
                && local(i[0], ALOAD, 0) && field(i[1], GETFIELD, SECTION, "storage", "L" + STORAGE + ";")
                && local(i[2], ALOAD, 1) && call(i[3], INVOKEINTERFACE, TEST, "getBaseClass", "()" + CLASS_TYPE)
                && call(i[4], INVOKEVIRTUAL, STORAGE, "find", "(" + CLASS_TYPE + ")L" + COLLECTION + ";")
                && local(i[5], ASTORE, 4) && local(i[6], ALOAD, 4)
                && call(i[7], INVOKEINTERFACE, COLLECTION, "isEmpty", "()Z") && jump(i[8], IFEQ, i[11])
                && field(i[9], GETSTATIC, CONTINUATION, "CONTINUE", "L" + CONTINUATION + ";") && i[10].getOpcode() == ARETURN
                && local(i[11], ALOAD, 4) && call(i[12], INVOKEINTERFACE, COLLECTION, "iterator", "()L" + ITERATOR + ";")
                && local(i[13], ASTORE, 5) && local(i[14], ALOAD, 5)
                && call(i[15], INVOKEINTERFACE, ITERATOR, "hasNext", "()Z") && jump(i[16], IFEQ, i[41])
                && local(i[17], ALOAD, 5) && call(i[18], INVOKEINTERFACE, ITERATOR, "next", "()Ljava/lang/Object;")
                && checkcast(i[19], ACCESS) && local(i[20], ASTORE, 6)
                && local(i[21], ALOAD, 1) && local(i[22], ALOAD, 6)
                && call(i[23], INVOKEINTERFACE, TEST, "tryCast", "(Ljava/lang/Object;)Ljava/lang/Object;")
                && checkcast(i[24], ACCESS) && local(i[25], ASTORE, 7)
                && local(i[26], ALOAD, 7) && jump(i[27], IFNULL, i[40])
                && local(i[28], ALOAD, 6) && call(i[29], INVOKEINTERFACE, ACCESS, "getBoundingBox", "()" + BOX_TYPE)
                && local(i[30], ALOAD, 2) && call(i[31], INVOKEVIRTUAL, BOX, "intersects", "(" + BOX_TYPE + ")Z")
                && jump(i[32], IFEQ, i[40]) && local(i[33], ALOAD, 3) && local(i[34], ALOAD, 7)
                && call(i[35], INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)L" + CONTINUATION + ";")
                && call(i[36], INVOKEVIRTUAL, CONTINUATION, "shouldAbort", "()Z") && jump(i[37], IFEQ, i[40])
                && field(i[38], GETSTATIC, CONTINUATION, "ABORT", "L" + CONTINUATION + ";") && i[39].getOpcode() == ARETURN
                && jump(i[40], GOTO, i[14])
                && field(i[41], GETSTATIC, CONTINUATION, "CONTINUE", "L" + CONTINUATION + ";") && i[42].getOpcode() == ARETURN;
    }

    /** tryCast must be a bare instanceof on the captured class, and getBaseClass must name that class. */
    static boolean nativeClassTest(ClassNode type) {
        boolean cast = false, base = false;
        String captured = null;
        for (var f : type.fields) {
            if ((f.access & ACC_STATIC) != 0) continue;
            if (captured != null || !f.desc.equals(CLASS_TYPE) || (f.access & ACC_FINAL) == 0) return false;
            captured = f.name;
        }
        if (captured == null) return false;
        for (MethodNode m : type.methods) {
            boolean casts = m.name.equals("tryCast");
            if (!casts && !m.name.equals("getBaseClass")) continue;
            if ((m.access & (ACC_STATIC | ACC_SYNCHRONIZED)) != 0 || !m.tryCatchBlocks.isEmpty()) return false;
            var i = instructions(m);
            if (i.length < 3 || !local(i[0], ALOAD, 0) || !field(i[1], GETFIELD, CLASS_TEST, captured, CLASS_TYPE)) return false;
            if (casts) {
                if (!m.desc.equals("(Ljava/lang/Object;)Ljava/lang/Object;") || i.length != 9 || !local(i[2], ALOAD, 1)
                        || !call(i[3], INVOKEVIRTUAL, "java/lang/Class", "isInstance", "(Ljava/lang/Object;)Z")
                        || !jump(i[4], IFEQ, i[7]) || !local(i[5], ALOAD, 1) || !jump(i[6], GOTO, i[8])
                        || i[7].getOpcode() != ACONST_NULL || i[8].getOpcode() != ARETURN) return false;
                cast = true;
            } else {
                if (!m.desc.equals("()" + CLASS_TYPE) || i.length != 3 || i[2].getOpcode() != ARETURN) return false;
                base = true;
            }
        }
        return cast && base;
    }

    private static boolean nativeWalk(MethodNode m, AbstractInsnNode[] i) {
        return (m.access & (ACC_SYNCHRONIZED | ACC_STATIC)) == 0 && m.tryCatchBlocks.isEmpty() && i.length == 26
                && local(i[0], ALOAD, 0) && field(i[1], GETFIELD, SECTION, "storage", "L" + STORAGE + ";")
                && call(i[2], INVOKEVIRTUAL, STORAGE, "iterator", "()L" + ITERATOR + ";")
                && local(i[3], ASTORE, 3) && local(i[4], ALOAD, 3)
                && call(i[5], INVOKEINTERFACE, ITERATOR, "hasNext", "()Z") && jump(i[6], IFEQ, i[24])
                && local(i[7], ALOAD, 3) && call(i[8], INVOKEINTERFACE, ITERATOR, "next", "()Ljava/lang/Object;")
                && i[9] instanceof TypeInsnNode cast && cast.getOpcode() == CHECKCAST && cast.desc.equals(ACCESS)
                && local(i[10], ASTORE, 4) && local(i[11], ALOAD, 4)
                && call(i[12], INVOKEINTERFACE, ACCESS, "getBoundingBox", "()" + BOX_TYPE)
                && local(i[13], ALOAD, 1) && call(i[14], INVOKEVIRTUAL, BOX, "intersects", "(" + BOX_TYPE + ")Z")
                && jump(i[15], IFEQ, i[23]) && local(i[16], ALOAD, 2) && local(i[17], ALOAD, 4)
                && call(i[18], INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)L" + CONTINUATION + ";")
                && call(i[19], INVOKEVIRTUAL, CONTINUATION, "shouldAbort", "()Z") && jump(i[20], IFEQ, i[23])
                && field(i[21], GETSTATIC, CONTINUATION, "ABORT", "L" + CONTINUATION + ";") && i[22].getOpcode() == ARETURN
                && jump(i[23], GOTO, i[4])
                && field(i[24], GETSTATIC, CONTINUATION, "CONTINUE", "L" + CONTINUATION + ";") && i[25].getOpcode() == ARETURN;
    }

    /** Confirm the six final coordinates and strict interval overlap in both overloads. */
    static boolean nativeIntersections(ClassNode type) {
        String[] coordinates = {"minX", "minY", "minZ", "maxX", "maxY", "maxZ"};
        AbstractInsnNode[] args = null, test = null;
        for (MethodNode m : type.methods) {
            if (!m.name.equals("intersects") || !m.desc.equals("(" + BOX_TYPE + ")Z") && !m.desc.equals("(DDDDDD)Z")) continue;
            if ((m.access & (ACC_STATIC | ACC_SYNCHRONIZED)) != 0 || !m.tryCatchBlocks.isEmpty()) return false;
            if (m.desc.equals("(DDDDDD)Z")) test = instructions(m);
            else args = instructions(m);
        }
        if (args == null || args.length != 15 || test == null || test.length != 34 || !local(args[0], ALOAD, 0)) return false;
        for (int i = 0; i < coordinates.length; i++) {
            String name = coordinates[i];
            if (type.fields.stream().noneMatch(f -> f.name.equals(name) && f.desc.equals("D")
                    && (f.access & (ACC_FINAL | ACC_STATIC)) == ACC_FINAL)) return false;
            if (!local(args[2 * i + 1], ALOAD, 1) || !field(args[2 * i + 2], GETFIELD, BOX, name, "D")) return false;
            boolean min = (i & 1) == 0;
            int p = i * 5;
            if (!local(test[p], ALOAD, 0) || !field(test[p + 1], GETFIELD, BOX, coordinates[i / 2 + (min ? 0 : 3)], "D")
                    || !local(test[p + 2], DLOAD, 1 + (i & ~1) + (min ? 6 : 0))
                    || test[p + 3].getOpcode() != (min ? DCMPG : DCMPL)
                    || !jump(test[p + 4], min ? IFGE : IFLE, test[32])) return false;
        }
        return call(args[13], INVOKEVIRTUAL, BOX, "intersects", "(DDDDDD)Z") && args[14].getOpcode() == IRETURN
                && test[30].getOpcode() == ICONST_1 && jump(test[31], GOTO, test[33])
                && test[32].getOpcode() == ICONST_0 && test[33].getOpcode() == IRETURN;
    }

    private static boolean call(AbstractInsnNode op, int code, String owner, String name, String desc) {
        return op instanceof MethodInsnNode m && m.getOpcode() == code && m.owner.equals(owner) && m.name.equals(name) && m.desc.equals(desc);
    }

    private static boolean field(AbstractInsnNode op, int code, String owner, String name, String desc) {
        return op instanceof FieldInsnNode f && f.getOpcode() == code && f.owner.equals(owner) && f.name.equals(name) && f.desc.equals(desc);
    }

    private static boolean local(AbstractInsnNode op, int code, int slot) {
        return op instanceof VarInsnNode v && v.getOpcode() == code && v.var == slot;
    }

    private static boolean jump(AbstractInsnNode op, int code, AbstractInsnNode target) {
        if (!(op instanceof JumpInsnNode j) || j.getOpcode() != code) return false;
        AbstractInsnNode dest = j.label;
        while (dest != null && dest.getOpcode() < 0) dest = dest.getNext();
        return dest == target;
    }

    private static AbstractInsnNode[] instructions(MethodNode m) {
        return Arrays.stream(m.instructions.toArray()).filter(op -> op.getOpcode() >= 0).toArray(AbstractInsnNode[]::new);
    }
}

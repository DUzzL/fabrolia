package com.axalotl.fabrolia.common.testsupport;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Shared ASM bytecode-inspection helpers for common unit tests.
 */
public final class TestAsm {

    private TestAsm() {
    }

    public static byte[] readClassBytes(String internalName) throws IOException {
        try (InputStream in = TestAsm.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            assertNotNull(in, "missing class " + internalName);
            return in.readAllBytes();
        }
    }

    public static byte[] readClassBytes(Class<?> type) throws IOException {
        String resource = "/" + Type.getInternalName(type) + ".class";
        try (InputStream in = type.getResourceAsStream(resource)) {
            assertNotNull(in, "missing class " + resource);
            return in.readAllBytes();
        }
    }

    public static ClassNode readClass(byte[] bytes) {
        return readClass(bytes, 0);
    }

    public static ClassNode readClass(byte[] bytes, int parsingOptions) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, parsingOptions);
        return node;
    }

    public static ClassNode readClass(String internalName) throws IOException {
        return readClass(internalName, 0);
    }

    public static ClassNode readClass(String internalName, int parsingOptions) throws IOException {
        return readClass(readClassBytes(internalName), parsingOptions);
    }

    public static ClassNode readClass(Class<?> type) throws IOException {
        return readClass(type, 0);
    }

    public static ClassNode readClass(Class<?> type, int parsingOptions) throws IOException {
        return readClass(readClassBytes(type), parsingOptions);
    }

    public static ClassNode readResource(String classResource) throws IOException {
        try (InputStream in = TestAsm.class.getResourceAsStream(classResource)) {
            assertNotNull(in, classResource + " must be on the test classpath");
            return readClass(in.readAllBytes(), 0);
        }
    }

    public static ClassNode readJarClass(ZipFile zip, String internalName) throws IOException {
        ZipEntry entry = zip.getEntry(internalName + ".class");
        assertNotNull(entry, "missing class " + internalName);
        try (InputStream in = zip.getInputStream(entry)) {
            return readClass(in.readAllBytes(), 0);
        }
    }

    public static MethodNode method(ClassNode owner, String name) {
        return owner.methods.stream()
                .filter(candidate -> name.equals(candidate.name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing " + owner.name + "." + name));
    }

    public static MethodNode method(ClassNode owner, String name, String desc) {
        return owner.methods.stream()
                .filter(candidate -> name.equals(candidate.name) && desc.equals(candidate.desc))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing " + owner.name + "." + name + desc));
    }

    public static MethodNode uniqueMethod(ClassNode owner, String name) {
        List<MethodNode> matches = owner.methods.stream()
                .filter(candidate -> name.equals(candidate.name))
                .toList();
        assertEquals(1, matches.size(), "expected one " + owner.name + "." + name);
        return matches.getFirst();
    }

    public static MethodNode uniqueMethod(ClassNode owner, String name, String desc) {
        List<MethodNode> matches = owner.methods.stream()
                .filter(candidate -> name.equals(candidate.name)
                        && (desc == null || desc.equals(candidate.desc)))
                .toList();
        assertEquals(1, matches.size(),
                "expected one " + owner.name + "." + name + (desc == null ? "" : desc));
        return matches.getFirst();
    }

    public static FieldNode field(ClassNode owner, String name) {
        return owner.fields.stream()
                .filter(candidate -> name.equals(candidate.name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing field " + owner.name + "." + name));
    }

    public static void assertField(ClassNode owner, String name, String desc) {
        assertEquals(1,
                owner.fields.stream()
                        .filter(candidate -> name.equals(candidate.name) && desc.equals(candidate.desc))
                        .count(),
                "expected one " + owner.name + "." + name + desc);
    }

    public static List<MethodInsnNode> calls(MethodNode method) {
        ArrayList<MethodInsnNode> result = new ArrayList<>();
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call) result.add(call);
        }
        return result;
    }

    public static boolean hasCall(MethodNode method, String owner, String name) {
        return callIndex(method, owner, name) >= 0;
    }

    public static boolean hasCall(ClassNode type, String owner, String name) {
        return type.methods.stream().anyMatch(method -> hasCall(method, owner, name));
    }

    public static boolean hasCall(MethodNode method, String owner, String name, String desc) {
        return callIndex(method, owner, name, desc) >= 0;
    }

    public static int callCount(MethodNode method, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && (owner == null || owner.equals(call.owner))
                    && name.equals(call.name)) {
                count++;
            }
        }
        return count;
    }

    public static int callCount(MethodNode method, Class<?> owner, String name) {
        return callCount(method, Type.getInternalName(owner), name);
    }

    public static int callCount(ClassNode type, String owner, String name) {
        return type.methods.stream().mapToInt(method -> callCount(method, owner, name)).sum();
    }

    public static int callCount(MethodNode method, String owner, String name, String desc) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner)
                    && name.equals(call.name)
                    && desc.equals(call.desc)) {
                count++;
            }
        }
        return count;
    }

    public static int callCountByName(MethodNode method, String name) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && name.equals(call.name)) {
                count++;
            }
        }
        return count;
    }

    public static int callIndex(MethodNode method, String owner, String name) {
        return callIndexAfter(method, owner, name, -1);
    }

    public static int callIndex(MethodNode method, Class<?> owner, String name) {
        return callIndexAfter(method, Type.getInternalName(owner), name, -1);
    }

    public static int callIndex(MethodNode method, String owner, String name, String desc) {
        return callIndexAfter(method, owner, name, desc, -1);
    }

    public static int callIndexAfter(MethodNode method, String owner, String name, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner) && name.equals(call.name)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    public static int callIndexAfter(MethodNode method, String owner, String name,
                                     String desc, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner) && name.equals(call.name)
                    && (desc == null || desc.equals(call.desc))) {
                return index;
            }
            index++;
        }
        return -1;
    }

    public static int callIndexByName(MethodNode method, String name) {
        return callIndexByNameAfter(method, name, -1);
    }

    public static int callIndexByNameAfter(MethodNode method, String name, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && instruction instanceof MethodInsnNode call
                    && name.equals(call.name)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    public static int lastCallIndex(MethodNode method, String owner, String name) {
        int found = -1;
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner) && name.equals(call.name)) {
                found = index;
            }
            index++;
        }
        return found;
    }

    public static int lastCallIndex(MethodNode method, String owner, String name, String desc) {
        int found = -1;
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner) && name.equals(call.name)
                    && desc.equals(call.desc)) {
                found = index;
            }
            index++;
        }
        return found;
    }

    public static List<Integer> callIndices(MethodNode method, String owner, String name) {
        ArrayList<Integer> found = new ArrayList<>();
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner) && name.equals(call.name)) {
                found.add(index);
            }
            index++;
        }
        return found;
    }

    public static List<Integer> callIndices(MethodNode method, String owner,
                                            String name, String desc) {
        ArrayList<Integer> found = new ArrayList<>();
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && owner.equals(call.owner) && name.equals(call.name)
                    && desc.equals(call.desc)) {
                found.add(index);
            }
            index++;
        }
        return found;
    }

    public static int invokedynamicTargetCount(MethodNode method, String owner,
                                               String name, String desc) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (!(instruction instanceof InvokeDynamicInsnNode dynamic)) continue;
            for (Object argument : dynamic.bsmArgs) {
                if (argument instanceof Handle target
                        && owner.equals(target.getOwner())
                        && name.equals(target.getName())
                        && desc.equals(target.getDesc())) {
                    count++;
                }
            }
        }
        return count;
    }

    public static int fieldIndex(MethodNode method, int opcode, String owner, String name) {
        return fieldIndexAfter(method, opcode, owner, name, -1);
    }

    public static int fieldIndex(MethodNode method, int opcode, String owner,
                                 String name, String desc) {
        return fieldIndexAfter(method, opcode, owner, name, desc, -1);
    }

    public static int fieldIndexAfter(MethodNode method, int opcode, String owner,
                                      String name, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && instruction instanceof FieldInsnNode field
                    && field.getOpcode() == opcode
                    && owner.equals(field.owner) && name.equals(field.name)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    public static int fieldIndexAfter(MethodNode method, int opcode, String owner,
                                      String name, String desc, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && instruction instanceof FieldInsnNode field
                    && field.getOpcode() == opcode && owner.equals(field.owner)
                    && name.equals(field.name) && desc.equals(field.desc)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    public static int lastFieldIndex(MethodNode method, int opcode, String owner, String name) {
        int found = -1;
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof FieldInsnNode field && field.getOpcode() == opcode
                    && owner.equals(field.owner) && name.equals(field.name)) {
                found = index;
            }
            index++;
        }
        return found;
    }

    public static int fieldCount(MethodNode method, int opcode, String owner, String name) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof FieldInsnNode field && field.getOpcode() == opcode
                    && owner.equals(field.owner) && name.equals(field.name)) {
                count++;
            }
        }
        return count;
    }

    public static int fieldCount(MethodNode method, int opcode, String owner,
                                 String name, String desc) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof FieldInsnNode field && field.getOpcode() == opcode
                    && owner.equals(field.owner) && name.equals(field.name)
                    && desc.equals(field.desc)) {
                count++;
            }
        }
        return count;
    }

    public static int opcodeCount(MethodNode method, int opcode) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction.getOpcode() == opcode) count++;
        }
        return count;
    }

    public static int opcodeIndex(MethodNode method, int opcode) {
        return opcodeIndexAfter(method, opcode, -1);
    }

    public static int opcodeIndexAfter(MethodNode method, int opcode, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && instruction.getOpcode() == opcode) return index;
            index++;
        }
        return -1;
    }

    public static int lastOpcodeIndex(MethodNode method, int opcode) {
        int found = -1;
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction.getOpcode() == opcode) found = index;
            index++;
        }
        return found;
    }

    public static int typeIndex(MethodNode method, int opcode, String internalName) {
        return typeIndexAfter(method, opcode, internalName, -1);
    }

    public static int typeIndexAfter(MethodNode method, int opcode,
                                     String internalName, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && instruction instanceof TypeInsnNode type
                    && type.getOpcode() == opcode && internalName.equals(type.desc)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    public static int typeCount(MethodNode method, int opcode, String internalName) {
        int count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof TypeInsnNode type
                    && type.getOpcode() == opcode && internalName.equals(type.desc)) {
                count++;
            }
        }
        return count;
    }

    public static int referenceCompareIndexAfter(MethodNode method, int after) {
        int index = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (index > after && (instruction.getOpcode() == Opcodes.IF_ACMPEQ
                    || instruction.getOpcode() == Opcodes.IF_ACMPNE)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    public static AbstractInsnNode previousReal(AbstractInsnNode instruction) {
        if (instruction == null) return null;
        for (AbstractInsnNode previous = instruction.getPrevious(); previous != null;
             previous = previous.getPrevious()) {
            if (previous.getOpcode() >= 0) return previous;
        }
        return null;
    }

    public static AbstractInsnNode nextReal(AbstractInsnNode instruction) {
        if (instruction == null) return null;
        for (AbstractInsnNode next = instruction.getNext(); next != null;
             next = next.getNext()) {
            if (next.getOpcode() >= 0) return next;
        }
        return null;
    }

    public static int previousRealOpcode(MethodNode method, int before) {
        for (int index = before - 1; index >= 0; index--) {
            int opcode = method.instructions.get(index).getOpcode();
            if (opcode >= 0) return opcode;
        }
        return -1;
    }

    public static int instructionIndex(MethodNode method, AbstractInsnNode instruction) {
        int index = method.instructions.indexOf(instruction);
        if (index < 0) throw new AssertionError("instruction is not in " + method.name + method.desc);
        return index;
    }

    public static boolean covers(MethodNode method, TryCatchBlockNode block, int index) {
        return instructionIndex(method, block.start) <= index
                && index < instructionIndex(method, block.end);
    }

    public static boolean coversAny(MethodNode method, int index, String type) {
        return method.tryCatchBlocks.stream()
                .anyMatch(block -> type.equals(block.type) && covers(method, block, index));
    }

    public static AnnotationNode annotation(ClassNode type, String desc) {
        return annotation(type.visibleAnnotations, type.invisibleAnnotations, desc);
    }

    public static AnnotationNode annotation(MethodNode method, String desc) {
        return annotation(method.visibleAnnotations, method.invisibleAnnotations, desc);
    }

    public static AnnotationNode annotation(FieldNode field, String desc) {
        return annotation(field.visibleAnnotations, field.invisibleAnnotations, desc);
    }

    public static AnnotationNode annotation(List<AnnotationNode> annotations, String desc) {
        if (annotations == null) return null;
        for (AnnotationNode candidate : annotations) {
            if (desc.equals(candidate.desc)) return candidate;
        }
        return null;
    }

    public static AnnotationNode annotation(List<AnnotationNode> visible,
                                            List<AnnotationNode> invisible, String desc) {
        AnnotationNode found = annotation(visible, desc);
        return found != null ? found : annotation(invisible, desc);
    }

    public static AnnotationNode requireAnnotation(MethodNode method, String desc) {
        return requireAnnotation(method.visibleAnnotations, method.invisibleAnnotations, desc);
    }

    public static AnnotationNode requireAnnotation(List<AnnotationNode> visible,
                                                   List<AnnotationNode> invisible, String desc) {
        AnnotationNode found = annotation(visible, invisible, desc);
        if (found != null) return found;
        throw new AssertionError("annotation not found: " + desc);
    }

    public static boolean hasAnnotation(ClassNode type, String desc) {
        return annotation(type, desc) != null;
    }

    public static boolean hasAnnotation(List<AnnotationNode> annotations, String desc) {
        return annotation(annotations, desc) != null;
    }

    public static Object annotationValue(AnnotationNode annotation, String key) {
        if (annotation == null || annotation.values == null) return null;
        for (int index = 0; index + 1 < annotation.values.size(); index += 2) {
            if (key.equals(annotation.values.get(index))) {
                return annotation.values.get(index + 1);
            }
        }
        return null;
    }

    public static Object annotationValueNonNull(AnnotationNode annotation, String key) {
        assertNotNull(annotation, "missing annotation carrying " + key);
        return annotationValue(annotation, key);
    }

    public static Map<String, Object> annotationValues(AnnotationNode annotation) {
        HashMap<String, Object> values = new HashMap<>();
        if (annotation.values == null) return values;
        for (int index = 0; index + 1 < annotation.values.size(); index += 2) {
            values.put((String) annotation.values.get(index), annotation.values.get(index + 1));
        }
        return values;
    }

    public static AnnotationNode firstNestedAnnotation(AnnotationNode annotation, String key) {
        Object value = annotationValueNonNull(annotation, key);
        if (value instanceof AnnotationNode nested) return nested;
        if (value instanceof List<?> list && !list.isEmpty()
                && list.getFirst() instanceof AnnotationNode nested) {
            return nested;
        }
        throw new AssertionError("missing nested annotation " + key);
    }

    public static AnnotationNode firstAnnotationValue(AnnotationNode annotation, String key) {
        Object value = annotationValue(annotation, key);
        if (value instanceof AnnotationNode nested) return nested;
        if (value instanceof List<?> list && !list.isEmpty()
                && list.getFirst() instanceof AnnotationNode nested) {
            return nested;
        }
        return null;
    }

    public static AnnotationNode atAnnotation(AnnotationNode injector) {
        Object raw = annotationValue(injector, "at");
        if (raw instanceof AnnotationNode node) return node;
        if (raw instanceof List<?> list && !list.isEmpty()) return (AnnotationNode) list.getFirst();
        throw new AssertionError("missing @At on " + injector.desc);
    }

    public static void assertMixinTarget(ClassNode mixin, String targetDescriptor) {
        AnnotationNode annotation = annotation(mixin, "Lorg/spongepowered/asm/mixin/Mixin;");
        assertNotNull(annotation);
        assertEquals(List.of(Type.getType(targetDescriptor)), annotationValue(annotation, "value"));
    }

    public static List<String> annotationStrings(ClassNode type) {
        ArrayList<String> values = new ArrayList<>();
        collectAnnotations(type.visibleAnnotations, values);
        collectAnnotations(type.invisibleAnnotations, values);
        return values;
    }

    public static List<String> annotationStrings(MethodNode method) {
        ArrayList<String> values = new ArrayList<>();
        collectAnnotations(method.visibleAnnotations, values);
        collectAnnotations(method.invisibleAnnotations, values);
        return values;
    }

    public static List<String> annotationStrings(List<AnnotationNode> annotations) {
        ArrayList<String> values = new ArrayList<>();
        collectAnnotations(annotations, values);
        return values;
    }

    private static void collectAnnotations(List<AnnotationNode> annotations, List<String> out) {
        if (annotations == null) return;
        for (AnnotationNode annotation : annotations) {
            out.add(annotation.desc);
            collectValue(annotation.values, out);
        }
    }

    private static void collectValue(Object value, List<String> out) {
        if (value == null) return;
        if (value instanceof String string) {
            out.add(string);
        } else if (value instanceof AnnotationNode annotation) {
            out.add(annotation.desc);
            collectValue(annotation.values, out);
        } else if (value instanceof List<?> list) {
            for (Object nested : list) collectValue(nested, out);
        }
    }
}

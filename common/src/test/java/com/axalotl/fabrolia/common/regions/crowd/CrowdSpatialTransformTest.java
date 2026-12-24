package com.axalotl.fabrolia.common.regions.crowd;

import java.io.IOException;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CrowdSpatialTransformTest {
    private static final String SECTION = "net/minecraft/world/level/entity/EntitySection";
    private static final String BOX = "net/minecraft/world/phys/AABB";
    private static final String ENTITY = "net/minecraft/world/entity/Entity";

    @Test
    void replacesOnlyTheUnmodifiedUntypedSectionSource() throws IOException {
        var nativeSection = nativeClass(SECTION);
        assertTrue(CrowdSpatialTransform.attachSection(nativeSection));
        var changed = nativeClass(SECTION);
        var walk = changed.methods.stream().filter(m -> m.name.equals("getEntities") && m.desc.startsWith("(L" + BOX + ";"))
                .findFirst().orElseThrow();
        walk.instructions.insert(new InsnNode(Opcodes.NOP));
        assertFalse(CrowdSpatialTransform.attachSection(changed));
        // The class walk is verified on its own, e.g. when Lithium redirects only the untyped one.
        assertTrue(CrowdSpatialTransform.attachClassSection(changed));
    }

    @Test
    void classWalkHookFollowsTheBucketIteratorAndRequiresTheOriginalLoop() throws IOException {
        var hooked = nativeClass(SECTION);
        assertTrue(CrowdSpatialTransform.attachClassSection(hooked));
        var filter = Arrays.stream(classWalk(hooked).instructions.toArray())
                .filter(i -> i instanceof MethodInsnNode m && m.name.equals("filter")).findFirst().orElseThrow();
        var source = filter.getPrevious();
        while (source.getOpcode() == Opcodes.ALOAD || source.getOpcode() == Opcodes.GETFIELD) source = source.getPrevious();
        assertEquals("iterator", assertInstanceOf(MethodInsnNode.class, source).name);
        assertEquals(Opcodes.ASTORE, filter.getNext().getOpcode());

        var changed = nativeClass(SECTION);
        var cast = Arrays.stream(classWalk(changed).instructions.toArray())
                .filter(i -> i instanceof MethodInsnNode m && m.name.equals("tryCast")).findFirst().orElseThrow();
        classWalk(changed).instructions.insertBefore(cast, new InsnNode(Opcodes.NOP));
        assertFalse(CrowdSpatialTransform.attachClassSection(changed));
    }

    @Test
    void onlyThePlainInstanceofTestMayBeOmitted() throws IOException {
        String test = "net/minecraft/world/level/entity/EntityTypeTest$";
        assertTrue(CrowdSpatialTransform.nativeClassTest(nativeClass(test + 1)));
        assertFalse(CrowdSpatialTransform.nativeClassTest(nativeClass(test + 2)), "exact-class test");
        for (String method : new String[]{"tryCast", "getBaseClass"}) {
            var changed = nativeClass(test + 1);
            changed.methods.stream().filter(m -> m.name.equals(method)).findFirst().orElseThrow()
                    .instructions.insert(new InsnNode(Opcodes.NOP));
            assertFalse(CrowdSpatialTransform.nativeClassTest(changed), method);
        }
    }

    @Test
    void globalCandidatesRequirePureTypeReadsAndTheOriginalAbortableWalk() throws IOException {
        var entity = nativeClass(ENTITY);
        assertTrue(CrowdSpatialTransform.nativeTypeGetter(entity));
        assertTrue(CrowdSpatialTransform.nativeTypeHolder(entity));
        entity.methods.stream().filter(m -> m.name.equals("typeHolder")).findFirst().orElseThrow()
                .instructions.insert(new InsnNode(Opcodes.NOP));
        assertFalse(CrowdSpatialTransform.nativeTypeHolder(entity));
        assertTrue(CrowdSpatialTransform.nativeTypeGetter(entity));
        entity.fields.stream().filter(f -> f.name.equals("type")).findFirst().orElseThrow().access &= ~Opcodes.ACC_FINAL;
        assertFalse(CrowdSpatialTransform.nativeTypeGetter(entity));

        var type = nativeClass(ENTITY + "Type");
        assertTrue(CrowdSpatialTransform.nativeTypeCast(type));
        type.methods.stream().filter(m -> m.name.equals("tryCast") && m.desc.contains("java/lang/Object"))
                .findFirst().orElseThrow().access |= Opcodes.ACC_SYNCHRONIZED;
        assertFalse(CrowdSpatialTransform.nativeTypeCast(type));

        String name = "net/minecraft/world/level/entity/EntityLookup";
        assertTrue(CrowdSpatialTransform.attachLookup(nativeClass(name)));
        var hooked = nativeClass(name);
        hooked.methods.stream().filter(m -> m.name.equals("getEntities")).findFirst().orElseThrow()
                .instructions.insert(new InsnNode(Opcodes.NOP));
        assertFalse(CrowdSpatialTransform.attachLookup(hooked));
    }

    @Test
    void rejectsChangedIntersectionSemantics() throws IOException {
        var box = nativeClass(BOX);
        assertTrue(CrowdSpatialTransform.nativeIntersections(box));
        var overlap = box.methods.stream().filter(m -> m.name.equals("intersects") && m.desc.equals("(DDDDDD)Z"))
                .findFirst().orElseThrow();
        var comparison = Arrays.stream(overlap.instructions.toArray()).filter(i -> i.getOpcode() == Opcodes.DCMPG)
                .findFirst().orElseThrow();
        overlap.instructions.set(comparison, new InsnNode(Opcodes.DCMPL));
        assertFalse(CrowdSpatialTransform.nativeIntersections(box));
    }

    @Test
    void placesInvalidationBeforeTheRealStoreAndRefusesAnUnobservedWriter() throws IOException {
        var nativeEntity = nativeClass(ENTITY);
        nativeEntity.interfaces.add(CrowdSpatial.Member.class.getName().replace('.', '/'));
        var setter = nativeEntity.methods.stream().filter(m -> m.name.equals("setBoundingBox")).findFirst().orElseThrow();
        var store = Arrays.stream(setter.instructions.toArray()).filter(i -> i.getOpcode() == Opcodes.PUTFIELD)
                .findFirst().orElseThrow();
        assertTrue(CrowdSpatialTransform.observeBounds(nativeEntity));
        assertEquals("beforeBoundsWrite", assertInstanceOf(MethodInsnNode.class, store.getPrevious()).name);

        var changed = nativeClass(ENTITY);
        changed.interfaces.add(CrowdSpatial.Member.class.getName().replace('.', '/'));
        changed.methods.stream().filter(m -> m.name.equals("getBoundingBox")).findFirst().orElseThrow().instructions
                .insert(new FieldInsnNode(Opcodes.PUTFIELD, ENTITY, "bb", "L" + BOX + ";"));
        assertFalse(CrowdSpatialTransform.observeBounds(changed));
    }

    private static MethodNode classWalk(ClassNode section) {
        return section.methods.stream().filter(m -> m.name.equals("getEntities")
                && m.desc.startsWith("(L" + SECTION.replace("EntitySection", "EntityTypeTest") + ";")).findFirst().orElseThrow();
    }

    private static ClassNode nativeClass(String name) throws IOException {
        try (var in = CrowdSpatialTransformTest.class.getResourceAsStream("/" + name + ".class")) {
            var node = new ClassNode();
            new ClassReader(in).accept(node, 0);
            return node;
        }
    }
}

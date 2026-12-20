package com.axalotl.fabrolia.common.mixin.entity;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-island readers (a Drowned's targeting selector on a far player) iterate an
 * entity's fluid trackers while the owner's tick edits them. The mixin swaps the
 * list for a copy-on-write list; this pins that vanilla uses only operations whose
 * behaviour the swap keeps.
 */
final class EntityFluidInteractionCopyOnWriteTest {

    private static final String OWNER = "net/minecraft/world/entity/EntityFluidInteraction";
    /** List/Iterator calls on fluidTrackers that CopyOnWriteArrayList serves unchanged. */
    private static final Set<String> SAFE = Set.of(
            "java/util/List.iterator", "java/util/List.removeIf", "java/util/List.add",
            "java/util/List.isEmpty", "java/util/Iterator.hasNext", "java/util/Iterator.next");

    @Test
    void vanillaUsesOnlyCopyOnWriteSafeOperationsOnTheTrackers() throws Exception {
        ClassNode cls = new ClassNode();
        try (InputStream in = getClass().getResourceAsStream("/" + OWNER + ".class")) {
            assertNotNull(in, "mapped vanilla EntityFluidInteraction must be on the test classpath");
            new ClassReader(in).accept(cls, 0);
        }
        FieldNode field = cls.fields.stream().filter(f -> f.name.equals("fluidTrackers"))
                .findFirst().orElseThrow(() -> new AssertionError("fluidTrackers is gone: re-audit"));
        assertEquals("Ljava/util/List;", field.desc);

        int reads = 0;
        List<String> unsafe = new ArrayList<>();
        for (MethodNode method : cls.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof FieldInsnNode f && f.owner.equals(OWNER) && f.name.equals("fluidTrackers")
                        && f.getOpcode() == org.objectweb.asm.Opcodes.GETFIELD) {
                    reads++;
                }
                if (insn instanceof MethodInsnNode call
                        && (call.owner.equals("java/util/List") || call.owner.equals("java/util/Iterator")
                        || call.owner.equals("java/util/ListIterator") || call.owner.equals("java/util/ArrayList"))) {
                    String key = call.owner + "." + call.name;
                    // getFluidsToJumpIn builds its own ArrayList result; constructors are not tracker edits.
                    if (!SAFE.contains(key) && !call.name.equals("<init>")) unsafe.add(method.name + ": " + key);
                }
            }
        }
        assertTrue(reads > 0);
        assertEquals(List.of(), unsafe,
                "vanilla now uses a list operation the copy-on-write swap may change: re-audit the mixin");
    }

    @Test
    void aCopyOnWriteReaderNeverSeesATornListWhileTheOwnerEditsIt() throws Exception {
        // The owner's update pattern: removeIf every tick, add on entering a fluid.
        List<Object> trackers = new CopyOnWriteArrayList<>();
        Object water = new Object();
        Object lava = new Object();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread owner = new Thread(() -> {
            for (int i = 0; i < 200_000; i++) {
                trackers.removeIf(t -> true);
                trackers.add(water);
                if ((i & 1) == 0) trackers.add(lava);
            }
        });
        Thread reader = new Thread(() -> {
            try {
                for (int i = 0; i < 200_000; i++) {
                    for (Object tracker : trackers) {
                        if (tracker == null) throw new AssertionError("null tracker slot");
                    }
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        owner.start();
        reader.start();
        owner.join();
        reader.join();
        assertNull(failure.get());
    }

    @Test
    void theMixinSwapsTheListAndIsRegistered() throws Exception {
        String mixin = Files.readString(Path.of(
                "src/main/java/com/axalotl/fabrolia/common/mixin/entity/EntityFluidInteractionMixin.java"));
        assertTrue(mixin.contains("@Mixin(EntityFluidInteraction.class)"));
        assertTrue(mixin.contains("@Inject(method = \"<init>\", at = @At(\"RETURN\"))"));
        assertTrue(mixin.contains("new CopyOnWriteArrayList<>(this.fluidTrackers)"));
        String config = Files.readString(Path.of("src/main/resources/fabrolia.common.mixins.json"));
        assertTrue(config.contains("\"entity.EntityFluidInteractionMixin\""));
    }
}

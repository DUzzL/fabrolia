package com.axalotl.fabrolia.common.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.nio.file.Path;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.objectweb.asm.Opcodes.*;

class FabroliaLithiumTickerTransformTest {
    private static final String WRAPPER = "net/minecraft/world/level/chunk/LevelChunk$RebindableTickingBlockEntityWrapper";
    private static final String PROVIDER = "net/caffeinemc/mods/lithium/mixin/world/block_entity_ticking/sleeping/"
            + "RebindableTickingBlockEntityWrapperMixin";
    private static final String CALLBACK = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
    private static final String MARKER = "com/axalotl/fabrolia/common/regions/LithiumBlockEntityTickTime$Verified";

    @Test
    void acceptsLithium0271() throws Exception {
        ClassNode wrapper = composedWrapper();
        assertTrue(FabroliaLithiumTickerTransform.patchWrapper(wrapper));
        assertTrue(wrapper.interfaces.contains(MARKER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"lithium$stopSleeping", "isRemoved", "getPos"})
    void refusesAChangedMethod(String changed) throws Exception {
        ClassNode wrapper = composedWrapper();
        MethodNode method = method(wrapper, changed);
        if (changed.equals("lithium$stopSleeping")) {
            for (var insn : method.instructions) {
                if (insn.getOpcode() == ICONST_0) {
                    method.instructions.set(insn, new InsnNode(ICONST_1));
                    break;
                }
            }
        } else {
            method.instructions.insertBefore(method.instructions.getLast(), new InsnNode(POP));
            method.instructions.insertBefore(method.instructions.getLast(),
                    new InsnNode(changed.equals("isRemoved") ? ICONST_1 : ACONST_NULL));
        }
        assertFalse(FabroliaLithiumTickerTransform.patchWrapper(wrapper));
        assertFalse(wrapper.interfaces.contains(MARKER));
    }

    private static ClassNode composedWrapper() throws Exception {
        String configured = System.getenv("FABROLIA_LITHIUM_0271_JAR");
        assumeTrue(configured != null && !configured.isBlank(), "set FABROLIA_LITHIUM_0271_JAR to the Lithium 0.27.1 jar");
        ClassNode wrapper = new ClassNode();
        try (var input = FabroliaLithiumTickerTransformTest.class.getResourceAsStream('/' + WRAPPER + ".class")) {
            assertNotNull(input);
            new ClassReader(input).accept(wrapper, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        ClassNode provider = new ClassNode();
        try (var jar = new JarFile(Path.of(configured).toFile());
             var input = jar.getInputStream(jar.getJarEntry(PROVIDER + ".class"))) {
            new ClassReader(input).accept(new ClassRemapper(provider, new SimpleRemapper(PROVIDER, WRAPPER)),
                    ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        wrapper.fields.addAll(provider.fields);
        for (var method : provider.methods) {
            if (!method.name.equals("<init>")) wrapper.methods.add(method);
        }
        wire(wrapper, "tick", "cancelWhenSleeping", true);
        wire(wrapper, "rebind", "wakeUp", false);
        return wrapper;
    }

    /** Compose the two HEAD injections using the provider's actual handler bodies. */
    private static void wire(ClassNode node, String target, String name, boolean cancellable) {
        MethodNode handler = method(node, name);
        handler.name = "handler$fixture$" + name;
        InsnList code = new InsnList();
        code.add(new TypeInsnNode(NEW, CALLBACK));
        code.add(new InsnNode(DUP));
        code.add(new LdcInsnNode(target));
        code.add(new InsnNode(cancellable ? ICONST_1 : ICONST_0));
        code.add(new MethodInsnNode(INVOKESPECIAL, CALLBACK, "<init>", "(Ljava/lang/String;Z)V"));
        code.add(new VarInsnNode(ASTORE, 2));
        code.add(new VarInsnNode(ALOAD, 0));
        if (!cancellable) code.add(new VarInsnNode(ALOAD, 1));
        code.add(new VarInsnNode(ALOAD, 2));
        code.add(new MethodInsnNode(INVOKESPECIAL, node.name, handler.name, handler.desc));
        if (cancellable) {
            LabelNode body = new LabelNode();
            code.add(new VarInsnNode(ALOAD, 2));
            code.add(new MethodInsnNode(INVOKEVIRTUAL, CALLBACK, "isCancelled", "()Z"));
            code.add(new JumpInsnNode(IFEQ, body));
            code.add(new InsnNode(RETURN));
            code.add(body);
        }
        MethodNode entry = method(node, target);
        entry.instructions.insert(code);
        entry.maxLocals = Math.max(entry.maxLocals, 3);
        entry.maxStack = Math.max(entry.maxStack, 4);
    }

    private static MethodNode method(ClassNode node, String name) {
        return node.methods.stream().filter(method -> method.name.equals(name)).findFirst().orElseThrow();
    }
}

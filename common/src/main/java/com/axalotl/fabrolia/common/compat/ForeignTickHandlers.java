package com.axalotl.fabrolia.common.compat;

import org.objectweb.asm.Label;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Other mods inject their work into the tick methods of the server and of a level, the events of Fabric API among
 * them. {@link com.axalotl.fabrolia.common.regions.ForeignMainWork} needs to know when such a handler runs, so each
 * one is called through a method that opens and closes a window around it.
 */
public final class ForeignTickHandlers {

    private static final Map<String, Set<String>> TICK_METHODS = Map.of(
            "net.minecraft.server.MinecraftServer",
            Set.of("processPacketsAndTick", "tickServer", "tickChildren", "tickConnection", "waitUntilNextTick"),
            "net.minecraft.server.level.ServerLevel", Set.of("tick"));

    private static final String MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    private static final String CALLBACK = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String WORK = "com/axalotl/fabrolia/common/regions/ForeignMainWork";
    private static final String BODY = "$body";

    private ForeignTickHandlers() {}

    /** @return the handlers that got a window, by mixin class and name */
    public static List<String> apply(String className, ClassNode target) {
        Set<String> tickMethods = TICK_METHODS.get(className);
        if (tickMethods == null) return List.of();
        Set<String> called = new LinkedHashSet<>();
        for (MethodNode method : target.methods) {
            if (!tickMethods.contains(method.name) || mixinOf(method) != null) continue;
            for (AbstractInsnNode node : method.instructions) {
                if (node instanceof MethodInsnNode call && call.owner.equals(target.name)) called.add(call.name + call.desc);
            }
        }
        List<String> found = new ArrayList<>();
        for (MethodNode method : List.copyOf(target.methods)) {
            String mixin = mixinOf(method);
            if (mixin == null || mixin.startsWith("com.axalotl.fabrolia.") || !called.contains(method.name + method.desc)
                    || !method.desc.contains(CALLBACK) || !method.desc.endsWith(")V")
                    || (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) continue;
            String name = mixin + "." + method.name.substring(method.name.lastIndexOf('$') + 1);
            target.methods.add(caller(target.name, method, name));
            found.add(name);
        }
        return found;
    }

    /** An injected chunk callback could write on a reader and then run twice when its chunk reacts. */
    public static String randomTickHook(ClassNode level) {
        Set<String> calls = new HashSet<>();
        for (MethodNode method : level.methods) {
            if (!method.name.equals("tickChunk")) continue;
            calls.add(method.name + method.desc);
            for (AbstractInsnNode instruction : method.instructions) {
                if (instruction instanceof MethodInsnNode call && call.owner.equals(level.name)
                        && !call.name.equals("tickPrecipitation")) calls.add(call.name + call.desc);
            }
        }
        for (MethodNode method : level.methods) {
            if (!calls.contains(method.name + method.desc)) continue;
            String mixin = mixinOf(method);
            if (mixin != null && !mixin.startsWith("com.axalotl.fabrolia.")
                    && !mixin.startsWith("net.caffeinemc.mods.lithium.mixin.world.chunk_ticking.random_block_ticking.")) {
                return mixin;
            }
        }
        return null;
    }

    /** Takes the place of {@code handler}, which gets another name. */
    private static MethodNode caller(String owner, MethodNode handler, String name) {
        MethodNode caller = new MethodNode(handler.access, handler.name, handler.desc, null, null);
        handler.name += BODY;
        Type[] arguments = Type.getArgumentTypes(handler.desc);
        int window = 1;
        for (Type argument : arguments) window += argument.getSize();
        Label start = new Label();
        Label end = new Label();
        Label failed = new Label();
        caller.visitTryCatchBlock(start, end, failed, "java/lang/Throwable");
        caller.visitVarInsn(Opcodes.ALOAD, 0);
        caller.visitLdcInsn(name);
        caller.visitMethodInsn(Opcodes.INVOKESTATIC, WORK, "enter",
                "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
        caller.visitVarInsn(Opcodes.ASTORE, window);
        caller.visitLabel(start);
        caller.visitVarInsn(Opcodes.ALOAD, 0);
        int slot = 1;
        for (Type argument : arguments) {
            caller.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), slot);
            slot += argument.getSize();
        }
        boolean secret = (handler.access & Opcodes.ACC_PRIVATE) != 0;
        caller.visitMethodInsn(secret ? Opcodes.INVOKESPECIAL : Opcodes.INVOKEVIRTUAL, owner, handler.name, handler.desc, false);
        caller.visitLabel(end);
        caller.visitVarInsn(Opcodes.ALOAD, window);
        caller.visitMethodInsn(Opcodes.INVOKESTATIC, WORK, "exit", "(Ljava/lang/Object;)V", false);
        caller.visitInsn(Opcodes.RETURN);
        caller.visitLabel(failed);
        caller.visitVarInsn(Opcodes.ALOAD, window);
        caller.visitMethodInsn(Opcodes.INVOKESTATIC, WORK, "exitAfter",
                "(Ljava/lang/Throwable;Ljava/lang/Object;)Ljava/lang/RuntimeException;", false);
        caller.visitInsn(Opcodes.ATHROW);
        caller.visitMaxs(Math.max(2, window), window + 1);
        return caller;
    }

    /** The mixin class that brought the method, or null for the target's own. */
    private static String mixinOf(MethodNode method) {
        if (method.visibleAnnotations == null) return null;
        for (AnnotationNode annotation : method.visibleAnnotations) {
            if (!annotation.desc.equals(MERGED) || annotation.values == null) continue;
            for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                if (annotation.values.get(i).equals("mixin")) return (String) annotation.values.get(i + 1);
            }
        }
        return null;
    }
}

package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.regions.LithiumBlockEntityTickTime;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.Arrays;
import java.util.List;

import static org.objectweb.asm.Opcodes.*;

/** Opt in only when the composed wrapper and its position/removal reads are transparent. */
public final class FabroliaLithiumTickerTransform {
    private static final String WRAPPER = "net.minecraft.world.level.chunk.LevelChunk$RebindableTickingBlockEntityWrapper";
    private static final String ANCHOR = "com.axalotl.fabrolia.common.mixin.world.BlockEntityTickerChunkMixin";
    private static final String LITHIUM = "net.caffeinemc.mods.lithium.mixin.world.block_entity_ticking.sleeping.";
    private static final String CLOCK = "com/axalotl/fabrolia/common/regions/LithiumBlockEntityTickTime";
    private static final String ACCESS = "L" + CLOCK + "$Ticker;";
    private static final String POSITION = "()Lnet/minecraft/core/BlockPos;";
    private static volatile boolean foreignWrapper;

    private FabroliaLithiumTickerTransform() {}

    public static void observeTargets(List<String> targets, String mixin) {
        if (targets.contains(WRAPPER) && !mixin.equals(ANCHOR)
                && !mixin.equals(LITHIUM + "RebindableTickingBlockEntityWrapperMixin")
                && !mixin.equals(LITHIUM + "RebindableTickingBlockEntityWrapperAccessor")) {
            foreignWrapper = true;
        }
    }

    public static void apply(ClassNode node, String mixin) {
        if (mixin.equals("com.axalotl.fabrolia.common.mixin.world.BlockEntityTickerRemovalMixin")) {
            if (fieldGetter(node, "isRemoved", "()Z", "Z", IRETURN)
                    && fieldGetter(node, "getBlockPos", POSITION, POSITION.substring(2), ARETURN)) {
                LithiumBlockEntityTickTime.verifiedComponent(1);
            }
        } else if (mixin.equals("com.axalotl.fabrolia.common.mixin.world.BoundBlockEntityTickerChunkMixin")) {
            if (delegateGetter(node, "isRemoved", "()Z", "isRemoved", IRETURN)
                    && delegateGetter(node, "getPos", POSITION, "getBlockPos", ARETURN)) {
                LithiumBlockEntityTickTime.verifiedComponent(2);
            }
        } else if (mixin.equals(ANCHOR) && !foreignWrapper && patchWrapper(node)) {
            LithiumBlockEntityTickTime.verifiedComponent(4);
        }
    }

    static boolean patchWrapper(ClassNode node) {
        if (!delegateGetter(node, "isRemoved", "()Z", "isRemoved", IRETURN)
                || !delegateGetter(node, "getPos", POSITION, "getPos", ARETURN)) return false;
        MethodNode time = method(node, "lithium$getLastTickTime", "()J");
        MethodNode stamp = method(node, "lithium$setLastTickTime", "(J)V");
        MethodNode stop = method(node, "lithium$stopSleeping", "()V");
        var read = ops(time);
        var write = ops(stamp);
        var wake = ops(stop);
        var sleep = ops(method(node, "lithium$startSleeping", "()V"));
        var flag = ops(method(node, "lithium$isSleeping", "()Z"));
        if (!shape(read, ALOAD, GETFIELD, LRETURN) || !shape(write, ALOAD, LLOAD, PUTFIELD, RETURN)
                || !shape(wake, ALOAD, ICONST_0, PUTFIELD, RETURN)
                || !shape(sleep, ALOAD, ICONST_1, PUTFIELD, RETURN)
                || !shape(flag, ALOAD, GETFIELD, IRETURN)
                || !sameField(read.get(1), write.get(2), node.name, "J")
                || !sameField(flag.get(1), wake.get(2), node.name, "Z")
                || !sameField(flag.get(1), sleep.get(2), node.name, "Z")) return false;
        if (!hook(node, "tick", "()V", "cancelWhenSleeping", sleeping ->
                    shape(sleeping, ALOAD, GETFIELD, IFEQ, ALOAD, INVOKEVIRTUAL, RETURN)
                            && sameField(flag.get(1), sleeping.get(1), node.name, "Z")
                            && ((MethodInsnNode) sleeping.get(4)).name.equals("cancel"))
                || !hook(node, "rebind", "(Lnet/minecraft/world/level/block/entity/TickingBlockEntity;)V", "wakeUp", waking ->
                    shape(waking, ALOAD, INVOKEVIRTUAL, IFEQ, ALOAD, INVOKEVIRTUAL, RETURN)
                            && ((MethodInsnNode) waking.get(1)).name.equals("lithium$isSleeping")
                            && ((MethodInsnNode) waking.get(4)).name.equals("lithium$stopSleeping"))) return false;
        var flagRead = (FieldInsnNode) flag.get(1);
        var flagField = node.fields.stream().filter(field -> field.name.equals(flagRead.name)
                && field.desc.equals(flagRead.desc)).findFirst().orElse(null);
        if (flagField == null) return false;
        flagField.access |= ACC_VOLATILE;
        insert(time, read.getLast(), "readVisit", "(J" + ACCESS + ")J");
        insert(stamp, write.getLast(), "explicitVisit", "(" + ACCESS + ")V");
        insert(stop, wake.getLast(), "wake", "(" + ACCESS + ")V");
        node.interfaces.add(CLOCK + "$Verified");
        return true;
    }

    private static boolean hook(ClassNode node, String target, String desc, String handler,
                                java.util.function.Predicate<List<AbstractInsnNode>> check) {
        return ops(method(node, target, desc)).stream().anyMatch(insn -> insn instanceof MethodInsnNode call
                && call.owner.equals(node.name) && call.name.endsWith("$" + handler)
                && check.test(ops(method(node, call.name, call.desc))));
    }

    private static boolean fieldGetter(ClassNode node, String name, String desc, String fieldType, int ret) {
        var code = ops(method(node, name, desc));
        return shape(code, ALOAD, GETFIELD, ret) && ((FieldInsnNode) code.get(1)).desc.equals(fieldType);
    }

    private static boolean delegateGetter(ClassNode node, String name, String desc, String delegate, int ret) {
        var code = ops(method(node, name, desc));
        if (!shape(code, ALOAD, GETFIELD, INVOKEVIRTUAL, ret)
                && !shape(code, ALOAD, GETFIELD, INVOKEINTERFACE, ret)) return false;
        var call = (MethodInsnNode) code.get(2);
        return call.name.equals(delegate) && call.desc.equals(desc);
    }

    private static boolean sameField(AbstractInsnNode lhs, AbstractInsnNode rhs, String owner, String type) {
        var a = (FieldInsnNode) lhs;
        var b = (FieldInsnNode) rhs;
        return a.owner.equals(owner) && a.desc.equals(type) && a.name.equals(b.name)
                && a.owner.equals(b.owner) && a.desc.equals(b.desc);
    }

    private static MethodNode method(ClassNode node, String name, String desc) {
        for (var method : node.methods) if (method.name.equals(name) && method.desc.equals(desc)) return method;
        return null;
    }

    private static List<AbstractInsnNode> ops(MethodNode m) {
        if (m == null || !m.tryCatchBlocks.isEmpty() || (m.access & ACC_SYNCHRONIZED) != 0) return List.of();
        return Arrays.stream(m.instructions.toArray()).filter(i -> i.getOpcode() >= 0).toList();
    }

    private static boolean shape(List<AbstractInsnNode> code, int... opcodes) {
        if (code.size() != opcodes.length) return false;
        for (int i = 0; i < opcodes.length; i++) if (code.get(i).getOpcode() != opcodes[i]) return false;
        return true;
    }

    private static void insert(MethodNode method, AbstractInsnNode ret, String name, String desc) {
        InsnList call = new InsnList();
        call.add(new VarInsnNode(ALOAD, 0));
        call.add(new MethodInsnNode(INVOKESTATIC, CLOCK, name, desc, false));
        method.instructions.insertBefore(ret, call);
        method.maxStack = Math.max(method.maxStack, 3);
    }
}

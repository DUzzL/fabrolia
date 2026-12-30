package com.axalotl.fabrolia.common.compat.mobs;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.*;
import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.Kind.*;
import static org.objectweb.asm.Opcodes.*;

/** Follows local calls and callbacks installed by the mob, not the internals of the game or libraries. */
final class MobClosure {
    private static final Set<String> ROOTS = Set.of("tick", "aiStep", "customServerAiStep", "serverAiStep",
            "baseTick", "rideTick", "registerGoals", "makeBrain", "brainProvider", "getBrain", "doTick",
            "createNavigation", "hurt", "hurtServer", "push", "doPush", "defineSynchedData", "onSyncedDataUpdated",
            "checkDespawn", "startSeenByPlayer", "stopSeenByPlayer", "canUse", "canContinueToUse", "start", "stop");
    private static final Set<String> CONSTANTS = Set.of("Ljava/lang/String;", "Ljava/lang/Class;", "Ljava/lang/Integer;",
            "Ljava/lang/Float;", "Ljava/lang/Double;", "Ljava/lang/Boolean;", "Ljava/lang/Long;", "Ljava/util/UUID;",
            "Lnet/minecraft/network/syncher/EntityDataAccessor;", "Lnet/minecraft/resources/Identifier;",
            "Lnet/minecraft/resources/ResourceKey;", "Lnet/minecraft/tags/TagKey;", "Lnet/minecraft/sounds/SoundEvent;",
            "Lnet/minecraft/world/entity/EntityType;", "Lnet/minecraft/world/phys/Vec3;", "Lnet/minecraft/world/item/Item;",
            "Lnet/minecraft/world/level/block/Block;", "Lnet/minecraft/core/particles/SimpleParticleType;");
    private static final Set<String> COLLECTION_TYPES = Set.of("Map", "HashMap", "Set", "HashSet", "List", "ArrayList",
            "Collection", "LinkedHashMap", "LinkedHashSet", "TreeMap", "TreeSet", "ArrayDeque", "Queue", "Deque");
    private static final Set<String> CHECK = Set.of("get", "contains", "containsKey", "containsValue", "getOrDefault",
            "isEmpty", "size", "peek", "indexOf");
    private static final Set<String> CHANGE = Set.of("put", "putAll", "remove", "add", "addAll", "clear", "set",
            "replace", "putIfAbsent", "compute", "computeIfAbsent", "merge", "offer", "poll", "push", "pop");
    private static final Set<String> MAIN_CALLS = Set.of("performCommand", "performPrefixedCommand", "executeCommand",
            "getCommands", "getChunk", "getChunkSource", "getChunkAt", "getChunkFuture", "getChunkForLighting",
            "getLevel", "getAllLevels", "getServer", "getPlayerList", "getDataStorage", "getSavedData",
            "sendToAll", "sendToAllPlayers", "broadcastAll", "broadcastSystemMessage", "getPlayers", "saveEverything",
            "saveAllChunks", "teleport", "teleportTo", "changeDimension", "addFreshEntity", "addFreshEntityWithPassengers");
    private static final Set<String> MUTATIONS = Set.of("heal", "hurt", "hurtServer", "kill", "discard", "push", "move",
            "knockback", "startRiding", "stopRiding", "ejectPassengers", "igniteForSeconds", "spawnAtLocation", "die",
            "doHurtTarget", "playSound", "playLocalSound", "sendParticles", "explode", "broadcastEntityEvent");
    private record Work(ClassNode owner, MethodNode method) {}
    private final MobAnalysis jar;
    private final ArrayDeque<Work> pending = new ArrayDeque<>();
    private final Set<MethodNode> seen = new HashSet<>();
    private final Set<String> callbacks = new HashSet<>();
    private final Set<Finding> findings = new LinkedHashSet<>();
    private final java.util.Map<String, String> checked = new java.util.LinkedHashMap<>();
    private final Set<String> changed = new HashSet<>();
    private String source;

    MobClosure(MobAnalysis jar) {
        this.jar = jar;
    }

    Verdict inspect(ClassNode mob) throws IOException {
        roots(mob);
        while (!pending.isEmpty()) trace(pending.removeFirst());
        checked.forEach((field, site) -> {
            if (changed.contains(field)) findings.add(jar.finding(CHECK_THEN_ACT, site, field + " read and changed"));
        });
        Kind kind = CLEAN;
        for (Finding finding : findings) {
            Kind next = finding.kind();
            if (kind != CLEAN && kind != next && kind.ordinal() < CHECK_THEN_ACT.ordinal()
                    && next.ordinal() < CHECK_THEN_ACT.ordinal()) kind = CHECK_THEN_ACT;
            if (next.ordinal() > kind.ordinal()) kind = next;
        }
        return new Verdict(kind, List.copyOf(findings));
    }

    private void add(Kind kind, String reason) {
        findings.add(jar.finding(kind, source, reason));
    }

    private void visit(ClassNode node, MethodNode method) {
        if (seen.add(method)) pending.add(new Work(node, method));
    }

    private void roots(ClassNode node) throws IOException {
        while (node != null && callbacks.add(node.name)) {
            source = node.name;
            for (MethodNode method : node.methods) {
                if ((method.access & (ACC_ABSTRACT | ACC_STATIC)) != 0) continue;
                // Bucket pickup is an interaction, not a turn. Explicit calls still follow this method.
                if (method.name.equals("getBucketItemStack") && method.desc.equals("()Lnet/minecraft/world/item/ItemStack;")) continue;
                // Vanilla can dispatch back into overrides, including navigation, tracking and brain callbacks.
                if (ROOTS.contains(method.name) || method.name.equals("<init>")
                        || jar.declaring(node.superName, method.name, method.desc, true) != null) visit(node, method);
            }
            for (String iface : node.interfaces) {
                ClassNode local = jar.own(iface);
                if (local != null) {
                    for (MethodNode method : local.methods) {
                        if ((method.access & (ACC_STATIC | ACC_ABSTRACT)) == 0) visit(local, method);
                    }
                } else if (!iface.startsWith(MINECRAFT) && !iface.startsWith("java/")) {
                    add(UNKNOWN, "external interface " + iface);
                }
            }
            node = jar.own(node.superName);
        }
    }

    private void trace(Work work) throws IOException {
        MethodNode method = work.method();
        source = work.owner().name + "." + method.name + method.desc;
        if ((method.access & (ACC_SYNCHRONIZED | ACC_NATIVE | ACC_ABSTRACT)) != 0) {
            add(UNKNOWN, "synchronised or unresolved body " + method.name);
        }
        Frame<SourceValue>[] frames;
        try {
            frames = new Analyzer<>(new Origins()).analyze(work.owner().name, method);
        } catch (AnalyzerException invalid) {
            add(UNKNOWN, "unresolved stack: " + invalid.getMessage());
            return;
        }
        var instructions = method.instructions;
        for (int i = 0; i < instructions.size(); i++) {
            AbstractInsnNode insn = instructions.get(i);
            var frame = frames[i];
            if (frame == null) continue;
            if (insn instanceof FieldInsnNode f) {
                field(f, frame);
            } else if (insn instanceof MethodInsnNode call) {
                invoke(call, frame);
            } else if (insn instanceof InvokeDynamicInsnNode dynamic) {
                add(UNKNOWN, "invokedynamic " + dynamic.bsm.getOwner() + "." + dynamic.name);
                for (Object arg : dynamic.bsmArgs) {
                    if (arg instanceof Handle h && jar.own(h.getOwner()) != null) {
                        ClassNode owner = jar.own(h.getOwner());
                        MethodNode target = method(owner, h.getName(), h.getDesc());
                        if (target != null) visit(owner, target);
                    }
                }
            } else if (insn instanceof TypeInsnNode t && t.getOpcode() == NEW && jar.own(t.desc) != null) {
                String caller = source;
                roots(jar.own(t.desc));
                source = caller;
            } else if (insn.getOpcode() == MONITORENTER || insn instanceof LdcInsnNode ldc
                    && (ldc.cst instanceof Handle || ldc.cst instanceof ConstantDynamic)) {
                add(UNKNOWN, "monitor or dynamic constant");
            } else if (insn instanceof JumpInsnNode && insn.getOpcode() != GOTO && frame.getStackSize() > 0) {
                for (var origin : top(frame, 0).insns) {
                    if (origin instanceof FieldInsnNode f && f.getOpcode() == GETSTATIC) checked.putIfAbsent(id(f), source);
                }
            }
        }
    }

    private static String id(FieldInsnNode field) {
        return field.owner + "." + field.name;
    }

    private void field(FieldInsnNode f, Frame<SourceValue> frame) throws IOException {
        if (f.getOpcode() == GETFIELD) return;
        if (f.getOpcode() == PUTFIELD) {
            if (!self(top(frame, 1))) add(jar.is(f.owner, ENTITY) || level(f.owner) ? NEEDS_MAIN : UNKNOWN,
                    "write through foreign receiver " + id(f));
            return;
        }
        String key = id(f);
        if (f.getOpcode() == PUTSTATIC) {
            changed.add(key);
            add(f.desc.equals("I") || f.desc.equals("J") ? COUNTERS : UNKNOWN, "write " + key);
            return;
        }
        ClassNode owner = jar.declaring(f.owner, f.name, f.desc, false);
        if (level(f.desc) || f.desc.contains("MinecraftServer;") || f.desc.contains("SavedData;")
                || f.desc.startsWith("L") && jar.is(Type.getType(f.desc).getInternalName(), MINECRAFT + "world/level/saveddata/SavedData")) {
            add(NEEDS_MAIN, "shared world state " + key);
        } else if (owner == null) {
            add(UNKNOWN, "unresolved static " + key);
        } else if (!owner.name.startsWith(MINECRAFT)) {
            FieldNode field = owner.fields.stream().filter(x -> x.name.equals(f.name) && x.desc.equals(f.desc)).findFirst().orElseThrow();
            if ((field.access & ACC_FINAL) != 0 && (f.desc.length() == 1 || CONSTANTS.contains(f.desc))) return;
            if (collection(f.desc)) add(COLLECTIONS, "shared collection " + key);
            else if (f.desc.contains("MutableBlockPos;") || f.desc.startsWith("Lorg/joml/Vector")) {
                add(SCRATCH_ONLY, "mutable scratch " + key);
            } else if (f.desc.equals("I") || f.desc.equals("J")) add(COUNTERS, "shared number " + key);
            else add(UNKNOWN, "mutable static or singleton " + key);
        }
    }

    private static boolean level(String name) {
        return name.contains("/level/Level;") || name.endsWith("/level/Level") || name.contains("/level/ServerLevel");
    }

    private static boolean collection(String descriptor) {
        return descriptor.startsWith("Lit/unimi/dsi/fastutil/") || descriptor.startsWith("Ljava/util/")
                && COLLECTION_TYPES.contains(descriptor.substring(11, descriptor.length() - 1));
    }

    private void invoke(MethodInsnNode call, Frame<SourceValue> frame) throws IOException {
        String owner = call.owner, name = call.name;
        String id = owner + "." + name;
        boolean instance = call.getOpcode() != INVOKESTATIC;
        SourceValue receiver = instance ? top(frame, Type.getArgumentTypes(call.desc).length) : null;
        if (instance) {
            for (var origin : receiver.insns) {
                if (origin instanceof FieldInsnNode f && f.getOpcode() == GETSTATIC && collection(f.desc)) {
                    if (CHECK.contains(name)) checked.putIfAbsent(id(f), source);
                    if (CHANGE.contains(name)) changed.add(id(f));
                }
            }
        }
        if (MAIN_CALLS.contains(name) || owner.startsWith(MINECRAFT + "commands/") || owner.contains("SavedData")
                || owner.contains("ServerPlayNetworking") || owner.contains("PacketDistributor")
                || owner.equals(MINECRAFT + "server/MinecraftServer")) add(NEEDS_MAIN, id);
        if (owner.startsWith("java/lang/reflect/") || owner.startsWith("java/lang/invoke/") || owner.equals("java/lang/Class")
                || owner.startsWith("java/lang/Thread") || owner.startsWith("java/util/concurrent/")
                || owner.equals("java/util/Timer") || name.equals("parallelStream") || name.equals("wait")) {
            add(UNKNOWN, "reflection, thread or executor " + id);
        }
        if (instance && !self(receiver) && !name.equals("<init>") && (jar.is(owner, ENTITY) || level(owner))
                && (MUTATIONS.contains(name) || name.startsWith("set") || name.startsWith("add") || name.startsWith("remove")
                    || name.startsWith("destroy") || name.startsWith("change") || name.startsWith("hurt"))) {
            add(NEEDS_MAIN, "possible foreign write " + id);
        }
        if (call.getOpcode() == INVOKEINTERFACE && (owner.startsWith("java/util/function/") || owner.equals("java/lang/Runnable"))) {
            add(UNKNOWN, "unresolved virtual call " + id);
        }
        if (owner.startsWith(MINECRAFT) || owner.startsWith("java/") || owner.startsWith("[")
                || owner.startsWith("com/google/common/") || owner.startsWith("org/joml/")
                || owner.startsWith("it/unimi/dsi/fastutil/") || owner.startsWith("com/mojang/")) return;
        ClassNode target = jar.declaring(owner, name, call.desc, true);
        if (target == null) {
            add(UNKNOWN, "unresolved call " + id);
            return;
        }
        if (target.name.startsWith(MINECRAFT)) return;
        MethodNode body = method(target, name, call.desc);
        if (instance && call.getOpcode() != INVOKESPECIAL && !self(receiver)
                && (body.access & (ACC_FINAL | ACC_PRIVATE)) == 0 && (target.access & ACC_FINAL) == 0) {
            add(UNKNOWN, "unresolved virtual call " + id);
        }
        visit(target, body);
    }

    private static SourceValue top(Frame<SourceValue> frame, int below) {
        return frame.getStack(frame.getStackSize() - below - 1);
    }

    private static boolean self(SourceValue value) {
        return value.insns.size() == 1 && value.insns.contains(Origins.THIS);
    }

    /** Distinguish this from a parameter even after a cast, temporary, DUP or control-flow merge. */
    private static final class Origins extends SourceInterpreter {
        static final InsnNode THIS = new InsnNode(NOP);
        static final InsnNode OTHER = new InsnNode(NOP);

        Origins() { super(ASM9); }

        @Override public SourceValue newParameterValue(boolean instance, int local, Type type) {
            return new SourceValue(type.getSize(), instance && local == 0 ? THIS : OTHER);
        }

        @Override public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) { return value; }

        @Override public SourceValue unaryOperation(AbstractInsnNode insn, SourceValue value) {
            return insn.getOpcode() == CHECKCAST ? value : super.unaryOperation(insn, value);
        }
    }
}

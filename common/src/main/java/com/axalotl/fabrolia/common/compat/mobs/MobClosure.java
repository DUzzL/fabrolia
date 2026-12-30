package com.axalotl.fabrolia.common.compat.mobs;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.*;
import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.Kind.*;
import static org.objectweb.asm.Opcodes.*;

/** Follow foreign code. Calls into the engine use the same island hooks as a vanilla mob. */
final class MobClosure {
    private static final Set<String> ROOTS = Set.of("tick", "aiStep", "customServerAiStep", "serverAiStep",
            "baseTick", "rideTick", "registerGoals", "makeBrain", "brainProvider", "getBrain", "doTick",
            "createNavigation", "hurt", "hurtServer", "push", "doPush", "defineSynchedData", "onSyncedDataUpdated",
            "checkDespawn", "startSeenByPlayer", "stopSeenByPlayer", "canUse", "canContinueToUse", "start", "stop");
    private static final Set<String> CHECK = Set.of("get", "contains", "containsKey", "containsValue", "getOrDefault",
            "isEmpty", "size", "peek", "indexOf");
    private static final Set<String> CHANGE = Set.of("put", "putAll", "remove", "add", "addAll", "clear", "set",
            "replace", "putIfAbsent", "compute", "computeIfAbsent", "merge", "offer", "poll", "push", "pop",
            "removeIf", "removeAll", "replaceAll", "retainAll", "sort", "addTo", "removeInt", "removeLong");
    private static final Set<String> TICK = Set.of("tick", "aiStep", "customServerAiStep", "serverAiStep",
            "baseTick", "rideTick", "doTick", "checkDespawn", "canUse", "canContinueToUse", "start", "stop");
    private final Set<MethodNode> ticking = new HashSet<>();
    private final MobSavedData data = new MobSavedData();
    private boolean fromTick;
    private record Work(ClassNode owner, MethodNode method) {}
    private final MobAnalysis jar;
    private final ArrayDeque<Work> pending = new ArrayDeque<>();
    private final Map<MethodNode, SourceValue[]> inputs = new HashMap<>();
    private final Set<String> callbacks = new HashSet<>();
    private final Set<Finding> findings = new LinkedHashSet<>();
    private final Map<String, String> checked = new LinkedHashMap<>();
    private final Set<String> changed = new HashSet<>();
    private final Set<String> atomic = new HashSet<>();
    private String source;
    private String caller;
    private String actor;

    MobClosure(MobAnalysis jar) { this.jar = jar; }

    Verdict inspect(ClassNode mob) throws IOException {
        actor = mob.name;
        roots(mob);
        while (!pending.isEmpty()) trace(pending.removeFirst());
        checked.forEach((field, site) -> {
            if (changed.contains(field) || atomic.contains(field)) {
                changed.add(field);
                findings.add(jar.finding(CHECK_THEN_ACT, site, field + " read and changed"));
            }
        });
        Kind kind = CLEAN;
        for (Finding finding : findings) {
            Kind next = finding.kind();
            if (kind != CLEAN && kind != next && kind.ordinal() < CHECK_THEN_ACT.ordinal()
                    && next.ordinal() < CHECK_THEN_ACT.ordinal()) kind = CHECK_THEN_ACT;
            if (next.ordinal() > kind.ordinal()) kind = next;
        }
        return jar.verdict(mob, kind, List.copyOf(findings), changed, data.finish(jar));
    }

    private void add(Kind kind, String reason) { findings.add(jar.finding(kind, source, reason)); }

    // A method can first be reached with a nearby argument and later with a global or UUID-derived one.
    private void visit(ClassNode owner, MethodNode method, Frame<SourceValue> frame, int captured) {
        var args = inputs.get(method);
        boolean enqueue = args == null;
        if ((frame == null ? TICK.contains(method.name) || fromTick && method.name.equals("<init>") : fromTick)
                && ticking.add(method)) enqueue = true;
        if (args == null) {
            args = new SourceValue[method.maxLocals];
            inputs.put(method, args);
        }
        int slot = 0;
        for (int i = 0; i < captured && slot < args.length; i++) {
            var value = top(frame, captured - 1 - i);
            if (Origins.shared(value) || value.insns.contains(Origins.REMOTE)) {
                var previous = args[slot];
                var merged = previous == null ? value : Origins.MERGER.merge(previous, value);
                if (!merged.equals(previous)) {
                    args[slot] = merged;
                    enqueue = true;
                }
            }
            slot += value.size;
        }
        if (enqueue) pending.add(new Work(owner, method));
    }

    private void roots(ClassNode node) throws IOException {
        while (node != null && callbacks.add(node.name)) {
            for (var method : node.methods) {
                if ((method.access & (ACC_ABSTRACT | ACC_STATIC)) != 0) continue;
                // A tracker or loader can call a default implementation without a corresponding class method.
                if ((node.access & ACC_INTERFACE) != 0 || ROOTS.contains(method.name)
                        || method.name.startsWith("method_") || method.name.equals("<init>")
                        || jar.declaring(node.superName, method.name, method.desc, true) != null) visit(node, method, null, 0);
            }
            for (String iface : node.interfaces) {
                if (jar.sameJar(node.name, iface)) roots(jar.own(iface));
            }
            for (String mixin : jar.mixins(node.name)) {
                var contributor = jar.own(mixin);
                if (contributor == null) {
                    findings.add(jar.finding(UNKNOWN, node.name, "missing mixin " + mixin));
                    continue;
                }
                for (var method : contributor.methods) {
                    if ((method.access & ACC_ABSTRACT) == 0 && (method.visibleAnnotations != null
                            || method.invisibleAnnotations != null || ROOTS.contains(method.name))) visit(contributor, method, null, 0);
                }
            }
            node = jar.own(node.superName);
        }
    }

    private void trace(Work work) throws IOException {
        MethodNode method = work.method();
        fromTick = ticking.contains(method);
        caller = work.owner().name;
        source = caller + "." + method.name + method.desc;
        if ((method.access & ACC_NATIVE) != 0) {
            add(UNKNOWN, "native body " + source);
            return;
        }
        Frame<SourceValue>[] frames;
        try {
            frames = new Analyzer<>(new Origins(inputs.get(method))).analyze(caller, method);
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
                if (MobSavedData.lookup(call) && call.getNext() instanceof TypeInsnNode cast
                        && cast.getOpcode() == CHECKCAST && jar.saved(cast.desc)) {
                    data.storage(cast.desc, call);
                    saved(cast.desc, MobSavedData.READ, false);
                }
                int args = Type.getArgumentCount(call.desc) + (call.getOpcode() == INVOKESTATIC ? 0 : 1);
                invoke(call.owner, call.name, call.desc, call.getOpcode(), frame, args);
            } else if (insn instanceof InvokeDynamicInsnNode dynamic) {
                dynamic(dynamic, frame);
            } else if (insn instanceof TypeInsnNode t && t.getOpcode() == NEW && jar.sameJar(caller, t.desc)) {
                roots(jar.own(t.desc));
            } else if (insn instanceof LdcInsnNode ldc && (ldc.cst instanceof Handle || ldc.cst instanceof ConstantDynamic)) {
                add(UNKNOWN, "dynamic handle or constant");
            } else if (insn instanceof JumpInsnNode && insn.getOpcode() != GOTO && frame.getStackSize() > 0) {
                for (var origin : top(frame, 0).insns) {
                    if (origin instanceof FieldInsnNode f && f.getOpcode() == GETSTATIC) checked.putIfAbsent(id(f), source);
                }
            } else if (insn.getOpcode() >= IASTORE && insn.getOpcode() <= SASTORE) {
                sharedWrite(top(frame, 2), "array store");
            }
        }
    }

    private void dynamic(InvokeDynamicInsnNode dynamic, Frame<SourceValue> frame) throws IOException {
        String bootstrap = dynamic.bsm.getOwner();
        if (bootstrap.equals("java/lang/invoke/StringConcatFactory")) return;
        if (!bootstrap.equals("java/lang/invoke/LambdaMetafactory") && !bootstrap.equals("java/lang/runtime/ObjectMethods")) {
            add(UNKNOWN, "dynamic bootstrap " + bootstrap);
            return;
        }
        int captured = Type.getArgumentCount(dynamic.desc);
        for (Object arg : dynamic.bsmArgs) {
            if (!(arg instanceof Handle h)) continue;
            int opcode = switch (h.getTag()) {
                case H_INVOKESTATIC -> INVOKESTATIC;
                case H_INVOKEINTERFACE -> INVOKEINTERFACE;
                case H_INVOKEVIRTUAL -> INVOKEVIRTUAL;
                case H_INVOKESPECIAL, H_NEWINVOKESPECIAL -> INVOKESPECIAL;
                default -> 0; // record component field handles are reads
            };
            if (opcode != 0) invoke(h.getOwner(), h.getName(), h.getDesc(), opcode, frame, captured);
        }
    }

    private static String id(FieldInsnNode field) { return field.owner + "." + field.name; }

    private void field(FieldInsnNode f, Frame<SourceValue> frame) throws IOException {
        if (jar.saved(f.owner) && (f.getOpcode() == GETFIELD || f.getOpcode() == PUTFIELD)) {
            saved(f.owner, f.getOpcode() == PUTFIELD ? MobSavedData.WRITE : MobSavedData.READ, false);
        }
        if (f.getOpcode() == PUTFIELD) sharedWrite(top(frame, 1), "field " + id(f));
        if (f.owner.startsWith(MINECRAFT) || f.getOpcode() == GETFIELD) return;
        ClassNode owner = jar.declaring(f.owner, f.name, f.desc, false);
        if (owner == null || owner.name.startsWith(MINECRAFT)) return;
        String key = id(f);
        if (f.getOpcode() == PUTFIELD) {
            var receiver = top(frame, 1);
            if (jar.is(owner.name, ENTITY) && (Origins.shared(receiver) || receiver.insns.contains(Origins.REMOTE))) {
                add(NEEDS_MAIN, "remote entity field " + key);
            }
        } else if (f.getOpcode() == PUTSTATIC) {
            changed.add(key);
            add(f.desc.equals("I") || f.desc.equals("J") ? COUNTERS : CHECK_THEN_ACT, "write " + key);
        } else if (f.desc.startsWith("L")) {
            String type = Type.getType(f.desc).getInternalName();
            if (jar.is(type, MINECRAFT + "world/level/Level") || jar.is(type, MINECRAFT + "server/MinecraftServer")
                    || jar.is(type, SAVED)) add(NEEDS_MAIN, "shared world state " + key);
        }
    }

    private void sharedWrite(SourceValue receiver, String operation) {
        for (var origin : receiver.insns) {
            if (!(origin instanceof FieldInsnNode f) || f.owner.startsWith(MINECRAFT)) continue;
            if (f.getOpcode() == GETFIELD && jar.saved(f.owner)) saved(f.owner, MobSavedData.WRITE, false);
            if (f.getOpcode() != GETSTATIC) continue;
            String field = id(f);
            if (operation.equals("java/util/Map.computeIfAbsent") && jar.concurrentContainer(f, "java/util/concurrent/ConcurrentHashMap")
                    || operation.equals("java/util/Queue.add") && jar.concurrentContainer(f, "java/util/concurrent/ConcurrentLinkedQueue")) {
                atomic.add(field);
                continue;
            }
            changed.add(field);
            Kind kind = f.desc.contains("MutableBlockPos;") || f.desc.startsWith("Lorg/joml/Vector") ? SCRATCH_ONLY
                    : f.desc.startsWith("Ljava/util/") || f.desc.startsWith("Lit/unimi/dsi/fastutil/") ? COLLECTIONS : CHECK_THEN_ACT;
            add(kind, field + " via " + operation);
        }
    }

    private void saved(String owner, int access, boolean externalDirty) {
        data.note(owner, access, fromTick, externalDirty);
        add(NEEDS_MAIN, "mod SavedData " + owner);
    }

    private void invoke(String owner, String name, String desc, int opcode, Frame<SourceValue> frame, int captured) throws IOException {
        String id = owner + "." + name;
        boolean instance = opcode != INVOKESTATIC;
        SourceValue receiver = instance && captured > 0 ? top(frame, captured - 1) : null;
        if (receiver != null) {
            if (CHECK.contains(name)) {
                for (var origin : receiver.insns) {
                    if (origin instanceof FieldInsnNode f && f.getOpcode() == GETSTATIC) checked.putIfAbsent(id(f), source);
                }
            }
            if (owner.startsWith("java/util/") || owner.startsWith("it/unimi/dsi/fastutil/")
                    || owner.startsWith("org/joml/") || owner.contains("MutableBlockPos") || owner.endsWith("RandomSource")) {
                // WeakHashMap reads also expunge dead entries and mutate the table.
                if (owner.equals("java/util/WeakHashMap") || CHANGE.contains(name)
                        || name.startsWith("set") || name.startsWith("compute")
                        || name.startsWith("next") && owner.contains("Random")
                        || name.startsWith("increment") || name.startsWith("decrement")) sharedWrite(receiver, id);
            }
        }
        String dataOwner = owner.equals(SAVED) && jar.saved(caller) ? caller : owner;
        if (jar.saved(dataOwner)) {
            boolean dirty = name.equals("setDirty");
            saved(dataOwner, dirty ? MobSavedData.DIRTY : MobSavedData.READ, dirty && !caller.equals(dataOwner));
        }
        if (owner.startsWith(MINECRAFT)) {
            // Server lifecycle, command dispatch and registry mutation are not ordinary world effects.
            if (name.equals("performCommand") || name.equals("performPrefixedCommand") || name.equals("executeCommand")
                    || name.equals("saveEverything") || name.equals("saveAllChunks") || name.equals("halt") || name.equals("stopServer")
                    || owner.contains("Registry") && name.startsWith("register")
                    || owner.contains("MinecraftServer") && (name.startsWith("submit") || name.startsWith("execute"))) add(NEEDS_MAIN, id);
            return;
        }
        if (owner.startsWith("java/lang/reflect/") || owner.startsWith("java/lang/invoke/")
                || owner.equals("java/lang/Class") && (name.equals("forName") || name.startsWith("getDeclared")
                    || name.startsWith("getMethod") || name.startsWith("getField") || name.equals("newInstance"))
                || owner.startsWith("javax/script/") || owner.startsWith("org/graalvm/polyglot/")) {
            add(UNKNOWN, "reflection, handle or script " + id);
            return;
        }
        if (owner.startsWith("java/lang/Thread") && (name.equals("<init>") || name.equals("start") || name.equals("join"))
                || owner.startsWith("java/util/concurrent/") && (owner.contains("Executor") || owner.contains("ForkJoin")
                    || owner.contains("Future") && (name.equals("get") || name.equals("join") || name.endsWith("Async")))
                || owner.equals("java/util/Timer") || name.equals("parallelStream") || name.equals("wait")) {
            add(NEEDS_MAIN, "thread, executor or wait " + id);
            return;
        }
        if (owner.startsWith("java/") || owner.startsWith("[") || owner.startsWith("com/mojang/")
                || owner.startsWith("kotlin/") || owner.startsWith("kotlinx/")
                || owner.startsWith("org/slf4j/") || owner.startsWith("org/apache/logging/")) return;
        if (!jar.sameJar(caller, owner) && !callbacks.contains(owner)) {
            if (jar.lookup(owner) == null && owner.startsWith(caller.substring(0, caller.lastIndexOf('/') + 1))) {
                add(UNKNOWN, "missing helper " + id);
            }
            return;
        }
        boolean virtual = opcode == INVOKEVIRTUAL || opcode == INVOKEINTERFACE;
        boolean exact = virtual && receiver != null && receiver.insns.size() == 1 && receiver.insns.contains(Origins.THIS)
                && jar.is(actor, caller) && jar.is(actor, owner);
        var target = jar.declaring(exact ? actor : owner, name, desc, true);
        if (target != null && target.name.startsWith(MINECRAFT)) return;
        if (target != null) {
            target = jar.own(target.name);
            var method = method(target, name, desc);
            if ((method.access & ACC_ABSTRACT) == 0) visit(target, method, frame, captured);
            if (exact || !virtual || (method.access & (ACC_FINAL | ACC_PRIVATE)) != 0 || (target.access & ACC_FINAL) != 0) return;
        }
        if (virtual) {
            var implementations = jar.implementations(owner, name, desc);
            if (implementations.size() > 20) {
                add(UNKNOWN, "more than 20 virtual targets " + id);
            } else {
                for (var impl : implementations) visit(impl, method(impl, name, desc), frame, captured);
            }
        }
    }

    private static SourceValue top(Frame<SourceValue> frame, int below) {
        return frame.getStack(frame.getStackSize() - below - 1);
    }

    /** Tags survive temporaries, casts, captured arguments and control-flow joins. */
    private final class Origins extends SourceInterpreter {
        static final InsnNode THIS = new InsnNode(NOP);
        static final InsnNode REMOTE = new InsnNode(NOP);
        static final SourceInterpreter MERGER = new SourceInterpreter();
        final SourceValue[] args;

        Origins(SourceValue[] args) { super(ASM9); this.args = args; }

        static boolean shared(SourceValue value) {
            for (var origin : value.insns) if (origin.getOpcode() == GETSTATIC) return true;
            return false;
        }

        @Override public SourceValue newParameterValue(boolean instance, int local, Type type) {
            if (args[local] != null) return args[local];
            return instance && local == 0 ? new SourceValue(1, THIS) : new SourceValue(type.getSize());
        }

        @Override public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) { return value; }

        @Override public SourceValue unaryOperation(AbstractInsnNode insn, SourceValue value) {
            if (insn.getOpcode() == CHECKCAST) return value;
            if (insn instanceof FieldInsnNode data && data.getOpcode() == GETFIELD && jar.saved(data.owner)) {
                var origin = super.unaryOperation(insn, value);
                return value.insns.contains(REMOTE) && origin.getSize() == 1 ? MERGER.merge(origin, value) : origin;
            }
            if (insn instanceof FieldInsnNode field && field.getOpcode() == GETFIELD && field.desc.startsWith("L")
                    && (shared(value) || value.insns.contains(REMOTE))) return value;
            return super.unaryOperation(insn, value);
        }

        @Override public SourceValue naryOperation(AbstractInsnNode insn, List<? extends SourceValue> values) {
            if (insn instanceof MethodInsnNode call && Type.getReturnType(call.desc).getSort() == Type.OBJECT) {
                if (jar.sameJar(caller, call.owner)) {
                    var getter = method(jar.own(call.owner), call.name, call.desc);
                    if (getter != null) {
                        SourceValue returned = null;
                        for (var op : getter.instructions) {
                            if (op.getOpcode() != ARETURN || !(op.getPrevious() instanceof FieldInsnNode field)
                                    || field.getOpcode() != GETSTATIC) continue;
                            var alias = new SourceValue(1, field);
                            returned = returned == null ? alias : MERGER.merge(returned, alias);
                        }
                        if (returned != null) return returned;
                    }
                }
                if (call.desc.contains("Ljava/util/UUID;") || call.name.equals("getEntity") && call.owner.endsWith("Level")
                        || call.name.equals("getOwner") || call.name.equals("getPlayerByUUID") || call.owner.contains("SavedData")) {
                    return new SourceValue(1, REMOTE);
                }
                // A view can carry a global receiver. A factory (EntityType.create, Block.defaultBlockState)
                // returns a different object, not an alias of the global registration.
                if (call.getOpcode() != INVOKESTATIC && !values.isEmpty() && (call.name.equals("get")
                        || call.name.equals("next") || call.name.equals("iterator") || call.name.equals("values")
                        || call.name.equals("entrySet") || call.name.equals("keySet") || call.name.equals("orElse"))
                        && (shared(values.getFirst()) || values.getFirst().insns.contains(REMOTE))) return values.getFirst();
            }
            return super.naryOperation(insn, values);
        }
    }
}

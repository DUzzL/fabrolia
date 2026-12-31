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
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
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
    /** Entities and block entities from anywhere, not only from around the mob. */
    private static final Set<String> FAR = Set.of("players", "getPlayers", "getPlayer", "getPlayerByName", "getAllEntities", "getBlockEntity");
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
    /** Shared objects that a mob or goal keeps in a field, and the methods that read such a field. */
    private final Map<String, SourceValue> stored = new HashMap<>();
    private final Map<String, Set<Work>> readers = new HashMap<>();
    /** The shared objects a method returns, and the methods that call it. */
    private final Map<MethodNode, SourceValue> returned = new HashMap<>();
    private final Map<MethodNode, Set<Work>> callers = new HashMap<>();
    /** By the instruction that makes a collection. */
    private final Map<AbstractInsnNode, SourceValue> filled = new HashMap<>();
    private final Set<MethodNode> factories = new HashSet<>();
    private final Set<String> initialised = new HashSet<>();
    private final Set<String> read = new HashSet<>();
    private final Map<String, FieldInsnNode> kept = new HashMap<>();
    /** The lambdas of each functional interface, and the far entities that one of them can get. */
    private final Map<String, Set<Work>> lambdas = new HashMap<>();
    private final Map<String, SourceValue[]> given = new HashMap<>();
    /** Code of which the mod does not see the caller. */
    private final Set<MethodNode> outside = new HashSet<>();
    private Work current;
    private String source;
    private String caller;
    private String actor;

    MobClosure(MobAnalysis jar) { this.jar = jar; }

    Verdict inspect(ClassNode mob) throws IOException {
        actor = mob.name;
        roots(mob);
        while (!pending.isEmpty()) trace(pending.removeFirst());
        for (var field : kept.values()) {
            var type = Type.getType(field.desc);
            if (type.getSort() == Type.OBJECT && (!SharedTypes.mutable(jar, type.getInternalName())
                    || jar.is(type.getInternalName(), ENTITY))) continue;
            String writer = jar.injected(field.owner, field.name, field.desc, inputs.keySet());
            if (writer != null) findings.add(jar.finding(NEEDS_MAIN, writer, (jar.sameJar(mob.name, writer) ? WORLD_STATE : ENGINE + " ") + "put into " + id(field)));
        }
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
        read.removeAll(changed);
        return jar.verdict(mob, kind, List.copyOf(findings), changed, read, data.finish(jar));
    }

    private void add(Kind kind, String reason) { findings.add(jar.finding(kind, source, reason)); }

    // A method can first be reached with a nearby argument and later with a global or UUID-derived one.
    private void visit(ClassNode owner, MethodNode method, Frame<SourceValue> frame, int captured) throws IOException {
        if (jar.client(owner)) return;
        var args = inputs.get(method);
        boolean enqueue = args == null;
        if ((frame == null ? TICK.contains(method.name) || fromTick && method.name.equals("<init>") : fromTick)
                && ticking.add(method)) enqueue = true;
        if (args == null) {
            args = new SourceValue[method.maxLocals];
            inputs.put(method, args);
        }
        if (frame == null) outside.add(method);
        int slot = 0;
        for (int i = 0; i < captured && slot < args.length; i++) {
            var value = top(frame, captured - 1 - i);
            if (tracked(value) || value.insns.contains(Origins.LEVEL) || value.insns.contains(Origins.FIXED) || value.insns.contains(Origins.FAR_PARTS)) {
                var merged = join(args[slot], value);
                if (!merged.equals(args[slot])) {
                    args[slot] = merged;
                    enqueue = true;
                }
            }
            slot += value.size;
        }
        if (enqueue) pending.add(new Work(owner, method));
    }

    private void roots(ClassNode node) throws IOException {
        while (node != null && !jar.client(node) && callbacks.add(node.name)) {
            for (var method : node.methods) {
                if ((method.access & (ACC_ABSTRACT | ACC_STATIC)) != 0) continue;
                // A tracker or loader can call a default implementation without a corresponding class method.
                if ((node.access & ACC_INTERFACE) != 0 || ROOTS.contains(method.name)
                        || method.name.startsWith("method_") || method.name.equals("<init>")
                        || (method.access & ACC_PRIVATE) == 0 && jar.calledFromOutside(node, method)) visit(node, method, null, 0);
            }
            for (String iface : node.interfaces) {
                if (jar.known(iface)) roots(jar.own(iface));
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
        current = work;
        fromTick = ticking.contains(method);
        caller = work.owner().name;
        source = caller + "." + method.name + method.desc;
        if ((method.access & ACC_NATIVE) != 0) {
            add(UNKNOWN, "native body " + source);
            return;
        }
        if ((method.access & ACC_SYNCHRONIZED) != 0) add(NEEDS_MAIN, LOCK);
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
            } else if (insn instanceof TypeInsnNode t && t.getOpcode() == NEW && jar.known(t.desc)) {
                roots(jar.own(t.desc));
            } else if (insn instanceof LdcInsnNode ldc && (ldc.cst instanceof Handle || ldc.cst instanceof ConstantDynamic)) {
                add(UNKNOWN, "dynamic handle or constant");
            } else if (insn instanceof JumpInsnNode && insn.getOpcode() != GOTO && frame.getStackSize() > 0) {
                for (var origin : top(frame, 0).insns) {
                    if (origin instanceof FieldInsnNode f && f.getOpcode() == GETSTATIC) checked.putIfAbsent(id(f), source);
                }
            } else if (insn.getOpcode() == MONITORENTER) {
                add(NEEDS_MAIN, LOCK);
            } else if (insn.getOpcode() == ARETURN && !top(frame, 0).insns.isEmpty()) {
                if (outside.contains(method) && !top(frame, 0).insns.contains(Origins.GAME)) escape(top(frame, 0), "return");
                var merged = join(returned.get(method), top(frame, 0));
                if (!merged.equals(returned.put(method, merged))) pending.addAll(callers.getOrDefault(method, Set.of()));
            } else if (insn.getOpcode() >= IASTORE && insn.getOpcode() <= SASTORE) {
                sharedWrite(top(frame, 2), "array store");
                if (insn.getOpcode() == AASTORE) {
                    escape(top(frame, 0), "an array");
                    if (top(frame, 0).insns.contains(Origins.REMOTE)) put(top(frame, 2), top(frame, 0));
                }
            }
        }
    }

    private void dynamic(InvokeDynamicInsnNode dynamic, Frame<SourceValue> frame) throws IOException {
        String bootstrap = dynamic.bsm.getOwner();
        if (bootstrap.equals("java/lang/invoke/StringConcatFactory")) return;
        if (!bootstrap.equals("java/lang/invoke/LambdaMetafactory") && !bootstrap.startsWith("java/lang/runtime/")) {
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
            if (h.getTag() == H_NEWINVOKESPECIAL && jar.known(h.getOwner())) roots(jar.own(h.getOwner()));
            var body = jar.known(h.getOwner()) ? method(jar.own(h.getOwner()), h.getName(), h.getDesc()) : null;
            if (body != null) lambda(Type.getReturnType(dynamic.desc).getInternalName() + "." + dynamic.name, new Work(jar.own(h.getOwner()), body));
            if (opcode != 0) invoke(h.getOwner(), h.getName(), h.getDesc(), opcode, frame, captured);
        }
    }

    /** Goals, behaviours and callbacks that a static initialiser makes for this field run in the mob's tick too. */
    private void initial(FieldInsnNode field) throws IOException {
        if (!jar.known(field.owner) || Type.getType(field.desc).getSort() < Type.ARRAY || !initialised.add(id(field))) return;
        var init = method(jar.own(field.owner), "<clinit>", "()V");
        if (init == null) return;
        var made = new ArrayList<AbstractInsnNode>();
        for (var op : init.instructions) {
            if (op instanceof TypeInsnNode && op.getOpcode() == NEW || op instanceof InvokeDynamicInsnNode || op.getOpcode() == INVOKESTATIC) made.add(op);
            if (!(op instanceof FieldInsnNode store) || store.getOpcode() != PUTSTATIC) continue;
            boolean ai = field.desc.startsWith("L" + MINECRAFT + "world/entity/ai/");
            if (id(store).equals(id(field))) for (var insn : made) if (ai || !(insn instanceof MethodInsnNode)) made(insn);
            made.clear();
        }
    }

    private void made(AbstractInsnNode insn) throws IOException {
        if (insn instanceof TypeInsnNode type) {
            if (jar.known(type.desc)) roots(jar.own(type.desc));
            return;
        }
        if (insn instanceof MethodInsnNode call) {
            var body = jar.known(call.owner) ? method(jar.own(call.owner), call.name, call.desc) : null;
            // Only what the factory makes runs in the tick, not the factory.
            if (body != null && factories.add(body)) for (var op : body.instructions) {
                if (op.getOpcode() == NEW || op instanceof InvokeDynamicInsnNode || op.getOpcode() == INVOKESTATIC) made(op);
            }
            return;
        }
        for (Object arg : ((InvokeDynamicInsnNode) insn).bsmArgs) {
            if (!(arg instanceof Handle h) || !jar.known(h.getOwner())) continue;
            var owner = jar.own(h.getOwner());
            if (h.getTag() == H_NEWINVOKESPECIAL) roots(owner);
            var body = method(owner, h.getName(), h.getDesc());
            if (body == null || (body.access & ACC_ABSTRACT) != 0) continue;
            visit(owner, body, null, 0);
            var dynamic = (InvokeDynamicInsnNode) insn;
            lambda(Type.getReturnType(dynamic.desc).getInternalName() + "." + dynamic.name, new Work(owner, body));
        }
    }

    private static String id(FieldInsnNode field) { return field.owner + "." + field.name; }

    private static SourceValue join(SourceValue previous, SourceValue value) {
        return previous == null ? value : Origins.MERGER.merge(previous, value);
    }

    private static boolean tracked(SourceValue value) {
        return common(value) || value.insns.contains(Origins.REMOTE);
    }

    /** Not only another entity, but an object that several islands have. */
    private static boolean common(SourceValue value) {
        return Origins.shared(value) || value.insns.contains(Origins.WORLD) || value.insns.contains(Origins.GAME);
    }

    /** From here on nobody can say who changes this object. */
    private void escape(SourceValue value, String to) {
        if (common(value)) sharedWrite(value, "field given to " + to);
    }

    private void field(FieldInsnNode f, Frame<SourceValue> frame) throws IOException {
        if (jar.saved(f.owner) && (f.getOpcode() == GETFIELD || f.getOpcode() == PUTFIELD)) {
            saved(f.owner, f.getOpcode() == PUTFIELD ? MobSavedData.WRITE : MobSavedData.READ, false);
        }
        if (f.getOpcode() == PUTFIELD) {
            var receiver = top(frame, 1);
            sharedWrite(receiver, "field " + id(f));
            if (single(f.owner) && !current.method().name.equals("<init>")) add(NEEDS_MAIN, (jar.sameJar(actor, f.owner) ? WORLD_STATE : ENGINE + " ") + id(f));
            if (receiver.insns.contains(Origins.REMOTE) && !jar.saved(f.owner)) {
                boolean setter = (current.method().access & ACC_STATIC) == 0 && receiver == frame.getLocal(0);
                add(NEEDS_MAIN, (setter && !f.owner.startsWith(MINECRAFT) && jar.is(f.owner, ENTITY) ? REMOTE_SETTER : REMOTE_STATE) + id(f));
            }
            keep(f, top(frame, 0));
        } else if (f.getOpcode() == GETFIELD) {
            readers.computeIfAbsent(slot(f), k -> new LinkedHashSet<>()).add(current);
            if (jar.known(f.owner) && !common(top(frame, 0)) && !SharedTypes.fixed(jar, Type.getType(f.desc))) kept.putIfAbsent(slot(f), f);
            if (Origins.shared(top(frame, 0))) read(f);
        } else if (f.getOpcode() == GETSTATIC) {
            initial(f);
            if (!jar.constant(f) && !f.desc.equals("Ljava/lang/ThreadLocal;")) read(f);
        }
        if (f.owner.startsWith(MINECRAFT) || f.getOpcode() == GETFIELD) return;
        ClassNode owner = jar.declaring(f.owner, f.name, f.desc, false);
        if (owner == null || owner.name.startsWith(MINECRAFT)) return;
        String key = id(f);
        if (f.getOpcode() == PUTFIELD) {
            var receiver = top(frame, 1);
            if (jar.is(owner.name, ENTITY) && Origins.shared(receiver) && !receiver.insns.contains(Origins.REMOTE)) add(NEEDS_MAIN, REMOTE_STATE + key);
        } else if (f.getOpcode() == PUTSTATIC) {
            changed.add(key);
            jar.mobWrites.add(key);
            add(f.desc.equals("I") || f.desc.equals("J") ? COUNTERS : CHECK_THEN_ACT, "write " + key);
        } else if (f.desc.startsWith("L")) {
            String type = Type.getType(f.desc).getInternalName();
            if (jar.is(type, MINECRAFT + "world/level/Level") || jar.is(type, MINECRAFT + "server/MinecraftServer")
                    || jar.is(type, SAVED)) add(NEEDS_MAIN, "shared world state " + key);
        }
    }

    private void keep(FieldInsnNode field, SourceValue value) throws IOException {
        if (Type.getType(field.desc).getSort() < Type.ARRAY || !tracked(value)) return;
        String key = slot(field);
        var merged = join(stored.get(key), value);
        if (!merged.equals(stored.put(key, merged))) pending.addAll(readers.getOrDefault(key, Set.of()));
    }

    /** A subclass can name an inherited field as its own. */
    private String slot(FieldInsnNode field) throws IOException {
        var owner = jar.declaring(field.owner, field.name, field.desc, false);
        return (owner == null ? field.owner : owner.name) + "." + field.name + field.desc;
    }

    private void read(FieldInsnNode field) throws IOException {
        var type = Type.getType(field.desc);
        if (!jar.known(field.owner) || SharedTypes.fixed(jar, type) || type.getSort() == Type.OBJECT && jar.known(type.getInternalName())) return;
        var owner = jar.declaring(field.owner, field.name, field.desc, false);
        if (owner != null) read.add(owner.name + "." + field.name);
    }

    private boolean single(String owner) throws IOException {
        return jar.addsToWorld(owner) || jar.known(owner) && SharedTypes.single(jar, owner) && !jar.immutable(owner);
    }

    private void sharedWrite(SourceValue receiver, String operation) {
        for (var origin : receiver.insns) {
            if (origin == Origins.WORLD) add(NEEDS_MAIN, WORLD_STATE + operation);
            if (origin == Origins.GAME) add(NEEDS_MAIN, ENGINE + " " + operation);
            if (origin == Origins.REMOTE && !operation.startsWith("field ")) add(NEEDS_MAIN, REMOTE_STATE + operation);
            if (!(origin instanceof FieldInsnNode f) || !jar.known(f.owner)) continue;
            if (f.getOpcode() == GETFIELD && jar.saved(f.owner)) saved(f.owner, MobSavedData.WRITE, false);
            if (f.getOpcode() == GETFIELD) jar.mobWrites.add(id(f));
            if (f.getOpcode() != GETSTATIC) continue;
            String field = id(f);
            if (operation.startsWith("java/util/concurrent/atomic/") || operation.equals("java/util/concurrent/ConcurrentHashMap.computeIfAbsent")
                    || operation.equals("java/util/Map.computeIfAbsent") && jar.concurrentContainer(f, "java/util/concurrent/ConcurrentHashMap")
                    || operation.equals("java/util/Queue.add") && jar.concurrentContainer(f, "java/util/concurrent/ConcurrentLinkedQueue")) {
                atomic.add(field);
                continue;
            }
            changed.add(field);
            jar.mobWrites.add(field);
            Kind kind = f.desc.contains("MutableBlockPos;") || f.desc.startsWith("Lorg/joml/Vector") ? SCRATCH_ONLY
                    : f.desc.startsWith("Ljava/util/") || f.desc.startsWith("Lit/unimi/dsi/fastutil/") ? COLLECTIONS : CHECK_THEN_ACT;
            add(kind, field + " via " + operation);
        }
    }

    /** A lambda gets the elements of the collection it is given to. A functional interface can change its own arguments. */
    private void callbacks(SourceValue receiver, String owner, Type[] wanted, Frame<SourceValue> frame, int captured) throws IOException {
        if (receiver.insns.contains(Origins.FAR_PARTS)) receiver = join(receiver, new SourceValue(1, Origins.REMOTE));
        for (int i = 0; i < captured - 1; i++) {
            var argument = top(frame, i);
            if (owner.startsWith("java/util/function/")) escape(argument, owner);
            if (!tracked(receiver)) continue;
            if (SharedTypes.function(wanted[wanted.length - 1 - i]) && (argument.insns.isEmpty()
                    || argument.insns.stream().anyMatch(o -> !(o instanceof InvokeDynamicInsnNode)))) sharedWrite(receiver, owner + " with a stored function");
            for (var origin : argument.insns) {
                if (!(origin instanceof InvokeDynamicInsnNode lambda) || lambda.bsmArgs.length < 2 || !(lambda.bsmArgs[1] instanceof Handle h)) continue;
                var body = jar.known(h.getOwner()) ? method(jar.own(h.getOwner()), h.getName(), h.getDesc()) : null;
                if (body == null) {
                    boolean safe = h.getTag() == H_INVOKESTATIC ? SharedTypes.looks(h.getOwner(), h.getName()) || SharedTypes.fixedArguments(jar, h.getDesc())
                            : h.getTag() == H_NEWINVOKESPECIAL || SharedTypes.reads(h.getOwner(), h.getName(), h.getDesc());
                    if (!safe) {
                        sharedWrite(receiver, h.getOwner() + "." + h.getName());
                    }
                    continue;
                }
                if (h.getTag() == H_INVOKEVIRTUAL || h.getTag() == H_INVOKEINTERFACE) {
                    for (var impl : jar.implementations(h.getOwner(), h.getName(), h.getDesc())) {
                        var target = method(impl, h.getName(), h.getDesc());
                        var self = inputs.computeIfAbsent(target, k -> new SourceValue[k.maxLocals]);
                        var merged = join(self[0], receiver);
                        if (!merged.equals(self[0])) pending.add(new Work(impl, target));
                        self[0] = merged;
                    }
                    if ((body.access & ACC_ABSTRACT) != 0) continue;
                }
                var args = inputs.computeIfAbsent(body, k -> new SourceValue[k.maxLocals]);
                boolean changed = false;
                int slot = 0, first = Type.getArgumentsAndReturnSizes(lambda.desc) >> 2;
                var types = new ArrayList<>(List.of(Type.getArgumentTypes(h.getDesc())));
                if ((body.access & ACC_STATIC) == 0) types.addFirst(Type.getObjectType(h.getOwner()));
                for (var type : types) {
                    if (slot >= first - 1 && !SharedTypes.fixed(jar, type)) {
                        var merged = join(args[slot], receiver);
                        changed |= !merged.equals(args[slot]);
                        args[slot] = merged;
                    }
                    slot += type.getSize();
                }
                if (changed) pending.add(new Work(jar.own(h.getOwner()), body));
            }
        }
    }

    private void lambda(String type, Work body) {
        outside.add(body.method());
        if (lambdas.computeIfAbsent(type, k -> new LinkedHashSet<>()).add(body) && given.containsKey(type)) give(body, given.get(type));
    }

    /** A far entity goes on to every lambda that this call can mean. */
    private void give(String type, int count, Frame<SourceValue> frame) {
        var values = given.computeIfAbsent(type, k -> new SourceValue[count]);
        boolean more = false;
        for (int i = 0; i < count; i++) {
            var value = top(frame, count - 1 - i);
            if (!value.insns.contains(Origins.REMOTE)) continue;
            var merged = join(values[i], value);
            more |= !merged.equals(values[i]);
            values[i] = merged;
        }
        if (more) for (var body : List.copyOf(lambdas.getOrDefault(type, Set.of()))) give(body, values);
    }

    /** The arguments of the call are the last ones of the body. */
    private void give(Work body, SourceValue[] values) {
        var method = body.method();
        if ((method.access & ACC_ABSTRACT) != 0) return;
        int slot = Type.getArgumentsAndReturnSizes(method.desc) >> 2;
        if ((method.access & ACC_STATIC) != 0) slot--;
        var args = inputs.computeIfAbsent(method, k -> new SourceValue[k.maxLocals]);
        var types = Type.getArgumentTypes(method.desc);
        for (int i = values.length - 1, k = types.length - 1; i >= 0 && slot > 0; i--, k--) {
            slot -= k < 0 ? 1 : types[k].getSize();
            if (values[i] != null) args[slot] = join(args[slot], values[i]);
        }
        pending.add(body);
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
            boolean reads = SharedTypes.reads(owner, name, desc);
            boolean server = owner.equals(MINECRAFT + "server/MinecraftServer") && (!desc.startsWith("()") || desc.endsWith("V"));
            if (reads) {
                for (var origin : receiver.insns) if (origin instanceof FieldInsnNode f && f.getOpcode() == GETSTATIC && jar.reorders(f)) reads = false;
            }
            // The engine has its own hooks for another entity. A shared object can be of any type.
            if (!jar.known(owner) && !name.equals("<init>") && !reads
                    && (common(receiver) || !jar.is(owner, ENTITY) && !SharedTypes.world(jar, owner) && !owner.startsWith(MINECRAFT + "server/network/")
                        && !owner.startsWith("java/util/function/"))) sharedWrite(receiver, id);
            if (server && !reads) add(NEEDS_MAIN, id);
            if ((SharedTypes.world(jar, owner) || owner.endsWith("/SavedDataStorage")) && name.matches("set(?!Block).*|save.*|close|updateSleepingPlayerList|updateSkyBrightness")) add(NEEDS_MAIN, ENGINE + " " + id);
            if (receiver.insns.contains(Origins.LEVEL) && jar.added(owner, name, desc) && !SharedTypes.looksUp(name)) add(NEEDS_MAIN, WORLD_STATE + id);
        }
        // Lambdas come with their captured values only.
        var types = Type.getArgumentTypes(desc);
        boolean call = captured == types.length + (instance ? 1 : 0);
        if (!jar.known(owner) && call) {
            if (receiver != null) callbacks(receiver, owner, types, frame, captured);
            hand(owner, name, types, frame);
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
            if (owner.contains("Executor")) add(NEEDS_MAIN, "thread, executor or wait " + id);
            return;
        }
        if (owner.startsWith("java/lang/reflect/") || owner.startsWith("java/lang/invoke/")
                || owner.equals("java/lang/Class") && (name.equals("forName") || name.startsWith("getDeclared")
                    || name.startsWith("getMethod") || name.startsWith("getField") || name.equals("newInstance"))
                || owner.startsWith("javax/script/") || owner.startsWith("org/graalvm/polyglot/")) {
            add(UNKNOWN, "reflection, handle or script " + id);
            return;
        }
        if (SharedTypes.writesFile(owner, name)) add(NEEDS_MAIN, "file " + id);
        if (owner.startsWith("java/util/concurrent/locks/")) {
            add(NEEDS_MAIN, LOCK);
            return;
        }
        if (owner.startsWith("java/lang/Thread") && (name.equals("<init>") || name.startsWith("start") || name.startsWith("of") || name.equals("join"))
                || owner.startsWith("java/util/concurrent/") && (owner.contains("Executor") || owner.contains("ForkJoin")
                    || owner.contains("Future") && (name.equals("get") || name.equals("join") || name.endsWith("Async")))
                || owner.equals("java/util/Timer") || name.equals("parallelStream") || name.equals("wait")) {
            add(NEEDS_MAIN, "thread, executor or wait " + id);
            return;
        }
        if (owner.startsWith("java/") || owner.startsWith("[") || owner.startsWith("com/mojang/")
                || owner.startsWith("kotlin/") || owner.startsWith("kotlinx/")
                || owner.startsWith("org/slf4j/") || owner.startsWith("org/apache/logging/")) return;
        if (!jar.known(owner)) {
            if (jar.lookup(owner) == null && owner.startsWith(caller.substring(0, caller.lastIndexOf('/') + 1))) {
                add(UNKNOWN, "missing helper " + id);
            }
            return;
        }
        boolean virtual = opcode == INVOKEVIRTUAL || opcode == INVOKEINTERFACE;
        boolean exact = virtual && receiver != null && receiver.insns.size() == 1 && receiver.insns.contains(Origins.THIS)
                && jar.is(actor, caller) && jar.is(actor, owner);
        var target = jar.declaring(exact ? actor : owner, name, desc, true);
        if (target != null && target.name.startsWith(MINECRAFT)) {
            if (call) hand(owner, name, types, frame);
        } else if (target != null) {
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
                for (var made : jar.lambdas(owner)) if (made.name.equals(name)) made(made);
                // Only lambdas implement this, or a class that the loader writes.
                if (implementations.isEmpty() && call && (target == null || (target.access & ACC_INTERFACE) != 0)) {
                    hand(owner, name, types, frame);
                    if (jar.isMixin(owner) && types.length > 0 && receiver != null && receiver.insns.contains(Origins.LEVEL)) add(NEEDS_MAIN, WORLD_STATE + id);
                }
            }
        }
    }

    /** Code that the analysis does not follow gets these arguments. */
    private void hand(String owner, String name, Type[] types, Frame<SourceValue> frame) {
        boolean container = SharedTypes.container(owner), function = owner.startsWith("java/util/function/");
        if (types.length > 0 && (function || owner.startsWith("kotlin/jvm/functions/") || jar.known(owner))) give(owner + "." + name, types.length, frame);
        if ((SharedTypes.wraps(owner, name) || SharedTypes.looks(owner, name)) && !(owner.startsWith("java/util/") && name.equals("getOrDefault"))) return;
        if (container && (name.equals("<init>") || name.equals("addAll") || name.equals("putAll")) && frame.getStackSize() > types.length) {
            // The copy is new, its elements are not.
            for (int i = 0; i < types.length; i++) if (tracked(top(frame, i))) put(top(frame, types.length), top(frame, i));
            return;
        }
        for (int i = 0; i < types.length; i++) {
            var value = top(frame, types.length - 1 - i);
            if (SharedTypes.settings(types[i]) || types[i].getSort() == Type.OBJECT && SharedTypes.engine(types[i].getInternalName()) && SharedTypes.reads(owner, name, "()V")) continue;
            escape(value, owner + "." + name);
            if (container && !function && value.insns.contains(Origins.REMOTE)) sharedWrite(value, "kept in " + owner);
        }
    }

    /** A new object leads to parts of this one from now on. */
    private void put(SourceValue holder, SourceValue value) {
        var parts = new SourceValue(1, value.insns.contains(Origins.REMOTE) ? Origins.FAR_PARTS : Origins.FIXED);
        for (var origin : holder.insns) {
            if (origin.getOpcode() != NEW && origin.getOpcode() != ANEWARRAY && !(origin instanceof MethodInsnNode)) {
                escape(value, "a collection");
                continue;
            }
            var merged = join(filled.get(origin), parts);
            if (!merged.equals(filled.put(origin, merged))) pending.add(current);
        }
        if (holder.insns.isEmpty()) escape(value, "a collection");
    }

    private static final String REMOTE_SETTER = "remote entity field ", REMOTE_STATE = "remote entity state ";
    private static final String WORLD_STATE = "world state ";

    private static SourceValue top(Frame<SourceValue> frame, int below) {
        return frame.getStack(frame.getStackSize() - below - 1);
    }

    /** Tags survive temporaries, casts, captured arguments and control-flow joins. */
    private final class Origins extends SourceInterpreter {
        static final InsnNode THIS = new InsnNode(NOP);
        static final InsnNode REMOTE = new InsnNode(NOP);
        static final InsnNode WORLD = new InsnNode(NOP);
        /** State of the game that only Main may change. */
        static final InsnNode GAME = new InsnNode(NOP);
        /** A level, a chunk or the server itself. The engine's own methods of these are hooked. */
        static final InsnNode LEVEL = new InsnNode(NOP);
        /** Leads to objects that every island has, but cannot change itself. */
        static final InsnNode FIXED = new InsnNode(NOP);
        /** The same for entities of other islands. */
        static final InsnNode FAR_PARTS = new InsnNode(NOP);
        static final SourceInterpreter MERGER = new SourceInterpreter();
        final SourceValue[] args;

        Origins(SourceValue[] args) { super(ASM9); this.args = args; }

        static boolean shared(SourceValue value) {
            for (var origin : value.insns) if (origin.getOpcode() == GETSTATIC) return true;
            return false;
        }

        private SourceValue filled(AbstractInsnNode insn, SourceValue value) {
            var parts = filled.get(insn);
            return parts == null ? value : MERGER.merge(value, parts);
        }

        /** What comes out of something fixed can be more than its declared type says. */
        private SourceValue part(SourceValue value, Type type) {
            boolean far = value.insns.contains(FAR_PARTS);
            if (!far && !value.insns.contains(FIXED) || type.getSort() < Type.ARRAY) return null;
            try {
                if (far && (type.getSort() == Type.ARRAY || jar.is(type.getInternalName(), ENTITY))) return new SourceValue(1, REMOTE);
                if (!far && SharedTypes.mutable(jar, type.getInternalName())) return new SourceValue(1, jar.is(type.getInternalName(), ENTITY) ? REMOTE : WORLD);
                return new SourceValue(1, far ? FAR_PARTS : FIXED);
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        @Override public SourceValue newOperation(AbstractInsnNode insn) {
            if (!(insn instanceof FieldInsnNode field)) return filled(insn, super.newOperation(insn));
            var type = Type.getType(field.desc);
            boolean cast = insn.getNext() instanceof TypeInsnNode next && next.getOpcode() == CHECKCAST && !fixed(Type.getObjectType(next.desc));
            return jar.constant(field) || fixed(type) && !(cast && jar.known(field.owner))
                    ? type.getSort() < Type.ARRAY || !jar.known(field.owner) ? new SourceValue(type.getSize()) : new SourceValue(1, FIXED) : super.newOperation(insn);
        }

        private SourceValue plain(Type type) {
            try {
                return type.getSort() == Type.OBJECT && SharedTypes.world(jar, type.getInternalName()) ? new SourceValue(1, LEVEL) : new SourceValue(type.getSize());
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        /** What a field or a call of the engine hands out, or null. */
        private SourceValue engine(MethodInsnNode call, List<? extends SourceValue> values) {
            try {
                var tag = engine(call.owner, call.name, call.desc);
                if (tag != null) return new SourceValue(1, tag);
                if (call.getOpcode() != INVOKESTATIC && values.getFirst().insns.contains(LEVEL) && jar.added(call.owner, call.name, call.desc)) return new SourceValue(1, WORLD);
                return null;
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        /** An entity type makes a new entity. */
        private boolean one(MethodInsnNode call) {
            try {
                return SharedTypes.single(jar, call.owner);
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        private InsnNode engine(String owner, String name, String desc) {
            var type = Type.getReturnType(desc);
            if (type.getSort() < Type.ARRAY || fixed(type)) return null;
            if (desc.contains("Ljava/util/UUID;") || name.equals("getOwner") || owner.contains("SavedData") || owner.endsWith("/EntityReference")) return REMOTE;
            if (!owner.startsWith(MINECRAFT) || type.getSort() == Type.ARRAY) return null;
            try {
                String result = type.getInternalName();
                if (SharedTypes.engine(result)) return GAME;
                if (FAR.contains(name)) return REMOTE;
                boolean level = SharedTypes.world(jar, owner) || desc.contains("Level;") && !jar.is(owner, ENTITY);
                if (!level || SharedTypes.near(name, desc)) return null;
                if (jar.is(result, ENTITY) || SharedTypes.container(result) || result.startsWith("java/lang/")) return REMOTE;
                return !result.startsWith(MINECRAFT) || SharedTypes.world(jar, result) || SharedTypes.own(result) || !SharedTypes.world(jar, owner) ? null : GAME;
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        private InsnNode one(String owner) {
            try {
                return !single(owner) ? null : jar.sameJar(actor, owner) ? WORLD : GAME;
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        private boolean fixed(Type type) {
            try {
                return SharedTypes.fixed(jar, type);
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        private SourceValue kept(FieldInsnNode field) {
            try {
                return stored.get(slot(field));
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        private SourceValue result(MethodInsnNode call) {
            SourceValue result = null;
            try {
                for (var target : jar.targets(call)) {
                    var body = method(target, call.name, call.desc);
                    callers.computeIfAbsent(body, k -> new LinkedHashSet<>()).add(current);
                    if (returned.containsKey(body)) result = join(result, returned.get(body));
                }
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
            return result;
        }

        @Override public SourceValue newParameterValue(boolean instance, int local, Type type) {
            if (args[local] != null) return args[local];
            if (!instance || local != 0) return plain(type);
            return new SourceValue(1, THIS);
        }

        @Override public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) { return value; }

        @Override public SourceValue unaryOperation(AbstractInsnNode insn, SourceValue value) {
            if (insn.getOpcode() == ANEWARRAY) return filled(insn, super.unaryOperation(insn, value));
            if (insn.getOpcode() == CHECKCAST) {
                var part = part(value, Type.getObjectType(((TypeInsnNode) insn).desc));
                if (part != null) return part;
            }
            if (insn.getOpcode() == CHECKCAST) return fixed(Type.getObjectType(((TypeInsnNode) insn).desc)) ? new SourceValue(1) : value;
            if (insn instanceof FieldInsnNode data && data.getOpcode() == GETFIELD && jar.saved(data.owner)) {
                var origin = super.unaryOperation(insn, value);
                return value.insns.contains(REMOTE) && origin.getSize() == 1 ? MERGER.merge(origin, value) : origin;
            }
            if (insn instanceof FieldInsnNode field && field.getOpcode() == GETFIELD && !fixed(Type.getType(field.desc))) {
                var one = one(field.owner);
                if (one != null) return new SourceValue(1, one);
                var kept = kept(field);
                if (tracked(value)) {
                    var origin = MERGER.merge(value, new SourceValue(1, insn));
                    return kept == null ? origin : MERGER.merge(origin, kept);
                }
                if (kept != null) return kept;
                return plain(Type.getType(field.desc));
            }
            return super.unaryOperation(insn, value);
        }

        @Override public SourceValue binaryOperation(AbstractInsnNode insn, SourceValue left, SourceValue right) {
            if (insn.getOpcode() == AALOAD && left.insns.contains(FAR_PARTS)) return new SourceValue(1, REMOTE);
            return insn.getOpcode() == AALOAD && tracked(left) ? left
                    : super.binaryOperation(insn, left, right);
        }

        @Override public SourceValue naryOperation(AbstractInsnNode insn, List<? extends SourceValue> values) {
            return filled(insn, call(insn, values));
        }

        /** What the functions among these values return. */
        private SourceValue functions(List<? extends SourceValue> values) {
            SourceValue result = null;
            for (var value : values) for (var origin : value.insns) {
                if (!(origin instanceof InvokeDynamicInsnNode made) || made.bsmArgs.length < 2 || !(made.bsmArgs[1] instanceof Handle h)) continue;
                var body = jar.known(h.getOwner()) ? method(jar.own(h.getOwner()), h.getName(), h.getDesc()) : null;
                SourceValue one = null;
                if (body != null) {
                    callers.computeIfAbsent(body, k -> new LinkedHashSet<>()).add(current);
                    one = returned.get(body);
                } else if (h.getTag() != H_NEWINVOKESPECIAL) {
                    var tag = engine(h.getOwner(), h.getName(), h.getDesc());
                    if (tag != null) one = new SourceValue(1, tag);
                }
                if (one != null && (tracked(one) || one.insns.contains(LEVEL))) result = join(result, one);
            }
            return result;
        }

        private SourceValue call(AbstractInsnNode insn, List<? extends SourceValue> values) {
            if (insn instanceof MethodInsnNode call && SharedTypes.wraps(call.owner, call.name)) {
                SourceValue parts = null;
                for (var value : values) {
                    if (value.insns.contains(REMOTE) || value.insns.contains(FAR_PARTS)) parts = join(parts, new SourceValue(1, FAR_PARTS));
                    else if (value.insns.contains(FIXED)) parts = join(parts, new SourceValue(1, FIXED));
                    if (common(value)) parts = join(parts, value);
                }
                if (parts != null) return parts;
            }
            if (insn instanceof MethodInsnNode call && !jar.known(call.owner) && !values.isEmpty()) {
                var part = part(values.getFirst(), Type.getReturnType(call.desc));
                if (part != null && !call.name.equals("<init>") && !one(call)) return part;
            }
            if (insn instanceof MethodInsnNode call && !fixed(Type.getReturnType(call.desc))) {
                if (jar.known(call.owner)) {
                    var result = result(call);
                    if (result != null) return result;
                }
                if (call.owner.equals("java/lang/ThreadLocal")) return new SourceValue(1);
                // The copy is new. An array of objects that can change still leads to these.
                if (call.owner.startsWith("[") && fixed(Type.getType(call.owner.substring(1)))) return new SourceValue(1);
                var engine = engine(call, values);
                if (engine != null) return engine;
                var functions = jar.known(call.owner) ? null : functions(values);
                if (functions != null) return functions;
                // A view or an element of a shared object is shared as well.
                if (!jar.known(call.owner) && !values.isEmpty() && tracked(values.getFirst())
                        && (call.getOpcode() != INVOKESTATIC || call.owner.startsWith("java/util/"))) return values.getFirst();
                if (call.owner.equals("java/util/Objects") || call.name.equals("getOrDefault") || !jar.known(call.owner) && !call.owner.startsWith(MINECRAFT)
                        && values.stream().anyMatch(v -> v.insns.contains(REMOTE))) return values.stream().map(v -> (SourceValue) v).reduce(MERGER::merge).orElseThrow();
                var plain = plain(Type.getReturnType(call.desc));
                if (plain.insns.contains(LEVEL)) return plain;
            }
            return super.naryOperation(insn, values);
        }
    }
}

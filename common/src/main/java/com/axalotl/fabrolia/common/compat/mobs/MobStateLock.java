package com.axalotl.fabrolia.common.compat.mobs;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.ModMobTurn;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

import static org.objectweb.asm.Opcodes.*;

/** One private monitor per state origin, shared by every entry point, including tracker callbacks. */
public final class MobStateLock {
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();
    private static final Set<String> MAPS = Set.of("java/util/HashMap", "java/util/WeakHashMap");
    private static final Set<String> NUMBERS = Set.of("java/lang/Integer", "java/lang/Long");
    private static final String PLAYER = "net/minecraft/world/entity/player/Player";
    private static final String LIVING = "net/minecraft/world/entity/LivingEntity";
    private static final InsnNode TRACKER_KEY = new InsnNode(NOP);

    private MobStateLock() {}

    public static Object bootstrap(MethodHandles.Lookup lookup, String name, Class<?> type, String hash) {
        return forJar(hash);
    }

    static Object forJar(String hash) { return LOCKS.computeIfAbsent(hash, ignored -> new Object()); }

    private record Binding(Object codec, Object lock) {}
    private static final Map<Class<?>, Binding> DATA = new ConcurrentHashMap<>();

    public static void bind(Class<?> owner, Object codec, String hash) {
        DATA.put(owner, new Binding(codec, forJar(hash)));
    }

    public static void collect(SavedDataType<?> key, Optional<SavedData> value,
                               BiConsumer<SavedDataType<?>, Optional<SavedData>> encode) {
        var binding = value.isPresent() ? DATA.get(value.get().getClass()) : null;
        if (binding == null) {
            boolean acquired = value.isPresent() && ModMobTurn.mainAccess(value.get().getClass().getName());
            try {
                encode.accept(key, value);
            } finally {
                if (acquired) IslandCommands.releaseAllExcept();
            }
            return;
        }
        if (binding.codec != key.codec()) throw new IllegalStateException("Unanalysed codec for " + key.id());
        synchronized (binding.lock) { encode.accept(key, value); }
    }

    record Section(MethodNode method, AbstractInsnNode first, AbstractInsnNode last) {}
    record Proof(List<Section> sections, String refusal) {
        Proof(String refusal) { this(List.of(), refusal); }
    }

    static Proof prove(ClassNode owner, List<String> fields) {
        boolean tracker = (owner.access & ACC_INTERFACE) != 0;
        boolean numeric = false;
        if (tracker && fields.size() != 1) return new Proof("shared interface fields");
        if (fields.isEmpty() || owner.nestHostClass != null || owner.nestMembers != null && !owner.nestMembers.isEmpty()) {
            return new Proof("shared nest");
        }
        for (String name : fields) {
            var f = owner.fields.stream().filter(field -> field.name.equals(name)).findFirst().orElse(null);
            if (f == null || (f.access & ACC_STATIC) == 0 || !tracker && (f.access & ACC_PRIVATE) == 0) return new Proof("exposed field");
            if (f.desc.equals("I") || f.desc.equals("J")) {
                numeric = true;
            } else if ((f.access & ACC_FINAL) == 0 || !closedMap(owner, f, tracker)) {
                return new Proof(openAccess(owner, name));
            }
        }
        var sections = new ArrayList<Section>();
        for (var method : owner.methods) {
            if (method.name.equals("<clinit>")) continue;
            AbstractInsnNode first = null, last = null;
            var calls = new ArrayList<MethodInsnNode>();
            boolean check = false, act = false;
            for (var op : method.instructions) {
                if (!(op instanceof FieldInsnNode f) || !f.owner.equals(owner.name) || !fields.contains(f.name)) continue;
                if (first == null) first = op;
                last = op;
                if (f.desc.startsWith("L")) {
                    var call = mapCall(method, f, tracker);
                    if (call == null) return new Proof("map alias or callback in " + method.name);
                    calls.add(call);
                    last = call;
                    if (call.name.equals("put") || call.name.equals("remove")) act = true;
                    else check = true;
                } else if (f.getOpcode() == PUTSTATIC) act = true;
                else check = true;
            }
            if (first == null) continue;
            if (method.name.equals("<init>") || !method.tryCatchBlocks.isEmpty() || (method.access & ACC_SYNCHRONIZED) != 0) {
                return new Proof("external lock or exception edge");
            }
            if (numeric) {
                first = method.instructions.getFirst();
                last = method.instructions.getLast();
            }
            if (check && !act && !tracker) return new Proof("split check in " + method.name);
            if (tracker && check && !act && (calls.size() != 1 || !calls.getFirst().name.equals("get"))) return new Proof("split check");
            var section = new Section(method, first, last);
            String refusal = verify(section, calls, fields, owner.name);
            if (refusal != null) return new Proof(refusal);
            sections.add(section);
        }
        return sections.isEmpty() ? new Proof("missing state access") : new Proof(sections, null);
    }

    private static String openAccess(ClassNode owner, String field) {
        boolean callback = false;
        for (var method : owner.methods) {
            boolean access = false;
            for (var op : method.instructions) {
                if (op instanceof FieldInsnNode f && f.name.equals(field) && f.owner.equals(owner.name)) access = true;
                if (!access || !(op instanceof MethodInsnNode call)) continue;
                if (call.name.equals("getChunk") || call.name.equals("getBlockState")) return "chunk access";
                if (call.name.equals("run") || call.name.equals("computeIfAbsent")) callback = true;
            }
        }
        return callback ? "open callback" : "open state";
    }

    private static boolean closedMap(ClassNode owner, FieldNode field, boolean tracker) {
        if (tracker ? !field.desc.equals("Ljava/util/WeakHashMap;") : !field.desc.equals("Ljava/util/Map;")
                && !MAPS.contains(Type.getType(field.desc).getInternalName())) return false;
        var init = MobAnalysis.method(owner, "<clinit>", "()V");
        if (init == null) return false;
        boolean assigned = false;
        for (var op : init.instructions) {
            if (!(op instanceof FieldInsnNode f) || !f.owner.equals(owner.name) || !f.name.equals(field.name)) continue;
            if (assigned || op.getOpcode() != PUTSTATIC) return false;
            var previous = op.getPrevious();
            if (previous instanceof MethodInsnNode wrap && wrap.owner.equals("java/util/Collections")
                    && wrap.name.equals("synchronizedMap")) previous = previous.getPrevious();
            if (!(previous instanceof MethodInsnNode ctor) || !MAPS.contains(ctor.owner) || !ctor.name.equals("<init>")
                    || !ctor.desc.equals("()V") || ctor.getPrevious().getOpcode() != DUP
                    || !(ctor.getPrevious().getPrevious() instanceof TypeInsnNode alloc)
                    || alloc.getOpcode() != NEW || !alloc.desc.equals(ctor.owner)) return false;
            assigned = true;
        }
        return assigned;
    }

    private static MethodInsnNode mapCall(MethodNode method, FieldInsnNode field, boolean tracker) {
        if (field.getOpcode() != GETSTATIC) return null;
        var op = field.getNext();
        int args = 0;
        while (op instanceof VarInsnNode || op instanceof IntInsnNode || op instanceof LdcInsnNode
                || op.getOpcode() >= ICONST_M1 && op.getOpcode() <= LCONST_1) {
            if (op instanceof VarInsnNode var && var.getOpcode() == ALOAD) {
                if (!proven(method, var, tracker, args == 0)) return null;
            } else if (!(op instanceof LdcInsnNode ldc && ldc.cst instanceof String)) {
                if (!(op.getNext() instanceof MethodInsnNode box) || !NUMBERS.contains(box.owner)
                        || !box.name.equals("valueOf") || box.getOpcode() != INVOKESTATIC) return null;
                op = box;
            }
            args++;
            op = op.getNext();
        }
        if (!(op instanceof MethodInsnNode call) || !MAPS.contains(call.owner) && !call.owner.equals("java/util/Map")) return null;
        return (args == 1 && (call.name.equals("get") || call.name.equals("containsKey") || call.name.equals("remove"))
                || args == 2 && call.name.equals("put")) ? call : null;
    }

    /** A key must not run code of the mod. A value leaves the lock, so nobody may be able to change it. */
    private static boolean proven(MethodNode method, VarInsnNode load, boolean tracker, boolean key) {
        var origins = new SourceInterpreter(ASM9) {
            @Override public SourceValue newParameterValue(boolean instance, int local, Type type) {
                if (type.getSort() != Type.OBJECT) return new SourceValue(type.getSize());
                if (tracker && instance && (local == 0 || local == 1 && method.desc.equals("(L" + LIVING + ";)V"))) {
                    return new SourceValue(1, TRACKER_KEY);
                }
                return new SourceValue(1, new TypeInsnNode(CHECKCAST, type.getInternalName()));
            }

            @Override public SourceValue copyOperation(AbstractInsnNode op, SourceValue value) { return value; }
        };
        try {
            var frames = new Analyzer<>(origins).analyze("java/lang/Object", method);
            var frame = frames[method.instructions.indexOf(load)];
            if (frame == null) return false;
            var sources = frame.getLocal(load.var).insns;
            for (var op : sources) {
                if (key && tracker) {
                    if (op != TRACKER_KEY) return false;
                } else if (!(op instanceof TypeInsnNode cast) || cast.getOpcode() != CHECKCAST
                        || !(key ? cast.desc.equals(PLAYER) : cast.desc.equals("java/lang/String") || NUMBERS.contains(cast.desc))) return false;
            }
            return !sources.isEmpty();
        } catch (AnalyzerException invalid) {
            return false;
        }
    }

    private static String verify(Section section, List<MethodInsnNode> calls, List<String> fields, String owner) {
        var code = section.method.instructions;
        int start = code.indexOf(section.first), end = code.indexOf(section.last);
        for (int i = 0; i < code.size(); i++) {
            var op = code.get(i);
            boolean inside = i >= start && i <= end;
            if (op instanceof TableSwitchInsnNode || op instanceof LookupSwitchInsnNode) return "switch edge";
            if (op instanceof JumpInsnNode jump) {
                int target = code.indexOf(jump.label);
                if (inside != (target >= start && target <= end) || inside && target <= i) return "open branch";
            } else if (!inside || op.getOpcode() < 0) continue;
            else if (op instanceof FieldInsnNode f) {
                if (!f.owner.equals(owner) || !fields.contains(f.name)) return "other field " + f.name;
            } else if (op instanceof MethodInsnNode call) {
                if (NUMBERS.contains(call.owner) && (call.name.equals("valueOf") || call.name.equals("intValue") || call.name.equals("longValue"))) continue;
                if (!calls.contains(call)) return "may wait: " + call.name;
            } else if (op instanceof TypeInsnNode type) {
                if (type.getOpcode() != CHECKCAST || !NUMBERS.contains(type.desc)) return "foreign type";
            } else if (op instanceof LdcInsnNode ldc) {
                if (!(ldc.cst instanceof Number || ldc.cst instanceof String)) return "dynamic constant";
            } else if (!(op instanceof VarInsnNode || op instanceof IincInsnNode || op instanceof IntInsnNode && op.getOpcode() != NEWARRAY
                    || op instanceof InsnNode && op.getOpcode() < GETSTATIC)) return "dynamic call or monitor";
        }
        return null;
    }

    static void apply(List<Section> sections, String hash) {
        var bootstrap = new Handle(H_INVOKESTATIC, Type.getInternalName(MobStateLock.class), "bootstrap",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;", false);
        var monitor = new ConstantDynamic("fabrolia$modStateLock", "Ljava/lang/Object;", bootstrap, hash);
        for (var section : sections) {
            var method = section.method;
            var code = method.instructions;
            int frameType = F_FULL;
            for (var op : code) {
                if (op instanceof FrameNode frame) {
                    if (frame.type == F_NEW) frameType = F_NEW;
                    break;
                }
            }
            var start = new LabelNode();
            var end = new LabelNode();
            var failed = new LabelNode();
            code.insertBefore(section.first, new LdcInsnNode(monitor));
            code.insertBefore(section.first, new InsnNode(MONITORENTER));
            code.insertBefore(section.first, start);
            code.insert(section.last, end);
            for (var op = section.first; op != end; op = op.getNext()) {
                if (op.getOpcode() < IRETURN || op.getOpcode() > RETURN) continue;
                code.insertBefore(op, new LdcInsnNode(monitor));
                code.insertBefore(op, new InsnNode(MONITOREXIT));
            }
            if (end.getNext() != null) {
                code.insert(end, new InsnNode(MONITOREXIT));
                code.insert(end, new LdcInsnNode(monitor));
            }
            code.add(failed);
            code.add(new FrameNode(frameType, 0, null, 1, new Object[]{"java/lang/Throwable"}));
            code.add(new LdcInsnNode(monitor));
            code.add(new InsnNode(MONITOREXIT));
            code.add(new InsnNode(ATHROW));
            method.tryCatchBlocks.add(new TryCatchBlockNode(start, end, failed, null));
            method.maxStack = Math.max(2, method.maxStack + 1);
        }
    }
}

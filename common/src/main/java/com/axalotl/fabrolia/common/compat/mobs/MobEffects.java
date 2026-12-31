package com.axalotl.fabrolia.common.compat.mobs;

import com.axalotl.fabrolia.common.regions.ModMobTurn;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.*;
import static org.objectweb.asm.Opcodes.*;

/** Lift an entire small state operation to the parked coordinator's Main continuation. */
final class MobEffects {
    private static final String TURN = Type.getInternalName(ModMobTurn.class);
    private static final Set<String> TICK = Set.of("tick", "baseTick", "aiStep", "customServerAiStep", "serverAiStep", "rideTick");
    private final MobAnalysis jar;
    private final ClassNode actor;
    private final Map<String, Set<String>> operations = new TreeMap<>();
    private boolean opaque;
    private boolean unprotected;

    MobEffects(MobAnalysis jar, ClassNode actor) {
        this.jar = jar;
        this.actor = actor;
    }

    Verdict plan(Verdict result, Set<String> changed) throws IOException {
        var transforms = new ArrayList<Transform>();
        for (var finding : result.findings()) {
            if (finding.kind() == Kind.UNKNOWN) opaque = true;
            if (finding.kind() != Kind.NEEDS_MAIN) continue;
            var reason = finding.reason();
            boolean world = reason.startsWith("shared world state ");
            boolean remote = reason.startsWith("remote entity state ");
            if (world || remote || reason.startsWith("remote entity field ")) {
                String source = finding.source();
                int split = source.indexOf('.');
                var owner = jar.own(source.substring(0, split));
                String member = source.substring(split + 1);
                if (world) {
                    opaque = true;
                    var operation = method(owner, member.substring(0, member.indexOf('(')), member.substring(member.indexOf('(')));
                    if (operation != null && readsLevel(operation)) select(owner, operation, "");
                } else {
                    // The turn does not stop the other entity: its method has to run on Main.
                    var operation = method(owner, member.substring(0, member.indexOf('(')), member.substring(member.indexOf('(')));
                    if (!select(owner, operation, remote ? "!" : "@")) unprotected = true;
                }
            } else if (reason.startsWith("thread, executor")) {
                opaque = true;
            } else if (!reason.startsWith("mod SavedData ") && !reason.contains("Command")) {
                opaque = true;
            }
        }
        if (!opaque) {
            for (var use : result.data()) {
                var owner = jar.own(use.owner());
                if (owner == null || !jar.sameJar(actor.name, owner.name) || use.refusal() != null
                        && use.refusal().equals("dirty outside transaction")) {
                    opaque = true;
                    continue;
                }
                for (var method : owner.methods) {
                    if (!method.name.startsWith("<") && ((method.access & ACC_STATIC) == 0 || touches(owner, method))) select(owner, method, "");
                }
                for (var finding : result.findings()) {
                    if (!finding.reason().equals("mod SavedData " + owner.name)) continue;
                    String site = finding.source();
                    int dot = site.indexOf('.'), descriptor = site.indexOf('(');
                    var caller = jar.own(site.substring(0, dot));
                    if (caller == owner) continue;
                    var operation = method(caller, site.substring(dot + 1, descriptor), site.substring(descriptor));
                    int uses = 0;
                    for (var op : operation.instructions) {
                        if (op instanceof MethodInsnNode call && call.owner.equals(owner.name)
                                && op.getOpcode() == INVOKEVIRTUAL && ++uses == 2) {
                            select(caller, operation, "");
                            break;
                        }
                    }
                }
            }
            for (var field : changed) {
                int split = field.lastIndexOf('.');
                String name = field.substring(0, split), member = field.substring(split + 1);
                var owner = jar.own(name);
                if (owner == null || !jar.sameJar(actor.name, name)) {
                    opaque = true;
                    continue;
                }
                if (!jar.mixins(name).iterator().hasNext() && (owner.access & ACC_INTERFACE) == 0
                        && changed.stream().noneMatch(other -> !other.equals(field) && other.startsWith(name + "."))
                        && jar.closedGuard(owner, List.of(member))) {
                    transforms.add(jar.transform(name, Mode.LOCK, List.of(member)));
                    continue;
                }
                boolean found = false;
                for (var method : owner.methods) {
                    if (method.name.equals("<clinit>")) continue;
                    for (var op : method.instructions) {
                        if (op instanceof FieldInsnNode f && f.owner.equals(name) && f.name.equals(member)) {
                            select(owner, method, "");
                            found = true;
                            break;
                        }
                    }
                }
                if (!found) opaque = true;
            }
            for (var finding : result.findings()) {
                if ((finding.kind().ordinal() < Kind.UNKNOWN.ordinal()) && !covered(finding, transforms)) opaque = true;
            }
        }
        for (var entry : operations.entrySet()) {
            var methods = entry.getValue().stream().filter(k -> !opaque || k.startsWith("@") || k.startsWith("!")).toList();
            if (!methods.isEmpty()) transforms.add(jar.transform(entry.getKey(), Mode.ROUTE, methods));
        }
        if (unprotected) return new Verdict(result.kind(), result.findings(), List.of(), UNPROTECTED, result.data(), false);
        if (transforms.isEmpty() && result.findings().stream().anyMatch(f -> !f.reason().contains("Command"))) opaque = true;
        return new Verdict(result.kind(), result.findings(), List.copyOf(transforms), result.refusal(), result.data(), opaque);
    }

    private static boolean touches(ClassNode owner, MethodNode method) {
        for (var op : method.instructions) {
            if (op instanceof FieldInsnNode f && f.owner.equals(owner.name) && (f.getOpcode() == GETFIELD || f.getOpcode() == PUTFIELD)
                    || op instanceof MethodInsnNode call && call.owner.equals(owner.name) && call.name.equals("setDirty")) return true;
        }
        return false;
    }

    /** The object behind a static field can also be changed by a method that never names the field. */
    private boolean covered(Finding finding, List<Transform> locks) {
        String source = finding.source();
        int split = source.indexOf('.');
        var methods = operations.getOrDefault(source.substring(0, split), Set.of());
        String member = source.substring(split + 1);
        return methods.contains(member) || methods.contains("!" + member) || locks.stream().anyMatch(lock ->
                source.substring(0, split).replace('/', '.').equals(lock.target()) && finding.reason().contains("." + lock.fields().getFirst()));
    }

    private boolean readsLevel(MethodNode method) throws IOException {
        for (var op : method.instructions) {
            if (op instanceof FieldInsnNode f && op.getOpcode() == GETSTATIC && f.desc.startsWith("L")
                    && jar.is(Type.getType(f.desc).getInternalName(), MINECRAFT + "world/level/Level")) return true;
        }
        return false;
    }

    /** @param scope "@" if only a call on another entity has to go to Main, "!" if every call has to */
    private boolean select(ClassNode owner, MethodNode method, String scope) throws IOException {
        if (method == null || method.name.startsWith("<") || (method.access & (ACC_NATIVE | ACC_ABSTRACT | ACC_SYNCHRONIZED)) != 0
                || (owner.access & ACC_INTERFACE) != 0 || TICK.contains(method.name) && jar.is(owner.name, MOB)
                || jar.mixins(owner.name).iterator().hasNext()) {
            opaque = true;
            return false;
        }
        Type result = Type.getReturnType(method.desc);
        if (scope.isEmpty() && result.getSort() == Type.OBJECT && result.getInternalName().equals(owner.name)) {
            // A per-level service escapes to several callers. Moving the lookup alone would leave the service shared.
            jar.escapingState(owner.name);
            opaque = true;
            return false;
        }
        if (scope.isEmpty() && !SharedTypes.fixed(jar, result) && handsOut(owner, method)) {
            opaque = true;
            return false;
        }
        operations.computeIfAbsent(owner.name, key -> new TreeSet<>())
                .add((scope.isEmpty() && readsLevel(method) ? "!" : scope) + method.name + method.desc);
        return true;
    }

    /** The caller could change what it gets after the operation. */
    private static boolean handsOut(ClassNode owner, MethodNode method) {
        for (var op : method.instructions) {
            if (op.getOpcode() != ARETURN) continue;
            var value = op.getPrevious();
            while (value != null && (value.getOpcode() < 0 || value.getOpcode() == CHECKCAST)) value = value.getPrevious();
            if (value instanceof FieldInsnNode f && f.owner.equals(owner.name) || value instanceof MethodInsnNode call && SharedTypes.container(call.owner)) return true;
        }
        return false;
    }

    static boolean apply(ClassNode owner, List<String> signatures) {
        var methods = new ArrayList<MethodNode>();
        for (String key : signatures) {
            int split = key.indexOf('(');
            var method = method(owner, key.substring(key.startsWith("@") || key.startsWith("!") ? 1 : 0, split), key.substring(split));
            if (method == null || (method.access & (ACC_NATIVE | ACC_ABSTRACT | ACC_SYNCHRONIZED)) != 0) return false;
            methods.add(method);
        }
        for (int i = 0; i < methods.size(); i++) {
            var method = methods.get(i);
            boolean remote = signatures.get(i).startsWith("@");
            if (!remote || !signatures.contains(method.name + method.desc) && !signatures.contains("!" + method.name + method.desc)) {
                intercept(owner, method, remote);
            }
        }
        return true;
    }

    private static void intercept(ClassNode owner, MethodNode method, boolean remote) {
        boolean instance = (method.access & ACC_STATIC) == 0;
        Type[] args = Type.getArgumentTypes(method.desc);
        var code = new InsnList();
        var local = new LabelNode();
        if (remote && instance) code.add(new VarInsnNode(ALOAD, 0));
        else code.add(new InsnNode(ACONST_NULL));
        code.add(new MethodInsnNode(INVOKESTATIC, TURN, "operation", "(Ljava/lang/Object;)Z"));
        code.add(new JumpInsnNode(IFEQ, local));
        code.add(new LdcInsnNode(new Handle(instance ? H_INVOKESPECIAL : H_INVOKESTATIC,
                owner.name, method.name, method.desc, false)));
        int n = args.length + (instance ? 1 : 0);
        code.add(new IntInsnNode(SIPUSH, n));
        code.add(new TypeInsnNode(ANEWARRAY, "java/lang/Object"));
        int slot = 0;
        var locals = new ArrayList<Object>();
        for (int i = 0; i < n; i++) {
            Type type = instance && i == 0 ? Type.getObjectType(owner.name) : args[instance ? i - 1 : i];
            code.add(new InsnNode(DUP));
            code.add(new IntInsnNode(SIPUSH, i));
            code.add(new VarInsnNode(type.getOpcode(ILOAD), slot));
            slot += type.getSize();
            locals.add(switch (type.getSort()) {
                case Type.OBJECT, Type.ARRAY -> type.getInternalName();
                case Type.FLOAT -> FLOAT;
                case Type.LONG -> LONG;
                case Type.DOUBLE -> DOUBLE;
                default -> INTEGER;
            });
            if (type.getSort() < Type.ARRAY) {
                String boxed = wrapper(type);
                code.add(new MethodInsnNode(INVOKESTATIC, boxed, "valueOf", "(" + type.getDescriptor() + ")L" + boxed + ";"));
            }
            code.add(new InsnNode(AASTORE));
        }
        code.add(new MethodInsnNode(INVOKESTATIC, TURN, "invoke", "(Ljava/lang/invoke/MethodHandle;[Ljava/lang/Object;)Ljava/lang/Object;"));
        Type result = Type.getReturnType(method.desc);
        if (result.getSort() == Type.VOID) code.add(new InsnNode(POP));
        else if (result.getSort() >= Type.ARRAY) code.add(new TypeInsnNode(CHECKCAST, result.getInternalName()));
        else {
            String boxed = wrapper(result);
            code.add(new TypeInsnNode(CHECKCAST, boxed));
            code.add(new MethodInsnNode(INVOKEVIRTUAL, boxed, result.getClassName() + "Value", "()" + result.getDescriptor()));
        }
        code.add(new InsnNode(result.getOpcode(IRETURN)));
        code.add(local);
        boolean expanded = false, loop = false, body = false;
        for (var op : method.instructions) {
            if (op instanceof FrameNode frame) {
                expanded = frame.type == F_NEW;
                loop = !body;
                break;
            }
            body |= op.getOpcode() >= 0;
        }
        // A method that starts with a loop has this frame already.
        if (!loop) code.add(expanded ? new FrameNode(F_NEW, locals.size(), locals.toArray(), 0, null)
                : new FrameNode(F_SAME, 0, null, 0, null));
        method.instructions.insert(code);
        method.maxStack = Math.max(method.maxStack, 6);
    }

    private static String wrapper(Type type) {
        return switch (type.getSort()) {
            case Type.INT -> "java/lang/Integer";
            case Type.CHAR -> "java/lang/Character";
            default -> "java/lang/" + Character.toUpperCase(type.getClassName().charAt(0)) + type.getClassName().substring(1);
        };
    }
}

package com.axalotl.fabrolia.common.compat.mobs;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import static org.objectweb.asm.ClassReader.*;
import static org.objectweb.asm.Opcodes.*;

/** Whole-pack hierarchy, jar-local call graphs. No game or mod classes are resolved by the VM. */
public final class MobAnalysis {
    public enum Kind { CLEAN, SCRATCH_ONLY, COLLECTIONS, COUNTERS, CHECK_THEN_ACT, UNKNOWN, NEEDS_MAIN }
    public record Finding(Kind kind, String source, String reason) {}
    public enum Mode { REWRITE, LOCK, INTERFACE_LOCK, SAVED_DATA, ROUTE }
    public enum Scope { UNKNOWN, DIMENSION, GLOBAL, MIXED }
    public record DataUse(String owner, Scope scope, String access, String tick, String refusal) {}
    public record Transform(String target, String origin, String hash, Mode mode, List<String> fields) {}
    public record Verdict(Kind kind, List<Finding> findings, List<Transform> changes, String refusal, List<DataUse> data, boolean cooperative) {}
    public record Report(String hash, Map<String, Verdict> mobs, Set<String> classes, Set<String> patched) {}

    // Dependencies affect dispatch too. Store results, never the open jars or instruction trees.
    private static final Map<List<String>, Map<String, Report>> CACHE = new ConcurrentHashMap<>();
    private static final Map<String, ClassNode> VANILLA = new ConcurrentHashMap<>();
    static final String MINECRAFT = "net/minecraft/";
    static final String ENTITY = MINECRAFT + "world/entity/Entity";
    static final String MOB = MINECRAFT + "world/entity/Mob";
    static final String SAVED = MINECRAFT + "world/level/saveddata/SavedData";
    private final Map<String, ClassNode> classes = new HashMap<>();
    private final Map<String, byte[]> bytes = new HashMap<>();
    private final Map<String, String> owners = new HashMap<>();
    private final Map<String, Set<String>> containers = new HashMap<>();
    private final Map<String, List<String>> children = new HashMap<>();
    private final Set<String> dataTypes = new HashSet<>();
    private final Map<Finding, Finding> sharedFindings = new HashMap<>();
    private final Map<String, List<String>> mixins = new HashMap<>();
    private final Map<String, Set<String>> vanillaTargets = new HashMap<>();
    private final Set<String> escaping = new HashSet<>();
    private final Map<Transform, String> refusals = new HashMap<>();
    private static final Map<String, Set<String>> ACTIVE_MIXINS = new ConcurrentHashMap<>();
    private final UnaryOperator<String> intermediary;

    private MobAnalysis(UnaryOperator<String> intermediary) {
        this.intermediary = intermediary;
    }

    public static void observeTargets(List<String> targets, String mixin) {
        for (String target : targets) {
            if (target.startsWith("net.minecraft.")) continue;
            ACTIVE_MIXINS.computeIfAbsent(target.replace('.', '/'), k -> ConcurrentHashMap.newKeySet()).add(mixin.replace('.', '/'));
        }
    }

    public static Report scan(Path jar) throws IOException {
        return scanPack(List.of(jar), UnaryOperator.identity()).get(jar);
    }

    public static Map<Path, Report> scanPack(List<Path> paths, UnaryOperator<String> intermediary) throws IOException {
        Map<Path, String> hashes = new LinkedHashMap<>();
        for (Path path : paths) hashes.put(path, hash(path));
        var key = List.copyOf(hashes.values());
        var reports = CACHE.get(key);
        if (reports == null) {
            var pack = new MobAnalysis(intermediary);
            for (var entry : hashes.entrySet()) pack.read(entry.getKey(), entry.getValue());
            reports = pack.analyse(key);
            CACHE.put(key, reports);
        }
        Map<Path, Report> result = new LinkedHashMap<>();
        for (var entry : hashes.entrySet()) result.put(entry.getKey(), reports.get(entry.getValue()));
        return result;
    }

    private void read(Path path, String hash) throws IOException {
        try (var file = new JarFile(path.toFile(), false, ZipFile.OPEN_READ, Runtime.version())) {
            var entries = file.versionedStream().iterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                if (!relevant(entry.getName())) continue;
                try (var in = file.getInputStream(entry)) {
                    accept(entry.getName(), in.readAllBytes(), hash);
                }
            }
        }
    }

    private static boolean relevant(String name) {
        return name.endsWith(".class") && !name.startsWith("META-INF/") && !name.equals("module-info.class")
                || name.endsWith(".jar") && (name.startsWith("META-INF/jars/") || name.startsWith("META-INF/jarjar/"));
    }

    private void accept(String name, byte[] data, String hash) throws IOException {
        if (name.endsWith(".jar")) {
            // The loader may also expose the extracted jar as a separate code source.
            String child = HexFormat.of().formatHex(sha256().digest(data));
            containers.computeIfAbsent(child, k -> new HashSet<>()).add(hash);
            try (var zip = new ZipInputStream(new ByteArrayInputStream(data))) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (relevant(entry.getName())) accept(entry.getName(), zip.readAllBytes(), hash);
                }
            }
            return;
        }
        var reader = new ClassReader(data);
        String type = reader.getClassName();
        if (type.startsWith(MINECRAFT) || owners.putIfAbsent(type, hash) != null) return;
        var header = new ClassNode();
        reader.accept(header, SKIP_DEBUG | SKIP_FRAMES | SKIP_CODE);
        header.superName = mapped(header.superName);
        classes.put(type, header);
        bytes.put(type, data);
        children.computeIfAbsent(header.superName, k -> new ArrayList<>()).add(type);
        for (String iface : header.interfaces) children.computeIfAbsent(iface, k -> new ArrayList<>()).add(type);
        if (header.invisibleAnnotations == null) return;
        for (var annotation : header.invisibleAnnotations) {
            if (!annotation.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;") || annotation.values == null) continue;
            for (int i = 0; i < annotation.values.size(); i += 2) {
                if (!(annotation.values.get(i + 1) instanceof List<?> targets)) continue;
                for (Object target : targets) {
                    String owner = target instanceof org.objectweb.asm.Type t ? t.getInternalName() : target.toString().replace('.', '/');
                    if (!owner.startsWith(MINECRAFT)) mixins.computeIfAbsent(owner, k -> new ArrayList<>()).add(type);
                    else if (header.methods.stream().anyMatch(method -> !method.name.startsWith("<")
                            && (method.access & (ACC_ABSTRACT | ACC_NATIVE)) == 0)) {
                        vanillaTargets.computeIfAbsent(hash, k -> new HashSet<>()).add(owner);
                    }
                }
            }
        }
    }

    String mapped(String name) {
        return name != null && name.startsWith("net/minecraft/class_") ? intermediary.apply(name) : name;
    }

    private Map<String, Report> analyse(List<String> hashes) throws IOException {
        Map<String, Map<String, Verdict>> mobs = new HashMap<>();
        for (String hash : hashes) mobs.put(hash, new HashMap<>());
        var data = new ArrayDeque<>(children.getOrDefault(SAVED, List.of()));
        while (!data.isEmpty()) {
            String name = data.removeFirst();
            if (dataTypes.add(name)) data.addAll(children.getOrDefault(name, List.of()));
        }
        for (String name : owners.keySet()) {
            if ((classes.get(name).access & (ACC_ABSTRACT | ACC_INTERFACE)) == 0 && is(name, MOB)) {
                var verdict = new MobClosure(this).inspect(own(name));
                mobs.get(owners.get(name)).put(name.replace('/', '.'), verdict);
            }
        }
        Map<String, Set<String>> patched = new HashMap<>();
        for (String origin : escaping) {
            for (String target : vanillaTargets.getOrDefault(origin, Set.of())) {
                if (!is(target, MOB)) continue;
                patched.computeIfAbsent(origin, k -> new HashSet<>()).add(target.replace('/', '.'));
                for (var types : mobs.values()) {
                    for (var entry : types.entrySet()) {
                        var verdict = entry.getValue();
                        if (verdict.cooperative || !is(entry.getKey().replace('.', '/'), target)) continue;
                        entry.setValue(new Verdict(verdict.kind, verdict.findings, verdict.changes,
                                "inherited shared state", verdict.data, true));
                    }
                }
            }
        }
        Map<String, Report> result = new HashMap<>();
        Map<String, Set<String>> participants = new HashMap<>();
        mobs.forEach((hash, types) -> {
            if (types.values().stream().anyMatch(v -> v.cooperative || !v.changes.isEmpty())) participants.put(hash, new HashSet<>());
        });
        owners.forEach((name, hash) -> {
            var group = participants.get(hash);
            if (group != null) group.add(name.replace('/', '.'));
        });
        mobs.forEach((hash, types) -> result.put(hash, new Report(hash, Map.copyOf(types),
                Set.copyOf(participants.getOrDefault(hash, Set.of())), Set.copyOf(patched.getOrDefault(hash, Set.of())))));
        return Map.copyOf(result);
    }

    void escapingState(String owner) { escaping.add(owners.get(owner)); }

    boolean closedGuard(ClassNode owner, List<String> fields) throws IOException {
        var mode = (owner.access & ACC_INTERFACE) != 0 ? Mode.INTERFACE_LOCK : Mode.LOCK;
        var change = transform(owner.name, mode, fields);
        if (!refusals.containsKey(change)) {
            var proof = MobStateLock.prove(owner, fields);
            String refusal = proof.refusal();
            if (refusal == null && !closedKeys(owner, fields, proof)) refusal = "external map access or key callback";
            refusals.put(change, refusal);
        }
        return refusals.get(change) == null;
    }

    Transform transform(String name, Mode mode, List<String> fields) {
        String origin = owners.get(name);
        var parents = containers.getOrDefault(origin, Set.of());
        String state = parents.size() == 1 ? parents.iterator().next() : origin;
        return new Transform(name.replace('/', '.'), origin, state, mode, fields);
    }

    boolean saved(String owner) { return dataTypes.contains(owner); }

    boolean splitDataAccess(ClassNode data) {
        var names = new HashSet<String>();
        for (var method : data.methods) if ((method.access & ACC_STATIC) == 0 && !method.name.equals("<init>")) names.add(method.name);
        names.add("setDirty");
        for (String name : owners.keySet()) {
            if (!sameJar(name, data.name) || !mentions(name, names)) continue;
            for (var method : own(name).methods) {
                boolean seen = false;
                for (var op : method.instructions) {
                    if (!(op instanceof MethodInsnNode call) || !call.owner.equals(data.name) || !names.contains(call.name)) continue;
                    if (call.name.equals("setDirty") && name.equals(data.name)) continue;
                    if (seen || call.name.equals("setDirty")) return true;
                    seen = true;
                }
            }
        }
        return false;
    }

    Verdict verdict(ClassNode actor, Kind kind, List<Finding> findings, Set<String> changed, List<DataUse> data) throws IOException {
        var direct = closed(actor, kind, findings, changed, data);
        if (kind == Kind.CLEAN || !direct.changes.isEmpty()) return direct;
        return new MobEffects(this, actor).plan(direct, changed);
    }

    private Verdict closed(ClassNode actor, Kind kind, List<Finding> findings, Set<String> changed, List<DataUse> data) throws IOException {
        if (kind == Kind.CLEAN || findings.stream().anyMatch(f -> f.kind == Kind.UNKNOWN
                || f.kind == Kind.NEEDS_MAIN && !f.reason.startsWith("mod SavedData "))) {
            return new Verdict(kind, findings, List.of(), null, data, false);
        }
        var changes = new ArrayList<Transform>();
        for (var use : data) {
            if (use.refusal != null || !sameJar(actor.name, use.owner) || mixins(use.owner).iterator().hasNext()) {
                return new Verdict(kind, findings, List.of(), use.refusal == null ? "foreign data or mixin" : use.refusal, data, false);
            }
            changes.add(transform(use.owner, Mode.SAVED_DATA, List.of()));
        }
        var grouped = new LinkedHashMap<String, List<String>>();
        for (String key : changed.stream().sorted().toList()) {
            int dot = key.lastIndexOf('.');
            grouped.computeIfAbsent(key.substring(0, dot), k -> new ArrayList<>()).add(key.substring(dot + 1));
        }
        for (var entry : grouped.entrySet()) {
            var owner = own(entry.getKey());
            if (owner == null || !sameJar(actor.name, owner.name) || mixins(owner.name).iterator().hasNext()) {
                return new Verdict(kind, findings, List.of(), "foreign state or mixin", data, false);
            }
            var fields = List.copyOf(entry.getValue());
            var mode = owner == actor && MobRewrite.canApply(owner, fields) ? Mode.REWRITE
                    : (owner.access & ACC_INTERFACE) != 0 ? Mode.INTERFACE_LOCK : Mode.LOCK;
            var change = transform(owner.name, mode, fields);
            if (mode != Mode.REWRITE && !closedGuard(owner, fields)) {
                return new Verdict(kind, findings, List.of(), refusals.get(change) + ": " + fields.getFirst(), data, false);
            }
            changes.add(change);
        }
        return new Verdict(kind, findings, List.copyOf(changes), null, data, false);
    }
 
    // A WeakHashMap calls equals/hashCode, even on get. Entity's implementations read only getId.
    private boolean closedKeys(ClassNode owner, List<String> fields, MobStateLock.Proof proof) throws IOException {
        boolean tracker = (owner.access & ACC_INTERFACE) != 0;
        String base = tracker ? owner.name : MINECRAFT + "world/entity/player/Player";
        var candidates = new ArrayDeque<String>();
        var keys = new HashSet<String>();
        candidates.add(base);
        if (!tracker) candidates.add(MINECRAFT + "server/level/ServerPlayer");
        while (!candidates.isEmpty()) {
            String key = candidates.removeFirst();
            if (!keys.add(key)) continue;
            candidates.addAll(children.getOrDefault(key, List.of()));
            if (key.equals(base)) continue;
            var type = classes.get(key);
            if (tracker && !is(key, ENTITY)) return false;
            for (; type != null && !type.name.startsWith(MINECRAFT); type = classes.get(type.superName)) {
                if (method(type, "hashCode", "()I") != null || method(type, "equals", "(Ljava/lang/Object;)Z") != null
                        || method(type, "getId", "()I") != null) return false;
            }
        }
        if (!tracker) return true;
        var names = new HashSet<>(fields);
        for (var section : proof.sections()) {
            if (section.method().desc.contains("Lnet/minecraft/world/entity/LivingEntity;")) names.add(section.method().name);
        }
        for (String name : owners.keySet()) {
            if (name.equals(owner.name) || !mentions(name, names)) continue;
            for (var method : own(name).methods) {
                for (var op : method.instructions) {
                    if (op instanceof FieldInsnNode f && fields.contains(f.name) && keys.contains(f.owner)) return false;
                    if (op instanceof MethodInsnNode call && keys.contains(call.owner) && names.contains(call.name)) {
                        if (!keys.contains(name) || !method.name.equals("<init>") || !call.desc.equals("(Lnet/minecraft/world/entity/LivingEntity;)V")
                                || !(op.getPrevious() instanceof VarInsnNode arg) || arg.getOpcode() != ALOAD || arg.var != 0) return false;
                    }
                }
            }
        }
        return true;
    }
 
    private boolean mentions(String name, Set<String> names) {
        var data = bytes.get(name);
        if (data == null) return true;
        var reader = new ClassReader(data);
        char[] buffer = null;
        for (int i = 1; i < reader.getItemCount(); i++) {
            int offset = reader.getItem(i);
            if (offset == 0 || reader.readByte(offset - 1) != 12) continue;
            if (buffer == null) buffer = new char[reader.getMaxStringLength()];
            if (names.contains(reader.readUTF8(offset, buffer))) return true;
        }
        return false;
    }
 
    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hash(Path path) throws IOException {
        MessageDigest digest = sha256();
        try (var input = new DigestInputStream(Files.newInputStream(path), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    Finding finding(Kind kind, String source, String reason) {
        var finding = new Finding(kind, source, reason);
        return sharedFindings.computeIfAbsent(finding, key -> key);
    }

    ClassNode own(String name) {
        byte[] data = bytes.remove(name);
        if (data != null) {
            var node = new ClassNode();
            new ClassReader(data).accept(node, SKIP_DEBUG | SKIP_FRAMES);
            node.superName = mapped(node.superName);
            classes.put(name, node);
        }
        return classes.get(name);
    }

    /** A Map declaration alone says nothing about the atomicity of computeIfAbsent. */
    boolean concurrentContainer(FieldInsnNode read, String implementation) {
        ClassNode type = own(read.owner);
        if (type == null || type.fields.stream().noneMatch(f -> f.name.equals(read.name) && f.desc.equals(read.desc)
                && (f.access & (ACC_FINAL | ACC_STATIC)) == (ACC_FINAL | ACC_STATIC))) return false;
        var init = method(type, "<clinit>", "()V");
        if (init == null) return false;
        boolean assigned = false;
        for (var op : init.instructions) {
            if (!(op instanceof FieldInsnNode store) || store.getOpcode() != PUTSTATIC
                    || !store.owner.equals(read.owner) || !store.name.equals(read.name)) continue;
            if (!(store.getPrevious() instanceof MethodInsnNode call) || call.getOpcode() != INVOKESPECIAL
                    || !call.name.equals("<init>") || !call.owner.equals(implementation)) return false;
            assigned = true;
        }
        return assigned;
    }

    boolean sameJar(String left, String right) {
        String a = owners.get(left), b = owners.get(right);
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        var first = containers.getOrDefault(a, Set.of());
        var second = containers.getOrDefault(b, Set.of());
        return first.contains(b) || second.contains(a) || !java.util.Collections.disjoint(first, second);
    }

    Iterable<String> mixins(String name) {
        var active = ACTIVE_MIXINS.get(name);
        return active != null ? active : mixins.getOrDefault(name, List.of());
    }

    ClassNode lookup(String name) throws IOException {
        name = mapped(name);
        if (name == null || !name.startsWith(MINECRAFT)) return classes.get(name);
        ClassNode header = VANILLA.get(name);
        if (header != null) return header;
        try (var in = MobAnalysis.class.getClassLoader().getResourceAsStream(name + ".class")) {
            if (in == null) return null;
            header = new ClassNode();
            new ClassReader(in).accept(header, SKIP_CODE | SKIP_DEBUG | SKIP_FRAMES);
            VANILLA.put(name, header);
            return header;
        }
    }

    boolean is(String name, String base) throws IOException {
        while (name != null) {
            if (name.equals(base)) return true;
            ClassNode type = lookup(name);
            if (type == null) return false;
            name = type.superName;
        }
        return false;
    }

    ClassNode declaring(String name, String member, String descriptor, boolean method) throws IOException {
        while (name != null) {
            ClassNode type = lookup(name);
            if (type == null) return null;
            if (method) {
                if (method(type, member, descriptor) != null) return type;
            } else {
                for (FieldNode field : type.fields) {
                    if (field.name.equals(member) && field.desc.equals(descriptor)) return type;
                }
            }
            name = type.superName;
        }
        return null;
    }

    List<ClassNode> implementations(String name, String member, String descriptor) throws IOException {
        var queue = new ArrayDeque<String>();
        var visited = new HashSet<String>();
        var targets = new ArrayList<ClassNode>();
        queue.add(name);
        while (!queue.isEmpty() && targets.size() <= 20) {
            String next = queue.removeFirst();
            if (!visited.add(next)) continue;
            queue.addAll(children.getOrDefault(next, List.of()));
            var type = classes.get(next);
            if (type == null) continue;
            var body = method(type, member, descriptor);
            if (body != null && (body.access & ACC_ABSTRACT) == 0) targets.add(own(next));
        }
        return targets;
    }

    static MethodNode method(ClassNode owner, String name, String descriptor) {
        for (MethodNode method : owner.methods) {
            if (name.equals(method.name) && descriptor.equals(method.desc)) return method;
        }
        return null;
    }
}

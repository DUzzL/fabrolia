package com.axalotl.fabrolia.common.compat.mobs;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;
import org.slf4j.LoggerFactory;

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
import java.util.LinkedHashSet;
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
    public record Verdict(Kind kind, List<Finding> findings, List<Transform> changes, String refusal, List<DataUse> data, boolean cooperative) {
        /** No way on an island is known to be safe. */
        public boolean main() { return refusal != null && MAIN_ONLY.contains(refusal); }
    }
    public record Report(String hash, Map<String, Verdict> mobs, Set<String> classes, Set<String> patched) {}

    // Dependencies affect dispatch too. Store results, never the open jars or instruction trees.
    private static final Map<List<String>, Map<String, Report>> CACHE = new ConcurrentHashMap<>();
    private static final Map<String, ClassNode> VANILLA = new ConcurrentHashMap<>();
    static final String MINECRAFT = "net/minecraft/";
    /** The other users of a library are not in the shared turn. */
    static final String FOREIGN = "state of another mod";
    /** Another entity's own tick is not in the shared turn either. */
    static final String UNPROTECTED = "state of another entity";
    /** Another mob or a callback of the mod changes what this mob reads. */
    static final String READS = "reads shared state";
    /** Main could wait for a lock that a parked island holds. */
    static final String LOCK = "lock of the mod";
    /** The game changes this only on Main. */
    static final String ENGINE = "state of the game";
    private static final Set<String> MAIN_ONLY = Set.of(FOREIGN, UNPROTECTED, LOCK, ENGINE);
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
    private final Set<String> contributors = new HashSet<>();
    private final Set<String> worldMixins = new HashSet<>();
    private final Map<String, Set<String>> vanillaTargets = new HashMap<>();
    private final Set<String> escaping = new HashSet<>();
    private final Map<Transform, String> refusals = new HashMap<>();
    private final Map<String, Boolean> later = new HashMap<>();
    /** What a mob only reads although other code changes it, and what any mob changes. */
    private final Map<String, List<String>> pending = new HashMap<>();
    final Set<String> mobWrites = new HashSet<>();
    private final Map<String, Set<String>> users = new HashMap<>();
    private final Map<String, Boolean> immutable = new HashMap<>();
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
            contributors.add(type);
            for (int i = 0; i < annotation.values.size(); i += 2) {
                if (!(annotation.values.get(i + 1) instanceof List<?> targets)) continue;
                for (Object target : targets) {
                    String owner = target instanceof org.objectweb.asm.Type t ? t.getInternalName() : target.toString().replace('.', '/');
                    if (!(owner.startsWith(MINECRAFT + "world/entity/") && !owner.endsWith("/EntityType") && !owner.startsWith(MINECRAFT + "world/entity/raid/")
                            && !owner.startsWith(MINECRAFT + "world/entity/ai/village/")) && !owner.equals(MINECRAFT + "world/item/ItemStack")
                            && !owner.startsWith(MINECRAFT + "world/level/block/entity/")) worldMixins.add(type);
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
            if ((classes.get(name).access & (ACC_ABSTRACT | ACC_INTERFACE)) == 0 && !contributors.contains(name) && is(name, MOB)) {
                Verdict verdict;
                try {
                    verdict = new MobClosure(this).inspect(own(name));
                } catch (RuntimeException broken) {
                    LoggerFactory.getLogger(MobAnalysis.class).warn("Cannot analyse {}. Its mobs tick on Main", name, broken);
                    verdict = new Verdict(Kind.UNKNOWN, List.of(finding(Kind.UNKNOWN, name, broken.toString())), List.of(), UNPROTECTED, null, false);
                }
                mobs.get(owners.get(name)).put(name.replace('/', '.'), verdict);
            }
        }
        // Main fences the islands before a callback changes these. Another mob would change them beside this one.
        Map<String, Set<String>> sources = new HashMap<>();
        for (var entry : pending.entrySet()) {
            var types = mobs.get(owners.get(entry.getKey()));
            for (String field : entry.getValue()) {
                String owner = field.substring(0, field.lastIndexOf('.'));
                sources.computeIfAbsent(owners.get(entry.getKey()), k -> new HashSet<>()).add(owners.get(owner));
                if (!mobWrites.contains(field)) continue;
                boolean own = sameJar(entry.getKey(), owner);
                types.computeIfPresent(entry.getKey().replace('/', '.'), (k, v) -> v.main() ? v : new Verdict(v.kind,
                        List.of(finding(Kind.CLEAN, entry.getKey(), "another mob changes " + field)), List.of(), own ? READS : FOREIGN, v.data, own));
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
                        if (verdict.cooperative || verdict.main() || !is(entry.getKey().replace('.', '/'), target)) continue;
                        entry.setValue(new Verdict(verdict.kind, verdict.findings, verdict.changes,
                                "inherited shared state", verdict.data, true));
                    }
                }
            }
        }
        Map<String, Report> result = new HashMap<>();
        Map<String, Set<String>> participants = new HashMap<>();
        mobs.forEach((hash, types) -> {
            if (types.values().stream().anyMatch(v -> v.cooperative || !v.changes.isEmpty() || READS.equals(v.refusal))) participants.put(hash, new HashSet<>());
        });
        owners.forEach((name, hash) -> {
            var group = participants.get(hash);
            if (group != null) group.add(name.replace('/', '.'));
            sources.forEach((reader, from) -> {
                if (from.contains(hash) && participants.containsKey(reader)) participants.get(reader).add(name.replace('/', '.'));
            });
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

    /** A class for the client's thread. A server cannot even load it. */
    boolean client(ClassNode type) throws IOException {
        for (; type != null; type = lookup(type.superName)) {
            if (type.superName != null && type.superName.startsWith(MINECRAFT + "client/")
                    || type.interfaces.stream().anyMatch(name -> name.startsWith(MINECRAFT + "client/"))) return true;
        }
        return false;
    }

    /** Whether a mixin adds its fields to something that all islands share, not to an entity, a block entity or an item. */
    boolean addsToWorld(String mixin) { return worldMixins.contains(mixin); }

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

    Verdict verdict(ClassNode actor, Kind kind, List<Finding> findings, Set<String> changed, Set<String> read, List<DataUse> data) throws IOException {
        for (var finding : findings) {
            for (String reason : List.of(LOCK, ENGINE)) {
                if (finding.reason.startsWith(reason)) return new Verdict(kind, findings, List.of(), reason, data, false);
            }
        }
        for (String field : changed) {
            if (!sameJar(actor.name, field.substring(0, field.lastIndexOf('.')))) return new Verdict(kind, findings, List.of(), FOREIGN, data, false);
        }
        for (var use : data) if (!sameJar(actor.name, use.owner)) return new Verdict(kind, findings, List.of(), FOREIGN, data, false);
        if (kind == Kind.CLEAN) {
            var later = new ArrayList<String>();
            for (String field : read) if (changedLater(field)) later.add(field);
            if (!later.isEmpty()) {
                pending.put(actor.name, later);
                findings = new ArrayList<>(findings);
                for (String field : later) findings.add(finding(Kind.CLEAN, actor.name, field + " changes later"));
                return new Verdict(kind, findings, List.of(), READS, data, false);
            }
        }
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
 
    /** Whether the mod changes this collection, or hands it out, after its class was initialised. */
    private boolean changedLater(String field) throws IOException {
        Boolean known = later.get(field);
        if (known != null) return known;
        int split = field.lastIndexOf('.');
        String owner = field.substring(0, split), member = field.substring(split + 1);
        boolean result = false;
        for (String name : owners.keySet()) {
            if (!sameJar(name, owner) || !mentions(name, Set.of(member))) continue;
for (var method : own(name).methods) {
                if (!result && !(name.equals(owner) && method.name.equals("<clinit>"))) result = changes(name, method, owner, member);
            }
            if (result) break;
        }
        later.put(field, result);
        return result;
    }

    private boolean changes(String name, MethodNode method, String owner, String member) throws IOException {
        boolean uses = false;
        for (var op : method.instructions) {
            if (!field(op, owner, member)) continue;
            if (op.getOpcode() == PUTSTATIC || op.getOpcode() == PUTFIELD && !method.name.equals("<init>")) return true;
            uses = true;
        }
        if (!uses) return false;
        try {
            var frames = new Analyzer<>(new Views()).analyze(name, method);
            for (int i = 0; i < frames.length; i++) {
                var op = method.instructions.get(i);
                if (frames[i] == null) continue;
                int values = switch (op.getOpcode()) {
                    case INVOKEVIRTUAL, INVOKESPECIAL, INVOKEINTERFACE -> org.objectweb.asm.Type.getArgumentCount(((MethodInsnNode) op).desc) + 1;
                    case INVOKESTATIC -> org.objectweb.asm.Type.getArgumentCount(((MethodInsnNode) op).desc);
                    case INVOKEDYNAMIC -> org.objectweb.asm.Type.getArgumentCount(((InvokeDynamicInsnNode) op).desc);
                    case ARETURN, PUTFIELD, PUTSTATIC, AASTORE -> 1;
                    default -> op.getOpcode() >= IASTORE && op.getOpcode() <= SASTORE ? 3 : 0;
                };
                for (int k = 0; k < values; k++) {
                    if (op instanceof MethodInsnNode call && (k == values - 1 && op.getOpcode() != INVOKESTATIC ? SharedTypes.reads(call.owner, call.name, call.desc)
                            : SharedTypes.looks(call.owner, call.name))) continue;
                    for (var origin : frames[i].getStack(frames[i].getStackSize() - k - 1).insns) if (field(origin, owner, member)) return true;
                }
            }
            return false;
        } catch (AnalyzerException unreadable) {
            return true;
        }
    }

    private boolean field(AbstractInsnNode op, String owner, String member) throws IOException {
        if (!(op instanceof FieldInsnNode f) || !f.name.equals(member)) return false;
        if (f.owner.equals(owner)) return true;
        var declaring = declaring(f.owner, f.name, f.desc, false);
        return declaring != null && declaring.name.equals(owner);
    }

    /** Keeps the origin of a local copy, a view and an element. */
    private final class Views extends SourceInterpreter {
        Views() { super(ASM9); }
        private boolean fixed(MethodInsnNode call) {
            try {
                return SharedTypes.fixed(MobAnalysis.this, org.objectweb.asm.Type.getReturnType(call.desc))
                        || call.owner.startsWith("[") && SharedTypes.fixed(MobAnalysis.this, org.objectweb.asm.Type.getObjectType(call.owner).getElementType());
            } catch (IOException unreadable) {
                throw new java.io.UncheckedIOException(unreadable);
            }
        }
        @Override public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) { return value; }
        @Override public SourceValue unaryOperation(AbstractInsnNode insn, SourceValue value) {
            return insn.getOpcode() == CHECKCAST ? value : super.unaryOperation(insn, value);
        }
        @Override public SourceValue naryOperation(AbstractInsnNode insn, List<? extends SourceValue> values) {
            return insn instanceof MethodInsnNode call && !values.isEmpty() && !fixed(call) ? values.getFirst() : super.naryOperation(insn, values);
        }
    }

    /** A static field that holds a lambda without state. */
    boolean constant(FieldInsnNode read) {
        var type = known(read.owner) ? own(read.owner) : null;
        var init = type == null ? null : method(type, "<clinit>", "()V");
        if (init == null || type.fields.stream().noneMatch(f -> f.name.equals(read.name) && f.desc.equals(read.desc) && (f.access & ACC_FINAL) != 0)) return false;
        for (var op : init.instructions) {
            if (op instanceof FieldInsnNode store && store.getOpcode() == PUTSTATIC && store.name.equals(read.name) && store.owner.equals(read.owner)) {
                return store.getPrevious() instanceof InvokeDynamicInsnNode made && made.desc.startsWith("()")
                        || store.getPrevious() instanceof MethodInsnNode call && (call.owner.startsWith(MINECRAFT + "util/ByIdMap") || call.owner.equals("java/util/function/Predicate"));
            }
        }
        return false;
    }

    /** A map in access order moves the entry that a lookup finds, a weak one drops others. */
    boolean reorders(FieldInsnNode read) throws IOException {
        if (read.desc.endsWith("Iterator;")) return true;
        var type = known(read.owner) ? own(read.owner) : null;
        if (type == null) return false;
        if (reorders(type)) return true;
        for (var method : type.methods) {
            for (var op : method.instructions) {
                if (op.getOpcode() == PUTSTATIC && ((FieldInsnNode) op).name.equals(read.name) && op.getPrevious() instanceof MethodInsnNode call
                        && known(call.owner) && reorders(own(call.owner))) return true;
            }
        }
        return false;
    }

    private boolean reorders(ClassNode type) throws IOException {
        for (var method : type.methods) {
            for (var op : method.instructions) {
                if (op instanceof MethodInsnNode call && call.name.equals("<init>") && (call.owner.equals("java/util/LinkedHashMap") && call.desc.equals("(IFZ)V")
                        || call.owner.equals("java/util/WeakHashMap")
                        || known(call.owner) && is(call.owner, "java/util/LinkedHashMap"))) return true;
            }
        }
        return false;
    }

    /** Classes that name this member and may write it. */
    private Set<String> users(String owner, String member) {
        for (var field : own(owner).fields) {
            if (field.name.equals(member) && (field.access & ACC_FINAL) != 0) return Set.of(owner);
        }
        index();
        return users.getOrDefault(member, Set.of());
    }

    private void index() {
        if (users.isEmpty()) for (String name : owners.keySet()) {
            var data = bytes.get(name);
            if (data == null) {
                for (var method : own(name).methods) for (var op : method.instructions) {
                    if (op instanceof FieldInsnNode at) user(at.name, name);
                    else if (op instanceof InvokeDynamicInsnNode at) lambda(at.desc, name);
                }
                continue;
            }
            var reader = new ClassReader(data);
            char[] buffer = new char[reader.getMaxStringLength()];
            for (int i = 1; i < reader.getItemCount(); i++) {
                int offset = reader.getItem(i);
                int tag = offset == 0 ? 0 : reader.readByte(offset - 1);
                if (tag != 9 && tag != 18) continue;
                int member = reader.getItem(reader.readUnsignedShort(offset + 2));
                if (tag == 9) user(reader.readUTF8(member, buffer), name);
                else lambda(reader.readUTF8(member + 2, buffer), name);
            }
        }
    }

    private void lambda(String desc, String name) { user(org.objectweb.asm.Type.getReturnType(desc).getInternalName() + " lambda", name); }

    /** Every lambda in the pack that implements this interface of a mod. */
    List<InvokeDynamicInsnNode> lambdas(String type) {
        index();
        var result = new ArrayList<InvokeDynamicInsnNode>();
        for (String name : users.getOrDefault(type + " lambda", Set.of())) {
            for (var method : own(name).methods) for (var op : method.instructions) {
                if (op instanceof InvokeDynamicInsnNode made && org.objectweb.asm.Type.getReturnType(made.desc).getInternalName().equals(type)) result.add(made);
            }
        }
        return result;
    }

    private void user(String member, String name) {
        users.computeIfAbsent(member, _ -> new HashSet<>()).add(name);
    }

    /** Whether a method that no turn of the mob reaches puts an object into this field that the mob does not own. */
    String injected(String owner, String member, String desc, Set<MethodNode> traced) throws IOException {
        for (String name : users(owner, member)) {
            for (var method : own(name).methods) {
                boolean made = method.name.equals("<init>");
                if (made ? !is(name, ENTITY) : traced.contains(method)) continue;
                for (var op : method.instructions) {
                    if (op.getOpcode() != PUTFIELD || !((FieldInsnNode) op).desc.equals(desc) || !field(op, owner, member)) continue;
                    var value = op.getPrevious();
                    while (value.getOpcode() < 0 || value.getOpcode() == CHECKCAST) value = value.getPrevious();
                    if (value instanceof VarInsnNode || value instanceof FieldInsnNode || value.getOpcode() == AALOAD
                            || value instanceof MethodInsnNode call && !call.name.equals("<init>") && (known(call.owner)
                                || call.name.equals("get") && (call.owner.equals("java/util/List") || call.owner.equals("java/util/Map")))) return name;
                }
            }
        }
        return null;
    }

    /** Neither an object of this type nor anything in it can change. */
    boolean immutable(String name) throws IOException {
        Boolean known = immutable.get(name);
        if (known != null) return known;
        if (!known(name) || (classes.get(name).access & ACC_INTERFACE) != 0) return false;
        immutable.put(name, false);
        boolean result = true;
        for (var type = classes.get(name); result && type != null; type = classes.get(type.superName)) {
            for (var field : type.fields) {
                if ((field.access & ACC_STATIC) == 0) result &= (field.access & ACC_FINAL) != 0 && SharedTypes.fixed(this, org.objectweb.asm.Type.getType(field.desc));
            }
            if (!known(type.superName)) result &= Set.of("java/lang/Object", "java/lang/Record", "java/lang/Enum").contains(type.superName);
        }
        for (String child : children.getOrDefault(name, List.of())) result &= immutable(child);
        immutable.put(name, result);
        return result;
    }

    /** An interface that only lambdas implement. */
    boolean functional(String name) throws IOException {
        if ((classes.get(name).access & ACC_INTERFACE) == 0 || !children.getOrDefault(name, List.of()).isEmpty()) return false;
        return classes.get(name).methods.stream().filter(m -> (m.access & ACC_ABSTRACT) != 0).count() == 1;
    }

    /** A method that a mod or the loader adds to a class of the game. */
    boolean added(String owner, String name, String desc) throws IOException {
        if (!owner.startsWith(MINECRAFT)) return !owner.startsWith("java/");
        var types = new ArrayDeque<String>(List.of(owner));
        while (!types.isEmpty()) {
            var type = lookup(types.removeFirst());
            if (type == null) continue;
            if (method(type, name, desc) != null) return false;
            types.addAll(type.interfaces);
            if (type.superName != null) types.add(type.superName);
        }
        return true;
    }

    boolean isMixin(String name) { return contributors.contains(name); }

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

    /** Code of an installed mod. The loaders' own events are hooked like the engine. */
    boolean known(String name) {
        return owners.containsKey(name) && !name.startsWith("net/fabricmc/") && !name.startsWith("net/neoforged/");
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
        var interfaces = new ArrayDeque<String>();
        while (name != null) {
            ClassNode type = lookup(name);
            if (type == null) break;
            if (method) {
                if (method(type, member, descriptor) != null) return type;
            } else {
                for (FieldNode field : type.fields) {
                    if (field.name.equals(member) && field.desc.equals(descriptor)) return type;
                }
            }
            if (method && !name.startsWith(MINECRAFT)) interfaces.addAll(type.interfaces);
            name = type.superName;
        }
        while (!interfaces.isEmpty()) {
            var type = classes.get(interfaces.removeFirst());
            if (type == null) continue;
            var body = method(type, member, descriptor);
            if (body != null && (body.access & ACC_ABSTRACT) == 0) return type;
            interfaces.addAll(type.interfaces);
        }
        return null;
    }

    /** Whether the engine, the JDK, a library or another mod can call this method by a type of its own. */
    boolean calledFromOutside(ClassNode owner, MethodNode method) throws IOException {
        var types = new ArrayDeque<>(owner.interfaces);
        var visited = new HashSet<String>();
        types.add(owner.superName);
        while (!types.isEmpty()) {
            String name = types.removeFirst();
            if (name.equals("java/lang/Object") || name.equals("java/lang/Record") || name.equals("java/lang/Enum")) {
                if (Set.of("hashCode()I", "toString()Ljava/lang/String;", "equals(Ljava/lang/Object;)Z").contains(method.name + method.desc)) return true;
                continue;
            }
            if (!visited.add(name)) continue;
            var type = lookup(name);
            if (type == null) return true;
            if (!sameJar(owner.name, type.name) && method(type, method.name, method.desc) != null) return true;
            types.addAll(type.interfaces);
            if (type.superName != null) types.add(type.superName);
        }
        return false;
    }

    /** Bodies of the mods that a call can reach. */
    Set<ClassNode> targets(MethodInsnNode call) throws IOException {
        var targets = new LinkedHashSet<ClassNode>();
        var direct = declaring(call.owner, call.name, call.desc, true);
        if (direct != null && !direct.name.startsWith(MINECRAFT)) targets.add(own(direct.name));
        if (call.getOpcode() == INVOKEVIRTUAL || call.getOpcode() == INVOKEINTERFACE) {
            targets.addAll(implementations(call.owner, call.name, call.desc));
        }
        return targets;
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
            // A class can also inherit the body from a base that does not know the interface.
            for (; type != null; type = classes.get(type.superName)) {
                var body = method(type, member, descriptor);
                if (body == null) continue;
                if ((body.access & ACC_ABSTRACT) == 0 && !targets.contains(own(type.name))) targets.add(own(type.name));
                break;
            }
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

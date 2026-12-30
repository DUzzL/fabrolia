package com.axalotl.fabrolia.common.compat.mobs;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

import static org.objectweb.asm.ClassReader.SKIP_CODE;
import static org.objectweb.asm.ClassReader.SKIP_DEBUG;
import static org.objectweb.asm.ClassReader.SKIP_FRAMES;
import static org.objectweb.asm.Opcodes.ACC_ABSTRACT;
import static org.objectweb.asm.Opcodes.ACC_INTERFACE;

/** One jar is the closed part of the call graph. Never resolve a mod class through the VM. */
public final class MobAnalysis {
    public enum Kind { CLEAN, SCRATCH_ONLY, COLLECTIONS, COUNTERS, CHECK_THEN_ACT, UNKNOWN, NEEDS_MAIN }
    public record Finding(Kind kind, String source, String reason) {}
    public record Verdict(Kind kind, List<Finding> findings) {}
    public record Report(String hash, Map<String, Verdict> mobs) {}

    // Only keep results. Neither the jar nor the instruction trees survive the scan.
    private static final Map<String, Report> CACHE = new ConcurrentHashMap<>();
    private static final Map<String, ClassNode> VANILLA = new ConcurrentHashMap<>();
    static final String MINECRAFT = "net/minecraft/";
    static final String ENTITY = MINECRAFT + "world/entity/Entity";
    static final String MOB = MINECRAFT + "world/entity/Mob";
    private final Map<String, ClassNode> classes;
    private final Map<Finding, Finding> sharedFindings = new HashMap<>();

    MobAnalysis(Map<String, ClassNode> classes) {
        this.classes = classes;
    }

    public static Report scan(Path jar) throws IOException {
        String hash = hash(jar);
        Report hit = CACHE.get(hash);
        if (hit != null) return hit;
        Map<String, ClassNode> classes = new HashMap<>();
        try (var file = new JarFile(jar.toFile(), false, ZipFile.OPEN_READ, Runtime.version())) {
            var entries = file.versionedStream().iterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                if (!entry.getName().endsWith(".class") || entry.getName().startsWith("META-INF/")) continue;
                try (var in = file.getInputStream(entry)) {
                    var reader = new ClassReader(in);
                    var node = new ClassNode();
                    reader.accept(node, SKIP_DEBUG | SKIP_FRAMES);
                    if (classes.put(node.name, node) != null) throw new IOException("Duplicate class " + node.name);
                }
            }
        }
        var analysis = new MobAnalysis(classes);
        Map<String, Verdict> mobs = new HashMap<>();
        for (ClassNode node : classes.values()) {
            if ((node.access & (ACC_ABSTRACT | ACC_INTERFACE)) == 0 && analysis.is(node.name, MOB)) {
                mobs.put(node.name.replace('/', '.'), new MobClosure(analysis).inspect(node));
            }
        }
        Report report = new Report(hash, Map.copyOf(mobs));
        Report previous = CACHE.putIfAbsent(hash, report);
        return previous == null ? report : previous;
    }

    private static String hash(Path path) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        try (var input = new DigestInputStream(Files.newInputStream(path), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    // Packs can have hundreds of subclasses with the same AI, logging and network code.
    Finding finding(Kind kind, String source, String reason) {
        var finding = new Finding(kind, source, reason);
        return sharedFindings.computeIfAbsent(finding, key -> key);
    }

    ClassNode own(String name) {
        return classes.get(name);
    }

    ClassNode lookup(String name) throws IOException {
        if (name == null || !name.startsWith(MINECRAFT)) return own(name);
        ClassNode header = VANILLA.get(name);
        if (header != null) return header;
        try (var in = MobAnalysis.class.getResourceAsStream("/" + name + ".class")) {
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

    static MethodNode method(ClassNode owner, String name, String descriptor) {
        for (MethodNode method : owner.methods) {
            if (name.equals(method.name) && descriptor.equals(method.desc)) return method;
        }
        return null;
    }
}

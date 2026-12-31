package com.axalotl.fabrolia.common.compat.mobs;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.resources.Identifier;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

public final class MobAdmission {
    public enum Way { CLEAN, REWRITTEN, SHORT, ROUTED, COOPERATIVE, MAIN }
    public record Work(Identifier id, Way way, String reason, LongAdder turns, LongAdder requests) {
        public Work(Identifier id, Way way, String reason) { this(id, way, reason, new LongAdder(), new LongAdder()); }
    }

    private static volatile MobAdmission active = new MobAdmission(false, Set.of(), Map.of());
    private final boolean enabled;
    private final Set<String> exclusions;
    private final Map<String, MobAnalysis.Report> origins;
    private final Map<Identifier, Work> observed = new ConcurrentHashMap<>();
    private final Set<MobAnalysis.Transform> verified = ConcurrentHashMap.newKeySet();
    private final Set<String> participating = ConcurrentHashMap.newKeySet();
    private final Set<String> callbacks = ConcurrentHashMap.newKeySet();
    private final Set<String> quarantined = ConcurrentHashMap.newKeySet();
    private final Set<String> patched;

    MobAdmission(boolean enabled, Set<String> exclusions, Map<String, MobAnalysis.Report> origins) {
        this.enabled = enabled;
        this.exclusions = Set.copyOf(exclusions);
        this.origins = Map.copyOf(origins);
        var targets = new java.util.HashSet<String>();
        for (var report : origins.values()) {
            targets.addAll(report.patched());
            if (!report.patched().isEmpty() || report.mobs().values().stream().anyMatch(MobAnalysis.Verdict::cooperative)) {
                participating.add(report.hash());
                callbacks.addAll(report.classes());
            }
        }
        this.patched = Set.copyOf(targets);
    }

    public static void start(Stream<Path> jars, UnaryOperator<String> intermediary) {
        var reports = new HashMap<String, MobAnalysis.Report>();
        boolean enabled = FabroliaConfig.islandModdedMobs;
        if (enabled) {
            var paths = jars.distinct().filter(path -> path.getFileSystem() == FileSystems.getDefault()
                    && Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar")).toList();
            try {
                for (var entry : MobAnalysis.scanPack(paths, intermediary).entrySet()) {
                    reports.put(entry.getKey().toUri().toURL().toExternalForm(), entry.getValue());
                }
            } catch (IOException | IllegalArgumentException failure) {
                LoggerFactory.getLogger(MobAdmission.class).warn("Cannot analyse the mod hierarchy; keeping its mobs on Main", failure);
            }
        }
        active = new MobAdmission(enabled, FabroliaConfig.islandModdedMobExclusions, reports);
    }

    public static MobAdmission current() { return active; }
    public boolean patched(Class<?> type) { return !patched.isEmpty() && patched.contains(type.getName()); }
    public boolean hasQuarantine() { return !quarantined.isEmpty(); }
    public boolean quarantined(Identifier id) { return !quarantined.isEmpty() && quarantined.contains(key(id)); }
    public boolean quarantine(Identifier id) { return quarantined.add(key(id)); }
    private static String key(Identifier id) {
        return id.getNamespace().equals("minecraft") ? id.toString() : id.getNamespace();
    }
    public boolean guards(String source) {
        if (callbacks.isEmpty()) return false;
        if (source.endsWith("Event.Pre") || source.endsWith("Event.Post")) return true;
        if (callbacks.contains(source)) return true;
        int end = source.lastIndexOf('.');
        return end > 0 && callbacks.contains(source.substring(0, end));
    }

    public boolean admits(Class<?> type, Identifier id) {
        return work(type, id).way != Way.MAIN && !quarantined(id);
    }

    public Work work(Class<?> type, Identifier id) {
        var known = observed.get(id);
        if (known != null) return known;
        var work = decide(type, id);
        var existing = observed.putIfAbsent(id, work);
        return existing == null ? work : existing;
    }

    private MobAnalysis.Report origin(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        return source == null || source.getLocation() == null ? null : origins.get(source.getLocation().toExternalForm());
    }

    private Work decide(Class<?> type, Identifier id) {
        if (!enabled) return new Work(id, Way.MAIN, "disabled");
        if (!exclusions.isEmpty() && (exclusions.contains(id.toString()) || exclusions.contains(id.getNamespace() + ":*"))) {
            return new Work(id, Way.MAIN, "excluded");
        }
        if (patched(type)) return new Work(id, Way.COOPERATIVE, "patched base");
        var report = origin(type);
        if (report == null) return new Work(id, Way.MAIN, "unknown jar");
        var verdict = report.mobs().get(type.getName());
        if (verdict == null) return new Work(id, Way.MAIN, "unknown hierarchy");
        if (verdict.main()) return new Work(id, Way.MAIN, verdict.refusal());
        if (!verdict.cooperative() && verdict.kind() == MobAnalysis.Kind.CLEAN) {
            if (verdict.refusal() != null) guard(report);
            return new Work(id, Way.CLEAN, "");
        }
        boolean opaque = verdict.cooperative();
        Way way = verdict.changes().isEmpty() ? Way.ROUTED : Way.REWRITTEN;
        for (var change : verdict.changes()) {
            if (!verified.contains(change)) {
                try {
                    var helper = Class.forName(change.target(), false, type.getClassLoader());
                    var origin = origin(helper);
                    if (origin == null || !origin.hash().equals(change.origin()) || !MobRewrite.applied(change)) opaque = true;
                    else verified.add(change);
                } catch (ClassNotFoundException | LinkageError absent) {
                    opaque = true;
                }
            }
            if (change.mode() == MobAnalysis.Mode.ROUTE) way = Way.ROUTED;
            else if (way != Way.ROUTED && change.mode() != MobAnalysis.Mode.REWRITE) way = Way.SHORT;
        }
        if (opaque) {
            guard(report);
            way = Way.COOPERATIVE;
        }
        return new Work(id, way, verdict.refusal());
    }

    /** Main stops the islands before it runs code of this mod. */
    private void guard(MobAnalysis.Report report) {
        if (participating.add(report.hash())) callbacks.addAll(report.classes());
    }

    public String status() {
        boolean restart = enabled != FabroliaConfig.islandModdedMobs || !exclusions.equals(FabroliaConfig.islandModdedMobExclusions);
        return (enabled ? "on" : "off") + (restart ? " (restart required)" : "");
    }

    public Map<Identifier, Work> observed() { return Map.copyOf(observed); }

    public Map<String, String> byMod() {
        Map<String, TreeMap<String, Integer>> grouped = new TreeMap<>();
        observed.forEach((id, work) -> grouped.computeIfAbsent(id.getNamespace(), k -> new TreeMap<>())
                .merge(quarantined(id) ? "watchdog" : work.way == Way.MAIN ? work.reason : work.way.name(), 1, Integer::sum));
        Map<String, String> lines = new TreeMap<>();
        grouped.forEach((mod, counts) -> {
            int total = counts.values().stream().mapToInt(Integer::intValue).sum();
            int direct = counts.getOrDefault("CLEAN", 0) + counts.getOrDefault("REWRITTEN", 0);
            int routed = counts.getOrDefault("ROUTED", 0);
            int full = counts.getOrDefault("COOPERATIVE", 0);
            int locked = full + counts.getOrDefault("SHORT", 0);
            int admitted = direct + routed + locked;
            for (var way : Way.values()) counts.remove(way.name());
            var line = new StringBuilder().append(admitted).append('/').append(total).append(" islands, ")
                    .append(locked).append(" locked");
            if (full != 0) line.append(" (").append(full).append(" whole)");
            if (routed != 0) line.append(", ").append(routed).append(" routed");
            line.append(", ").append(total - admitted).append(" Main");
            counts.forEach((reason, n) -> line.append("; ").append(n).append(' ').append(reason));
            lines.put(mod, line.toString());
        });
        return lines;
    }
}

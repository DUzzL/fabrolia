package com.axalotl.fabrolia.common.compat.mobs;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.resources.Identifier;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/** A tracker and its tick must make the same decision until shutdown. A config reload cannot move either. */
public final class MobAdmission {
    private static volatile MobAdmission active = new MobAdmission(false, Set.of(), Map.of());
    private final boolean enabled;
    private final Set<String> exclusions;
    private final Map<String, MobAnalysis.Report> origins;
    private final Map<Identifier, String> reasons = new ConcurrentHashMap<>();
    private final Set<MobAnalysis.Transform> verified = ConcurrentHashMap.newKeySet();

    MobAdmission(boolean enabled, Set<String> exclusions, Map<String, MobAnalysis.Report> origins) {
        this.enabled = enabled;
        this.exclusions = Set.copyOf(exclusions);
        this.origins = Map.copyOf(origins);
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

    public static MobAdmission current() {
        return active;
    }

    public boolean admits(Class<?> type, Identifier id) {
        String reason = reason(type, id);
        reasons.putIfAbsent(id, reason);
        return reason.equals("clean") || reason.equals("rewritten") || reason.equals("locked");
    }

    private String reason(Class<?> type, Identifier id) {
        if (!enabled) return "disabled";
        if (!exclusions.isEmpty() && (exclusions.contains(id.toString()) || exclusions.contains(id.getNamespace() + ":*"))) {
            return "excluded";
        }
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) return "unknown source";
        var report = origins.get(source.getLocation().toExternalForm());
        if (report == null) return "unknown jar or hierarchy";
        var verdict = report.mobs().get(type.getName());
        if (verdict == null) return "unknown hierarchy";
        if (verdict.kind() == MobAnalysis.Kind.CLEAN) return "clean";
        if (!verdict.changes().isEmpty()) {
            for (var change : verdict.changes()) {
                if (verified.contains(change)) continue;
                try {
                    var helper = Class.forName(change.target(), false, type.getClassLoader());
                    var code = helper.getProtectionDomain().getCodeSource();
                    if (code == null || code.getLocation() == null) return "unknown helper source";
                    var origin = origins.get(code.getLocation().toExternalForm());
                    if (origin == null || !origin.hash().equals(change.origin())) return "helper origin mismatch";
                } catch (ClassNotFoundException absent) {
                    return "missing helper";
                }
                if (!MobRewrite.applied(change)) return "transform not applied";
                verified.add(change);
            }
            for (var change : verdict.changes()) if (change.mode() != MobAnalysis.Mode.REWRITE) return "locked";
            return "rewritten";
        }
        return mainReason(verdict);
    }

    private static String mainReason(MobAnalysis.Verdict verdict) {
        boolean command = false, world = false, remote = false, other = false;
        for (var finding : verdict.findings()) {
            if (finding.kind() != MobAnalysis.Kind.NEEDS_MAIN) continue;
            var reason = finding.reason();
            if (reason.contains("Command")) command = true;
            else if (reason.startsWith("shared world")) world = true;
            else if (reason.startsWith("remote entity")) remote = true;
            else if (!reason.startsWith("mod SavedData ")) other = true;
        }
        if (command) return "command" + (world ? " + world static" : "") + (verdict.data().isEmpty() ? "" : " + SavedData");
        if (remote) return "remote write";
        if (world) return "world static";
        if (other) return "server task or wait";
        if (!verdict.data().isEmpty()) {
            var data = verdict.data().getFirst();
            String cause = verdict.refusal() == null ? "unresolved calls" : verdict.refusal();
            String activity = data.tick().equals("none") ? "callback " + data.access() : "tick " + data.tick();
            return data.scope().name().toLowerCase(Locale.ROOT) + " SavedData (" + activity + "; " + cause + ")";
        }
        if (verdict.refusal() != null) return verdict.refusal();
        return verdict.kind().name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    public String status() {
        boolean restart = enabled != FabroliaConfig.islandModdedMobs || !exclusions.equals(FabroliaConfig.islandModdedMobExclusions);
        return (enabled ? "on" : "off") + (restart ? " (restart required)" : "");
    }

    public Map<String, String> byMod() {
        Map<String, TreeMap<String, Integer>> grouped = new TreeMap<>();
        reasons.forEach((id, reason) -> grouped.computeIfAbsent(id.getNamespace(), k -> new TreeMap<>()).merge(reason, 1, Integer::sum));
        Map<String, String> lines = new TreeMap<>();
        grouped.forEach((mod, counts) -> {
            int locked = counts.getOrDefault("locked", 0);
            int admitted = counts.getOrDefault("clean", 0) + counts.getOrDefault("rewritten", 0) + locked;
            int total = counts.values().stream().mapToInt(Integer::intValue).sum();
            counts.remove("clean");
            counts.remove("rewritten");
            counts.remove("locked");
            var line = new StringBuilder().append(admitted).append('/').append(total).append(" islands, ")
                    .append(locked).append(" locked, ").append(total - admitted).append(" Main");
            counts.forEach((reason, n) -> line.append("; ").append(n).append(' ').append(reason));
            lines.put(mod, line.toString());
        });
        return lines;
    }
}

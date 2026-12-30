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
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/** A tracker and its tick must make the same decision until shutdown. A config reload cannot move either. */
public final class MobAdmission {
    private static volatile MobAdmission active = new MobAdmission(false, Set.of(), Map.of());
    private final boolean enabled;
    private final Set<String> exclusions;
    private final Map<String, MobAnalysis.Report> origins;
    private final Map<Identifier, String> reasons = new ConcurrentHashMap<>();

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
                    if (!entry.getValue().mobs().isEmpty()) {
                        reports.put(entry.getKey().toUri().toURL().toExternalForm(), entry.getValue());
                    }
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
        return reason.equals("clean");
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
        for (var finding : verdict.findings()) {
            if (finding.kind() == verdict.kind()) return verdict.kind() + ": " + finding.reason();
        }
        return "mixed shared state";
    }

    public String status() {
        boolean restart = enabled != FabroliaConfig.islandModdedMobs || !exclusions.equals(FabroliaConfig.islandModdedMobExclusions);
        return (enabled ? "on" : "off") + (restart ? " (restart required)" : "");
    }

    public Map<String, String> byMod() {
        Map<String, Map<String, Integer>> grouped = new TreeMap<>();
        reasons.forEach((id, reason) -> grouped.computeIfAbsent(id.getNamespace(), k -> new TreeMap<>()).merge(reason, 1, Integer::sum));
        Map<String, String> lines = new TreeMap<>();
        grouped.forEach((mod, counts) -> {
            int admitted = counts.getOrDefault("clean", 0);
            int total = counts.values().stream().mapToInt(Integer::intValue).sum();
            counts.remove("clean");
            String example = counts.isEmpty() ? "" : "; Main: " + counts.keySet().iterator().next();
            lines.put(mod, admitted + "/" + total + " observed types eligible" + example);
        });
        return lines;
    }
}

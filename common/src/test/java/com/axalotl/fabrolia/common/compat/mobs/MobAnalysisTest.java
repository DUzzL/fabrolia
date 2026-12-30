package com.axalotl.fabrolia.common.compat.mobs;

import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;

import static com.axalotl.fabrolia.common.compat.mobs.MobAnalysis.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class MobAnalysisTest {
    private static class Local extends Mob {
        Local() { super(null, null); }
        private int age;
        @Override public void tick() { age++; }
    }

    private static final class UnsafeMob extends Local {
        @Override protected void registerGoals() { goalSelector.addGoal(0, new UnsafeGoal()); }
    }

    private static final class UnsafeGoal extends Goal {
        @Override public boolean canUse() { return true; }
        @Override public void tick() { Shared.touch(); }
    }

    private static final class Shared {
        static final Vector3f scratch = new Vector3f();
        static final HashMap<Integer, Integer> cache = new HashMap<>();
        static int turns;
        static void touch() {
            scratch.set(0, 0, 0);
            if (!cache.containsKey(turns)) cache.put(turns, turns);
            turns++;
        }
    }

    private static final class Dynamic extends Local {
        @Override public void tick() {
            Runnable r = Shared::touch;
            r.run();
        }
    }

    private static final class Foreign extends Local {
        @Override public void push(Entity other) { other.setDeltaMovement(1, 2, 3); }
    }

    private static final class Remote extends Local {
        @Override public void customServerAiStep(ServerLevel world) {
            Local other = (Local) world.getEntity(getUUID());
            Runnable change = () -> other.age++;
            change.run();
        }
    }

    private static final class Memo extends Local {
        private static final Map<Integer, Integer> lengths = new ConcurrentHashMap<>();
        @Override public void tick() { lengths.computeIfAbsent(getId(), n -> n + 1); }
    }

    private static final class Plain extends Local {
        private static final Map<Integer, Integer> lengths = new HashMap<>();
        @Override public void tick() { lengths.computeIfAbsent(getId(), n -> n + 1); }
    }

    private static final class Aliases extends Local {
        private static final Map<Integer, Integer> values = new HashMap<>();
        private static final Vector3f position = new Vector3f();
        private static Map<Integer, Integer> cache() { return values; }
        @Override public void tick() {
            cache().put(1, 1);
            position.x = 3;
        }
    }

    @Test void tracesGetterAliasesAndDirectLibraryFieldWrites(@TempDir Path temp) throws IOException {
        var jar = temp.resolve("aliases.jar");
        writeJar(jar, Local.class, Aliases.class);
        var verdict = MobAnalysis.scan(jar).mobs().get(Aliases.class.getName());
        assertEquals(CHECK_THEN_ACT, verdict.kind());
        assertEquals(Set.of(COLLECTIONS, SCRATCH_ONLY), verdict.findings().stream()
                .map(MobAnalysis.Finding::kind).collect(Collectors.toSet()));
        assertTrue(verdict.cooperative(), "moving a getter to Main would still expose the mutable map");
    }

    private interface Tracker {
        WeakHashMap<Object, String> labels = new WeakHashMap<>();
        default String trackedLabel() { return labels.get(this); }
    }

    private static final class Tracked extends Local implements Tracker {}

    @Test void inheritedTrackerCallbacksCanWriteEvenOnLookup(@TempDir Path temp) throws IOException {
        var jar = temp.resolve("tracker.jar");
        writeJar(jar, Local.class, Tracker.class, Tracked.class);
        var verdict = MobAnalysis.scan(jar).mobs().get(Tracked.class.getName());
        assertEquals(CHECK_THEN_ACT, verdict.kind());
        assertTrue(verdict.findings().stream().anyMatch(f -> f.reason().contains("Tracker.labels")));
    }

    private static final class Commands extends Local {
        @Override public void aiStep() { level().getServer().halt(false); }
    }

    @Test void followsInstalledGoalsAndStaticHelpersAndSeparatesReceivers(@TempDir Path temp) throws IOException {
        var jar = temp.resolve("creatures.jar");
        writeJar(jar, Local.class, UnsafeMob.class, UnsafeGoal.class, Shared.class, Dynamic.class, Foreign.class, Commands.class);
        var report = MobAnalysis.scan(jar);
        assertEquals(CLEAN, report.mobs().get(Local.class.getName()).kind());
        var planted = report.mobs().get(UnsafeMob.class.getName());
        assertEquals(CHECK_THEN_ACT, planted.kind(), planted.toString());
        assertEquals(Set.of(SCRATCH_ONLY, COLLECTIONS, COUNTERS, CHECK_THEN_ACT),
                planted.findings().stream().map(MobAnalysis.Finding::kind).collect(Collectors.toSet()));
        assertEquals(CHECK_THEN_ACT, report.mobs().get(Dynamic.class.getName()).kind());
        assertEquals(CLEAN, report.mobs().get(Foreign.class.getName()).kind());
        assertEquals(NEEDS_MAIN, report.mobs().get(Commands.class.getName()).kind());
        assertSame(report, MobAnalysis.scan(Files.copy(jar, temp.resolve("renamed.jar"))));
        writeJar(jar, Local.class, UnsafeMob.class, UnsafeGoal.class);
        assertEquals(UNKNOWN, MobAnalysis.scan(jar).mobs().get(UnsafeMob.class.getName()).kind(),
                "a missing helper in a replacement jar invalidates the proof");
    }

    @Test void nestedClassesUseDependencyBasesAndKeepCapturedRemoteOrigins(@TempDir Path temp) throws IOException {
        var base = temp.resolve("base.jar");
        var inside = temp.resolve("inside.jar");
        var pack = temp.resolve("mods.jar");
        writeJar(base, Local.class);
        writeJar(inside, Remote.class, Memo.class, Plain.class);
        try (var out = new JarOutputStream(Files.newOutputStream(pack))) {
            out.putNextEntry(new JarEntry("META-INF/jars/creatures.jar"));
            Files.copy(inside, out);
        }
        var report = MobAnalysis.scanPack(List.of(pack, base), name -> name).get(pack);
        assertEquals(NEEDS_MAIN, report.mobs().get(Remote.class.getName()).kind());
        assertEquals(CLEAN, report.mobs().get(Memo.class.getName()).kind());
        assertEquals(COLLECTIONS, report.mobs().get(Plain.class.getName()).kind());
    }

    @Test void extractionDoesNotTurnNestedModCodeIntoATrustedLibrary(@TempDir Path temp) throws IOException {
        var child = temp.resolve("extracted.jar");
        var outer = temp.resolve("parent.jar");
        writeJar(child, UnsafeGoal.class, Shared.class);
        try (var jar = new JarOutputStream(Files.newOutputStream(outer))) {
            jar.putNextEntry(new JarEntry("META-INF/jars/inner.jar"));
            Files.copy(child, jar);
            for (var type : List.of(Local.class, UnsafeMob.class)) {
                var resource = type.getName().replace('.', '/') + ".class";
                jar.putNextEntry(new JarEntry(resource));
                try (var input = type.getResourceAsStream("/" + resource)) {
                    input.transferTo(jar);
                }
            }
        }
        var reports = MobAnalysis.scanPack(List.of(child, outer), name -> name);
        assertEquals(CHECK_THEN_ACT, reports.get(outer).mobs().get(UnsafeMob.class.getName()).kind());
    }

    @Test void admissionRequiresTheScannedOriginAndHonoursNamespaceAndTypeVetoes(@TempDir Path temp) throws IOException {
        var jar = temp.resolve("creatures.jar");
        writeJar(jar, Local.class, Commands.class);
        var report = MobAnalysis.scan(jar);
        var origin = Local.class.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
        var id = Identifier.parse("pond:catfish");
        var other = Identifier.parse("pond:koi");
        var policy = new MobAdmission(true, Set.of("pond:koi"), Map.of(origin, report));
        assertTrue(policy.admits(Local.class, id));
        assertFalse(policy.admits(Local.class, other));
        assertTrue(policy.admits(Commands.class, Identifier.parse("pond:piranha")));
        String status = policy.byMod().get("pond");
        assertTrue(status.contains("2/3 islands") && status.contains("1 Main"));
        assertTrue(status.contains("1 excluded") && status.contains("1 whole"));
        assertTrue(policy.quarantine(Identifier.parse("pond:piranha")));
        assertFalse(policy.admits(Local.class, id));
        assertTrue(new MobAdmission(true, Set.of(), Map.of(origin, report)).admits(Local.class, id));
        assertTrue(policy.quarantine(Identifier.parse("minecraft:parrot")));
        assertFalse(policy.quarantined(Identifier.parse("minecraft:player")));
        assertFalse(new MobAdmission(false, Set.of(), Map.of(origin, report)).admits(Local.class, id));
        assertFalse(new MobAdmission(true, Set.of("pond:*"), Map.of(origin, report)).admits(Local.class, id));
        assertFalse(new MobAdmission(true, Set.of(), Map.of("file:/shadow.jar", report)).admits(Local.class, id));
    }

    private static void writeJar(Path path, Class<?>... classes) throws IOException {
        try (var output = new JarOutputStream(Files.newOutputStream(path))) {
            for (var type : classes) {
                String resource = type.getName().replace('.', '/') + ".class";
                output.putNextEntry(new JarEntry(resource));
                try (var input = type.getResourceAsStream("/" + resource)) {
                    input.transferTo(output);
                }
            }
        }
    }
}

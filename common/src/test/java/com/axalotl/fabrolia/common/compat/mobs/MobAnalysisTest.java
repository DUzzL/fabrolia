package com.axalotl.fabrolia.common.compat.mobs;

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
import java.util.Set;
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

    private static final class Commands extends Local {
        @Override public void aiStep() { level().getServer().getCommands(); }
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
        assertEquals(UNKNOWN, report.mobs().get(Dynamic.class.getName()).kind());
        assertEquals(NEEDS_MAIN, report.mobs().get(Foreign.class.getName()).kind());
        assertEquals(NEEDS_MAIN, report.mobs().get(Commands.class.getName()).kind());
        assertSame(report, MobAnalysis.scan(Files.copy(jar, temp.resolve("renamed.jar"))));
        writeJar(jar, Local.class, UnsafeMob.class, UnsafeGoal.class);
        assertEquals(UNKNOWN, MobAnalysis.scan(jar).mobs().get(UnsafeMob.class.getName()).kind(),
                "a missing helper in a replacement jar invalidates the proof");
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

package com.axalotl.fabrolia.common.utils;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class C2meRegionalHolderCompatibilityTest {
    @ParameterizedTest
    @ValueSource(strings = {"1.0.4", "1.2.3"})
    void admitsOnlyTheReviewedOverclockedMembers(String release) throws IOException {
        String dirs = System.getProperty("fabrolia.modJars", "");
        File artifact = null;
        for (String directory : dirs.split(File.pathSeparator)) {
            var found = new File(directory, "chunkgen-overclocked-" + release + ".jar");
            if (found.isFile()) { artifact = found; break; }
        }
        assumeTrue(artifact != null, "reviewed Overclocked artifact is required");
        String probe = "com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meRegionalHolderProbeMixin";
        String members = "io.github.furrymileon.overclocked.mixin.members.";
        var scheduler = Set.of(probe, members + C2meRegionalHolderCompatibility.SCHEDULER);
        var table = Set.of(members + C2meRegionalHolderCompatibility.SCHEDULER + "_1");
        String tableDelta = "overclocked/com/ishland/flowsched/scheduler/StatusAdvancingScheduler$1.members";
        try (var zip = new ZipFile(artifact)) {
            boolean[] changed = {false};
            ClassLoader classes = new ClassLoader(getClass().getClassLoader()) {
                @Override public InputStream getResourceAsStream(String path) {
                    if (changed[0] && path.equals(tableDelta)) return new ByteArrayInputStream(new byte[] {0});
                    var entry = zip.getEntry(path);
                    try {
                        return entry == null ? super.getResourceAsStream(path) : zip.getInputStream(entry);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            };
            assertTrue(C2meRegionalHolderCompatibility.supportedMixins(classes, scheduler, table));
            assertFalse(C2meRegionalHolderCompatibility.supportedMixins(classes, scheduler,
                    Set.of(table.iterator().next(), "example.OtherTableMixin")));
            changed[0] = true;
            assertFalse(C2meRegionalHolderCompatibility.supportedMixins(classes, scheduler, table));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".159.jar", ".175.jar"})
    void admitsAuditedArtifactsButNotAChangedTable(String release) throws IOException {
        String dirs = System.getProperty("fabrolia.modJars", "");
        File artifact = null;
        for (String dir : dirs.split(File.pathSeparator)) {
            File[] jars = new File(dir).listFiles((ignored, name) -> name.startsWith("c2me-fabric-mc")
                    && name.endsWith(release));
            if (jars != null && jars.length > 0) {
                artifact = jars[0];
                break;
            }
        }
        assumeTrue(artifact != null, "optional C2ME artifact " + release);
        Map<String, byte[]> resources = new HashMap<>();
        try (var bundle = new ZipFile(artifact)) {
            for (var entry : bundle.stream().filter(e -> e.getName().contains("c2me-fabric-base-")
                    || e.getName().contains("c2me-fabric-rewrites-chunk-system-")).toList()) {
                try (var part = new ZipInputStream(bundle.getInputStream(entry))) {
                    for (var member = part.getNextEntry(); member != null; member = part.getNextEntry()) {
                        String name = member.getName();
                        if (name.contains("StatusAdvancingScheduler") || name.endsWith("TheChunkSystem.class")
                                || name.endsWith("MixinThreadedAnvilChunkStorage.class")) {
                            resources.put(name, part.readAllBytes());
                        }
                    }
                }
            }
        }
        ClassLoader classes = new ClassLoader(getClass().getClassLoader()) {
            @Override
            public InputStream getResourceAsStream(String name) {
                byte[] fromMod = resources.get(name);
                return fromMod == null ? super.getResourceAsStream(name) : new ByteArrayInputStream(fromMod);
            }
        };
        assertTrue(C2meRegionalHolderCompatibility.supportedLayout(classes), artifact.getName());
        resources.put(C2meRegionalHolderCompatibility.TABLE.replace('.', '/') + ".class", new byte[] {0});
        assertFalse(C2meRegionalHolderCompatibility.supportedLayout(classes));
    }
}

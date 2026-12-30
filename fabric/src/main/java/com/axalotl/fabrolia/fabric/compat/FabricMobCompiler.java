package com.axalotl.fabrolia.fabric.compat;

import com.axalotl.fabrolia.common.compat.mobs.MobAdmission;
import com.axalotl.fabrolia.common.compat.mobs.MobAnalysis;
import com.axalotl.fabrolia.common.compat.mobs.MobRewrite;
import com.electronwill.nightconfig.toml.TomlParser;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.objectweb.asm.Opcodes.*;

/** Mixin needs the target names before the first mob loads. Generate only the empty selector, never a mod class. */
public final class FabricMobCompiler {
    private static final String SELECTOR = "mobstate.IslandMobMixin";
    private static final String PACKAGE = "com.axalotl.fabrolia.fabric.mixin.";
    private static final Map<String, MobAnalysis.Transform> plans = new TreeMap<>();

    private FabricMobCompiler() {}

    private static List<Path> paths() {
        var mods = FabricLoader.getInstance().getAllMods();
        var installed = mods.stream().filter(mod -> !mod.getMetadata().getType().equals("builtin"))
                .map(mod -> mod.getOrigin()).filter(origin -> origin.getKind() == ModOrigin.Kind.PATH)
                .flatMap(origin -> origin.getPaths().stream());
        // A nested mod's code source is the loader's extracted jar, not the parent archive.
        var nested = mods.stream().filter(mod -> mod.getOrigin().getKind() == ModOrigin.Kind.NESTED)
                .flatMap(mod -> mod.getRootPaths().stream()).map(path -> path.toUri().toString())
                .filter(uri -> uri.startsWith("jar:file:") && uri.endsWith("!/"))
                .map(uri -> Path.of(URI.create(uri.substring(4, uri.length() - 2))));
        return Stream.concat(nested, installed).distinct()
                .filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar")).toList();
    }

    private static String mapped(String name) {
        var mappings = FabricLoader.getInstance().getMappingResolver();
        if (!mappings.getNamespaces().contains("intermediary")) return name;
        return mappings.mapClassName("intermediary", name.replace('/', '.')).replace('.', '/');
    }

    public static void start() { MobAdmission.start(paths().stream(), FabricMobCompiler::mapped); }

    public static List<String> selectors() {
        var loader = FabricLoader.getInstance();
        try {
            var path = loader.getConfigDir().resolve("fabrolia.toml");
            if (Files.isRegularFile(path)) {
                try (var reader = Files.newBufferedReader(path)) {
                    var config = new TomlParser().parse(reader);
                    if (Boolean.FALSE.equals(config.get("islandModdedMobs"))) return List.of();
                }
            }
            var launcher = FabricLauncherBase.getLauncher();
            for (var report : MobAnalysis.scanPack(paths(), FabricMobCompiler::mapped).values()) {
                for (var verdict : report.mobs().values()) {
                    for (var change : verdict.changes()) {
                        if (!launcher.isClassLoaded(change.target())) plans.merge(change.target(), change, MobRewrite::combine);
                    }
                }
            }
            var result = new ArrayList<String>();
            for (boolean api : new boolean[]{false, true}) {
                var selected = plans.values().stream().filter(plan -> (plan.mode() == MobAnalysis.Mode.INTERFACE_LOCK) == api).toList();
                if (selected.isEmpty()) continue;
                String selector = api ? SELECTOR + "Interface" : SELECTOR;
                install(selector, api, selected);
                result.add(selector);
            }
            return result;
        } catch (IOException | IllegalArgumentException failure) {
            LoggerFactory.getLogger(FabricMobCompiler.class).warn("Cannot select mob rewrites; affected types stay on Main", failure);
            return List.of();
        }
    }

    private static void install(String selector, boolean api, List<MobAnalysis.Transform> selected) throws IOException {
            String binary = PACKAGE + selector;
            var writer = new ClassWriter(0);
            String internal = binary.replace('.', '/');
            writer.visit(V25, ACC_PUBLIC | ACC_ABSTRACT | (api ? ACC_INTERFACE : ACC_SUPER), internal, null, "java/lang/Object", null);
            writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Pseudo;", false).visitEnd();
            var mixin = writer.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false);
            mixin.visit("remap", false);
            mixin.visit("priority", 1);
            var targets = mixin.visitArray("targets");
            for (var change : selected) targets.visit(null, change.target());
            targets.visitEnd();
            mixin.visitEnd();
            writer.visitEnd();
            var root = Files.createTempDirectory(Files.createDirectories(FabricLoader.getInstance().getGameDir().resolve(".fabric")), "mob-selector-");
            Path file = root.resolve(internal + ".class");
            Files.createDirectories(file.getParent());
            Path current = root;
            for (Path part : root.relativize(file)) {
                current.toFile().deleteOnExit();
                current = current.resolve(part);
            }
            file.toFile().deleteOnExit();
            Files.write(file, writer.toByteArray());
            FabricLauncherBase.getLauncher().addToClassPath(root, binary);
    }

    public static void apply(String target, ClassNode node, String mixin) {
        if (!mixin.equals(PACKAGE + SELECTOR) && !mixin.equals(PACKAGE + SELECTOR + "Interface")) return;
        if (!MobRewrite.apply(node, plans.get(target))) {
            LoggerFactory.getLogger(FabricMobCompiler.class).warn("{} changed since analysis; keeping it on Main", target);
        }
    }
}

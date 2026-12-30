package com.axalotl.fabrolia.neoforge.compat;

import com.axalotl.fabrolia.common.compat.mobs.MobAnalysis;
import com.axalotl.fabrolia.common.compat.mobs.MobRewrite;
import com.axalotl.fabrolia.mobprocessor.MobClassProcessor;
import com.electronwill.nightconfig.toml.TomlParser;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.FMLPaths;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.function.Predicate;

public final class NeoForgeMobCompiler implements IMixinConfigPlugin {
    @Override public void onLoad(String mixinPackage) {
        var plans = new HashMap<String, Predicate<ClassNode>>();
        var path = FMLPaths.CONFIGDIR.get().resolve("fabrolia.toml");
        try {
            if (Files.isRegularFile(path)) {
                try (var reader = Files.newBufferedReader(path)) {
                    if (Boolean.FALSE.equals(new TomlParser().parse(reader).get("islands.islandModdedMobs"))) return;
                }
            }
            var jars = FMLLoader.getCurrent().getLoadingModList().getModFiles().stream()
                    .filter(info -> info.getMods().stream().noneMatch(mod -> mod.getModId().equals("minecraft")))
                    .map(info -> info.getFile().getFilePath()).distinct()
                    .filter(file -> file.getFileSystem() == FileSystems.getDefault() && Files.isRegularFile(file)
                            && file.getFileName().toString().endsWith(".jar")).toList();
            var changes = new HashMap<String, MobAnalysis.Transform>();
            for (var report : MobAnalysis.scanPack(jars, name -> name).values()) {
                for (var verdict : report.mobs().values()) {
                    for (var change : verdict.changes()) changes.merge(change.target(), change, MobRewrite::combine);
                }
            }
            changes.forEach((name, change) -> plans.put(name, node -> MobRewrite.apply(node, change)));
            MobClassProcessor.install(plans);
        } catch (IOException | IllegalArgumentException failure) {
            LoggerFactory.getLogger(NeoForgeMobCompiler.class).warn("Cannot select mob rewrites; affected types stay on Main", failure);
        }
    }
}

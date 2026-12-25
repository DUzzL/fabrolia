package com.axalotl.fabrolia.common.mixin;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.llamalad7.mixinextras.MixinExtrasBootstrap;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.jar.Manifest;

/** Applies selected production mixins in an isolated loader, without launching Minecraft. */
final class SharedReadMixinLauncher extends FabricLauncherBase {
    private static final String CONFIG = "fabrolia.shared-read-test.mixins.json";
    private static final Set<String> MIXINS = Set.of(
            "entity.movement.PoiRecordMixin",
            "entity.sensor.SensorRangeAccessor",
            "entity.sensor.SensorRangeMixin",
            "entity.sensor.SensorTargetingConditionsMixin",
            "world.AttributeTrackSamplerMixin",
            "world.EnvironmentValueSamplerMixin");
    private final ClassLoader loader;
    private final Set<String> mixins;

    private SharedReadMixinLauncher(ClassLoader loader, Set<String> mixins) {
        this.loader = loader;
        this.mixins = mixins;
    }

    static BiFunction<String, byte[], byte[]> bootstrap(ClassLoader loader) {
        return bootstrap(loader, MIXINS);
    }

    static BiFunction<String, byte[], byte[]> bootstrap(ClassLoader loader, Set<String> mixins) {
        var thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            new SharedReadMixinLauncher(loader, mixins);
            setProperties(new HashMap<>());
            MixinBootstrap.init();
            MixinExtrasBootstrap.init();
            Mixins.addConfiguration(CONFIG);
            finishMixinBootstrapping();
            var transformer = (IMixinTransformer) MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
            return (name, bytes) -> transformer.transformClassBytes(name, name, bytes);
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    @Override public EnvType getEnvironmentType() { return EnvType.SERVER; }
    @Override public ClassLoader getTargetClassLoader() { return loader; }
    @Override public boolean isClassLoaded(String name) { return false; }
    @Override public Class<?> loadIntoTarget(String name) throws ClassNotFoundException { return loader.loadClass(name); }
    @Override public List<Path> getClassPath() { return List.of(); }
    @Override public String getEntrypoint() { return ""; }
    @Override public Manifest getManifest(Path path) { return null; }
    @Override public void addToClassPath(Path path, String... prefixes) { throw new UnsupportedOperationException(); }
    @Override public void setAllowedPrefixes(Path path, String... prefixes) { throw new UnsupportedOperationException(); }
    @Override public void setValidParentClassPath(Collection<Path> paths) { throw new UnsupportedOperationException(); }

    @Override
    public byte[] getClassByteArray(String name, boolean runTransformers) throws IOException {
        try (InputStream resource = getResourceAsStream(name.replace('.', '/') + ".class")) {
            return resource == null ? null : resource.readAllBytes();
        }
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        if (!CONFIG.equals(name)) return loader.getResourceAsStream(name);
        try (var reader = new InputStreamReader(loader.getResourceAsStream("fabrolia.common.mixins.json"), StandardCharsets.UTF_8)) {
            var production = JsonParser.parseReader(reader).getAsJsonObject();
            var selected = new JsonArray();
            for (var entry : production.getAsJsonArray("mixins")) {
                if (mixins.contains(entry.getAsString())) selected.add(entry);
            }
            production.add("mixins", selected);
            production.remove("plugin");
            return new ByteArrayInputStream(production.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}

package com.axalotl.fabrolia.common.mixin;

import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.security.CodeSource;
import java.security.SecureClassLoader;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.function.BiFunction;

class SharedReadMixinsTest {
    private static Class<?> cases;

    @BeforeAll
    static void loadCases() throws Exception {
        var loader = new TransformingLoader();
        var bootstrap = loader.loadClass(SharedReadMixinLauncher.class.getName()).getDeclaredMethod("bootstrap", ClassLoader.class);
        bootstrap.setAccessible(true);
        @SuppressWarnings("unchecked")
        var transformer = (BiFunction<String, byte[], byte[]>) bootstrap.invoke(null, loader);
        loader.transformer = transformer;
        cases = loader.loadClass(SharedReadCases.class.getName());
    }

    @Test void workerSensorsAndDeferredVisibilityUseTheObserver() throws Throwable { run("workerSensors"); }
    @Test void serialSensorsRetainVanillaScanHistory() throws Throwable { run("serialSensors"); }
    @Test void timeTrackDoesNotPublishItsTickWhileTheArgumentIsPending() throws Throwable { run("timeTrack"); }
    @Test void invalidatedEnvironmentSampleCannotFillTheNewTick() throws Throwable { run("environmentInvalidation"); }
    @Test void serialSamplersCacheUntilTheTickChanges() throws Throwable { run("serialSamplers"); }
    @Test void poiScansSeeTheTicketChangeWithoutWaitingForDirtyPublication() throws Throwable { run("poiTickets"); }

    private static void run(String name) throws Throwable {
        var thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(cases.getClassLoader());
        try {
            var method = cases.getDeclaredMethod(name);
            method.setAccessible(true);
            method.invoke(null);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    static final class TransformingLoader extends SecureClassLoader {
        BiFunction<String, byte[], byte[]> transformer;
        /** Further classes that must see this loader's Minecraft classes. */
        private final String[] isolated;

        TransformingLoader(String... isolated) {
            super(SharedReadMixinsTest.class.getClassLoader());
            this.isolated = isolated;
        }

        private boolean isolated(String name) {
            for (String prefix : isolated) {
                if (name.startsWith(prefix)) return true;
            }
            return false;
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            var resources = super.getResources(name);
            if (!name.startsWith("META-INF/services/org.spongepowered.asm.service.")) return resources;

            // Only Knot is installed in this fixture; the other providers link absent launchers.
            var loaderJar = FabricLauncherBase.class.getProtectionDomain().getCodeSource().getLocation();
            var fabric = new ArrayList<URL>(1);
            while (resources.hasMoreElements()) {
                URL resource = resources.nextElement();
                if (resource.openConnection() instanceof JarURLConnection jar && jar.getJarFileURL().equals(loaderJar)) {
                    fabric.add(resource);
                }
            }
            return Collections.enumeration(fabric);
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!(name.startsWith("net.minecraft.") || name.startsWith("com.mojang.math.")
                    || name.startsWith("net.fabricmc.loader.")
                    || name.startsWith("net.fabricmc.fabric.") || name.startsWith("org.spongepowered.asm.")
                    || name.startsWith("com.llamalad7.mixinextras.")
                    || name.startsWith(SharedReadMixinLauncher.class.getName())
                    || name.startsWith(SharedReadCases.class.getName()) || isolated(name)
                    || name.equals("com.axalotl.fabrolia.common.mixin.entity.sensor.SensorRangeAccessor"))) {
                return super.loadClass(name, resolve);
            }
            Class<?> type = findLoadedClass(name);
            if (type == null) {
                try {
                    URL resource = getResource(name.replace('.', '/') + ".class");
                    URL source = null;
                    byte[] bytes = null;
                    if (resource != null) {
                        var connection = resource.openConnection();
                        try (var stream = connection.getInputStream()) {
                            bytes = stream.readAllBytes();
                        }
                        source = connection instanceof JarURLConnection jar ? jar.getJarFileURL()
                                : resource.toURI().resolve("../".repeat((int) name.chars().filter(c -> c == '.').count())).toURL();
                    }
                    if (transformer != null && (name.startsWith("net.minecraft.")
                            || name.endsWith(".SensorRangeAccessor"))) {
                        bytes = transformer.apply(name, bytes);
                    }
                    if (bytes == null) throw new ClassNotFoundException(name);
                    type = defineClass(name, bytes, 0, bytes.length, new CodeSource(source, (Certificate[]) null));
                } catch (IOException | URISyntaxException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
            if (resolve) resolveClass(type);
            return type;
        }
    }
}

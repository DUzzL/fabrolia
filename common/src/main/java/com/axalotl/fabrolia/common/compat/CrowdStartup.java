package com.axalotl.fabrolia.common.compat;

import com.electronwill.nightconfig.toml.TomlParser;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static com.axalotl.fabrolia.common.config.FabroliaConfig.DEFAULT_ISLAND_CROWD_PARALLEL;

/** Mixin selection precedes mod init. Read the same loader config once, without resolving game classes. */
public final class CrowdStartup {
    public static final boolean ENABLED = configured();

    private CrowdStartup() {}

    private static boolean configured() {
        try {
            try {
                Class<?> paths = Class.forName("net.neoforged.fml.loading.FMLPaths");
                Path folder = (Path) paths.getMethod("get").invoke(paths.getField("CONFIGDIR").get(null));
                return read(folder, "islands.islandCrowdParallel");
            } catch (ClassNotFoundException notNeoForge) {
                Class<?> api = Class.forName("net.fabricmc.loader.api.FabricLoader");
                Object loader = api.getMethod("getInstance").invoke(null);
                return read((Path) api.getMethod("getConfigDir").invoke(loader), "islandCrowdParallel");
            }
        } catch (IOException | ReflectiveOperationException failure) {
            LoggerFactory.getLogger(CrowdStartup.class).warn("Cannot read crowd setting at startup; keeping serial entity ticks", failure);
            return false;
        }
    }

    private static boolean read(Path folder, String key) throws IOException {
        Path path = folder.resolve("fabrolia.toml");
        if (!Files.exists(path)) return DEFAULT_ISLAND_CROWD_PARALLEL;
        try (var reader = Files.newBufferedReader(path)) {
            Object value = new TomlParser().parse(reader).get(key);
            return value instanceof Boolean enabled ? enabled : DEFAULT_ISLAND_CROWD_PARALLEL;
        }
    }
}

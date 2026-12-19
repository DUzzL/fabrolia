package fabrolia.startup.fixture;

import it.unimi.dsi.fastutil.Hash;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenCustomHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

import java.lang.reflect.Modifier;

public final class StartupProbe implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        boolean preload = Boolean.getBoolean("fabrolia.startup.preload");
        if (FabricLoader.getInstance().isModLoaded("libjf") != preload) {
            throw new AssertionError("LibJF activation did not match the requested startup profile");
        }
        checkMonitor(Object2LongOpenHashMap.class, !preload, "put", Object.class, long.class);
        checkMonitor(Object2LongOpenHashMap.class, !preload, "getLong", Object.class);
        checkMonitor(ObjectOpenCustomHashSet.class, true, "add", Object.class);
        checkMonitor(ObjectOpenCustomHashSet.class, true, "contains", Object.class);
        checkMonitor(Object2ReferenceOpenCustomHashMap.class, true, "put", Object.class, Object.class);
        checkMonitor(Object2ReferenceOpenCustomHashMap.class, true, "get", Object.class);

        var counts = new Object2LongOpenHashMap<Object>();
        var key = new Object() {
            @Override
            public int hashCode() {
                if (Thread.holdsLock(counts) == preload) {
                    throw new AssertionError("Object2LongOpenHashMap monitor did not match preload mode");
                }
                return 31;
            }
        };
        counts.put(key, 37);
        if (counts.getLong(key) != 37) {
            throw new AssertionError("Object2LongOpenHashMap did not retain its entry");
        }

        // Hash callbacks observe the real collection's monitor without a timing race.
        var setStrategy = new MonitorCheckingStrategy();
        var set = new ObjectOpenCustomHashSet<>(setStrategy);
        setStrategy.owner = set;
        if (!set.add("present") || !set.contains("present")) {
            throw new AssertionError("ObjectOpenCustomHashSet did not retain its entry");
        }

        var mapStrategy = new MonitorCheckingStrategy();
        var map = new Object2ReferenceOpenCustomHashMap<String, Object>(mapStrategy);
        mapStrategy.owner = map;
        Object value = new Object();
        map.put("present", value);
        if (map.get("present") != value) {
            throw new AssertionError("Object2ReferenceOpenCustomHashMap did not retain its entry");
        }
        System.out.println("[fabrolia-startup] fastutil synchronization verified");
    }

    // Hash callbacks alone would also pass if only the hash lookup took the lock.
    private static void checkMonitor(Class<?> type, boolean expected, String name, Class<?>... parameters) {
        try {
            var method = type.getDeclaredMethod(name, parameters);
            if (Modifier.isSynchronized(method.getModifiers()) != expected) {
                throw new AssertionError("Unexpected synchronization on " + method);
            }
        } catch (NoSuchMethodException missing) {
            throw new AssertionError(missing);
        }
    }

    private static final class MonitorCheckingStrategy implements Hash.Strategy<String> {
        private Object owner;

        @Override
        public int hashCode(String key) {
            if (!Thread.holdsLock(owner)) {
                throw new AssertionError(owner.getClass().getSimpleName() + " used without its monitor");
            }
            return key.hashCode();
        }

        @Override
        public boolean equals(String first, String second) {
            return java.util.Objects.equals(first, second);
        }
    }
}

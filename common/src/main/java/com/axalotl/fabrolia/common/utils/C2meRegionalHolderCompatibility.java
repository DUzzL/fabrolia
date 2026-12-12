package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.regions.C2meHolderProbe;
import com.axalotl.fabrolia.common.regions.RegionalHolderLookup;
import com.google.common.hash.Hashing;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.transformer.ClassInfo;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;

/** Fail closed: the raw-map safety proof is for the inspected loader artifacts, not every C2ME build. */
public final class C2meRegionalHolderCompatibility {
    public static final String SCHEDULER = "com.ishland.flowsched.scheduler.StatusAdvancingScheduler";
    public static final String TABLE = SCHEDULER + "$1";
    public static final String CHUNK_SYSTEM = "com.ishland.c2me.rewrites.chunksystem.common.TheChunkSystem";
    private static final String PROBE_MIXIN =
            "com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meRegionalHolderProbeMixin";

    private C2meRegionalHolderCompatibility() {}

    public static boolean supportedLayout() {
        return Layout.PINNED;
    }

    /** Read C2ME's actual private scheduler field; no extra virtual lookup or mod callback. */
    public static @Nullable RegionalHolderLookup.Source source(ChunkMap map) {
        if (map.getClass() != ChunkMap.class) return null;
        MethodHandle getter = Bound.GET_SYSTEM;
        if (getter == null) return null;
        try {
            Object scheduler = (Object) getter.invokeExact(map);
            return scheduler instanceof C2meHolderProbe.Access access
                    ? access.fabrolia$boundRegionalHolderSource() : null;
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable impossible) {
            throw new IllegalStateException("C2ME chunk-system field access threw a checked exception", impossible);
        }
    }

    private static final class Layout {
        // FlowSched .126: the audited immutable fields, both get call sites,
        // and every table writer (put/remove) under its stamped write lock.
        static final boolean PINNED = matches(SCHEDULER,
                "ac9781ca5483abd61875a08639ae5fb8416584310127dba67d5e8b8edf22c24b")
                && matches(CHUNK_SYSTEM, "e2fe510df623940185d5d10f7bd29fd97671541a895fbbb9465a6044b59d3db7")
                // This is the actual instantiated map. It inherits get and
                // only overrides rehash to prevent shrinking the table.
                && matches(TABLE, "f935d4b8206d82d2c1c9c96b4ad2c95b65e88ad41da86f6b8c970b64817eebc7")
                && matches("com.ishland.c2me.rewrites.chunksystem.mixin.MixinThreadedAnvilChunkStorage",
                        "0c8f015c750312fa552f04e8c80734d46159fbd87e56fb8aa838ab62520e5fe8")
                // The worker needs only these stock descriptors; reject a
                // patched implementation with arbitrary key/map callbacks.
                && matches("net.minecraft.world.level.ChunkPos",
                        "c5b6485d38a8dfe16c0d2237e2d67c9bd8391655757d788c1e3a2b93c0f216aa")
                && matches("it.unimi.dsi.fastutil.HashCommon",
                        "3c7762f48ae724d5d805ab064cfce063801e71c73144601481754f95563915a2")
                && matches("it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap",
                        "9df93340633cf55a907bb202844078f37f5ab46390da996f03af7f7efe4ffd7b");
    }

    private static boolean matches(String binaryName, String digest) {
        String resource = binaryName.replace('.', '/') + ".class";
        try (var bytes = C2meRegionalHolderCompatibility.class.getClassLoader().getResourceAsStream(resource)) {
            return bytes != null && Hashing.sha256().hashBytes(bytes.readAllBytes()).toString().equals(digest);
        } catch (IOException absent) {
            return false;
        }
    }

    private static final class Bound {
        static final @Nullable MethodHandle GET_SYSTEM = getter();

        private static @Nullable MethodHandle getter() {
            var scheduler = ClassInfo.forName(SCHEDULER);
            if (scheduler == null || scheduler.getAppliedMixins().stream()
                    .anyMatch(mixin -> !mixin.getClassName().equals(PROBE_MIXIN))) return null;
            if (!unmodified(TABLE) || !unmodified(ChunkPos.class.getName())
                    || !unmodified(HashCommon.class.getName())
                    || !unmodified(Object2ReferenceOpenHashMap.class.getName())) return null;
            try {
                var field = ChunkMap.class.getDeclaredField("newSystem");
                if (!Modifier.isPrivate(field.getModifiers()) || Modifier.isStatic(field.getModifiers())
                        || !field.getType().getName().equals(CHUNK_SYSTEM)) return null;
                return MethodHandles.privateLookupIn(ChunkMap.class, MethodHandles.lookup())
                        .unreflectGetter(field).asType(MethodType.methodType(Object.class, ChunkMap.class));
            } catch (NoSuchFieldException | IllegalAccessException unavailable) {
                return null;
            }
        }

        private static boolean unmodified(String binaryName) {
            ClassInfo info = ClassInfo.forName(binaryName);
            return info != null && info.getAppliedMixins().isEmpty();
        }
    }
}

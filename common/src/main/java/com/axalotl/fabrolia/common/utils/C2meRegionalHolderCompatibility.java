package com.axalotl.fabrolia.common.utils;

import com.axalotl.fabrolia.common.regions.C2meHolderProbe;
import com.axalotl.fabrolia.common.regions.RegionalHolderLookup;
import com.google.common.hash.Hashing;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.ClassInfo;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Fail closed: the raw-map safety proof is for the inspected loader artifacts, not every C2ME build. */
public final class C2meRegionalHolderCompatibility {
    public static final String SCHEDULER = "com.ishland.flowsched.scheduler.StatusAdvancingScheduler";
    public static final String TABLE = SCHEDULER + "$1";
    public static final String CHUNK_SYSTEM = "com.ishland.c2me.rewrites.chunksystem.common.TheChunkSystem";
    private static final String PROBE_MIXIN =
            "com.axalotl.fabrolia.common.mixin.c2me.FabroliaC2meRegionalHolderProbeMixin";
    private static final String OC = "io.github.furrymileon.overclocked.";
    private static final String MEMBER = OC + "mixin.members.";
    private static final String OC_SCHEDULER = MEMBER + SCHEDULER;
    private static final String OC_TABLE = MEMBER + SCHEDULER + "_1";
    // Through 1.2.3. Later digests change a static priority check and which generator calls are patched, not the table.
    private static final Map<String, Set<String>> REVIEWED = Map.of(
            "io/github/furrymileon/overclocked/Members.class", Set.of("224ca2fb6ba65f864dc6fdb0322fccf7ee5fb798e3db37ac4ec8db9003223fb6"),
            "io/github/furrymileon/overclocked/Plugin.class", Set.of("e9d2590416f1910a9832cbe8d1c931a72823b485e158b32a9102a469a642058a",
                    "96fee41b3ddd7106b607c5d579c3c45ba80f745dd469364d61f97087b34e7ba4"),
            OC_SCHEDULER.replace('.', '/') + ".class", Set.of("3436036935b8cb55f05ff7adc906f266f2cf0c989a214e2b8286b7a3ee9f231c"),
            OC_TABLE.replace('.', '/') + ".class", Set.of("be7b96de88afc89cdceeea60c30dc2bc655944972f6931b6c0cc7687f3fab286"),
            "overclocked/com/ishland/flowsched/scheduler/StatusAdvancingScheduler.members", Set.of("c0340f8c2d4013055a97d626ce8c7208b04acc1c7dfed3143d0bcdbeeddb7b34"),
            "overclocked/com/ishland/flowsched/scheduler/StatusAdvancingScheduler$1.members", Set.of("b934cc50c8aefbd89e2f009b2519fb380dbd723c7b38bc9b524a5a78a6ffe829"),
            "overclocked/com/ishland/c2me/rewrites/chunksystem/common/TheChunkSystem.members", Set.of("c79f0183df4858b5e35e7792253fd1543a4d8ae7f4b54a15ccb1f501b5efcbc7",
                    "039788662caea87ab14d41e8816ae5bbce9693c79e30534fbf93d99a60c170e8"),
            "overclocked/com/ishland/flowsched/scheduler/ItemHolder.members", Set.of("b715da7db4858613d13ceb8324723bdf45ef4c22c91858c50f04fcd7f1bef884"));

    private C2meRegionalHolderCompatibility() {}

    public static boolean supportedLayout() {
        return Layout.PINNED;
    }

    /** Whether lookups can use the scheduler as it was loaded, with the mixins of other mods. */
    public static boolean readable() {
        return Bound.GET_SYSTEM != null;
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
        static final boolean PINNED = supportedLayout(C2meRegionalHolderCompatibility.class.getClassLoader());
    }

    static boolean supportedLayout(ClassLoader classes) {
        // Both releases use the same FlowSched table, lookup sites and stamped write lock.
        return matches(classes, SCHEDULER, "ac9781ca5483abd61875a08639ae5fb8416584310127dba67d5e8b8edf22c24b")
                && matches(classes, CHUNK_SYSTEM,
                        "e2fe510df623940185d5d10f7bd29fd97671541a895fbbb9465a6044b59d3db7", // .159
                        "0c557fa8a0eb219e6eb6ecaa800a1bba2695cea6b6eb22b46f5be14acc834bce") // .175
                && matches(classes, TABLE, "f935d4b8206d82d2c1c9c96b4ad2c95b65e88ad41da86f6b8c970b64817eebc7")
                && matches(classes, "com.ishland.c2me.rewrites.chunksystem.mixin.MixinThreadedAnvilChunkStorage",
                        "0c8f015c750312fa552f04e8c80734d46159fbd87e56fb8aa838ab62520e5fe8")
                // Reject patched key or map implementations with arbitrary callbacks.
                && matches(classes, "net.minecraft.world.level.ChunkPos",
                        "c5b6485d38a8dfe16c0d2237e2d67c9bd8391655757d788c1e3a2b93c0f216aa")
                && matches(classes, "it.unimi.dsi.fastutil.HashCommon",
                        "3c7762f48ae724d5d805ab064cfce063801e71c73144601481754f95563915a2")
                && matches(classes, "it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap",
                        "9df93340633cf55a907bb202844078f37f5ab46390da996f03af7f7efe4ffd7b");
    }

    private static boolean matches(ClassLoader classes, String binaryName, String... accepted) {
        return matchesResource(classes, binaryName.replace('.', '/') + ".class", Set.of(accepted));
    }

    private static boolean matchesResource(ClassLoader classes, String path, Set<String> accepted) {
        try (var bytes = classes.getResourceAsStream(path)) {
            if (bytes == null) return false;
            return accepted.contains(Hashing.sha256().hashBytes(bytes.readAllBytes()).toString());
        } catch (IOException absent) {
            return false;
        }
    }

    static boolean supportedMixins(ClassLoader classes, Set<String> scheduler, Set<String> table) {
        if (scheduler.equals(Set.of(PROBE_MIXIN))) return table.isEmpty();
        if (!scheduler.equals(Set.of(PROBE_MIXIN, OC_SCHEDULER)) || !table.equals(Set.of(OC_TABLE))) return false;
        for (var entry : REVIEWED.entrySet()) {
            if (!matchesResource(classes, entry.getKey(), entry.getValue())) return false;
        }
        return true;
    }

    private static final class Bound {
        static final @Nullable MethodHandle GET_SYSTEM = getter();

        private static @Nullable MethodHandle getter() {
            try {
                // In Mixin 0.8.7 the applied list is stored on the mixin, not on its target.
                var mixins = ClassInfo.class.getDeclaredField("mixins");
                mixins.setAccessible(true);
                var scheduler = names(mixins, SCHEDULER);
                var table = names(mixins, TABLE);
                if (scheduler == null || table == null || !supportedMixins(
                        C2meRegionalHolderCompatibility.class.getClassLoader(), scheduler, table)) return null;
                if (!Set.of().equals(names(mixins, ChunkPos.class.getName()))
                        || !Set.of().equals(names(mixins, HashCommon.class.getName()))
                        || !Set.of().equals(names(mixins, Object2ReferenceOpenHashMap.class.getName()))) return null;
                var field = ChunkMap.class.getDeclaredField("newSystem");
                if (!Modifier.isPrivate(field.getModifiers()) || Modifier.isStatic(field.getModifiers())
                        || !field.getType().getName().equals(CHUNK_SYSTEM)) return null;
                return MethodHandles.privateLookupIn(ChunkMap.class, MethodHandles.lookup())
                        .unreflectGetter(field).asType(MethodType.methodType(Object.class, ChunkMap.class));
            } catch (ReflectiveOperationException | InaccessibleObjectException | SecurityException unavailable) {
                return null;
            }
        }

        private static @Nullable Set<String> names(Field mixins, String target) throws IllegalAccessException {
            var type = ClassInfo.forName(target);
            if (type == null || !(mixins.get(type) instanceof Set<?> assignments)) return null;
            if (assignments.isEmpty()) return Set.of();
            Set<String> result = new HashSet<>();
            for (var assignment : assignments) {
                if (!(assignment instanceof IMixinInfo info)) return null;
                result.add(info.getClassName());
            }
            return result;
        }
    }
}

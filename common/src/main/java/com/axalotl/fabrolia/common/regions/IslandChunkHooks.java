package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.Set;

/** A positive hit must not suppress a listener, an alternate result or a different ticket predicate. */
final class IslandChunkHooks {
    private static final String SYSTEM = "com.ishland.c2me.rewrites.chunksystem.mixin.";
    static final boolean SAFE = plain(ServerChunkCache.class, Set.of("getVisibleChunkIfPresent", "getFullChunk",
            "chunkAbsent", "hasChunk", "isPositionTicking"))
            && plain(ChunkMap.class, Set.of("getVisibleChunkIfPresent", "getUpdatingChunkIfPresent"))
            && plain(GenerationChunkHolder.class, Set.of("getChunkIfPresent", "getChunkIfPresentUnchecked", "isStatusDisallowed"))
            && plain(ChunkHolder.class, Set.of("getTickingChunk", "getFullChunkFuture", "getTickingChunkFuture", "getTicketLevel"))
            && plain(PersistentEntitySectionManager.class, Set.of("canPositionTick", "areEntitiesLoaded"));

    private IslandChunkHooks() {}

    private static boolean blocked(String name) {
        LoggerFactory.getLogger("Fabrolia-Chunks").info("Island reads keep the original chunk lookup for {}", name);
        return false;
    }

    private static boolean plain(Class<?> target, Set<String> reads) {
        var applied = new HashSet<String>();
        for (var method : target.getDeclaredMethods()) {
            String name = AppliedMixinHooks.mixin(method);
            if (name == null) continue;
            // A successful FULL read can require a fresh tick-container registration check.
            if (name.equals("com.axalotl.fabrolia.common.mixin.server.ModernFixHolderMixin")) return blocked(name);
            if (name.startsWith("com.axalotl.fabrolia.")) continue;
            // The replacement map resolves through FlowSched. Its lifetime is covered by setStatus.
            if (reads.contains(method.getName()) && !(target == ChunkMap.class
                    && name.equals(SYSTEM + "MixinThreadedAnvilChunkStorage"))) return blocked(name);
            applied.add(name);
        }
        for (String name : applied) {
            var mixin = AppliedMixinHooks.readMixin(name);
            if (mixin == null) return blocked(name);
            for (var method : mixin.methods) {
                // Managed-level redirect and ready shortcut: both use the bracketed holder and ticket surfaces.
                if (name.equals(SYSTEM + "MixinServerChunkManager")
                        && (method.name.equals("replaceLevel") || method.name.equals("shortcutGetChunk"))) continue;
                for (var annotation : AppliedMixinHooks.annotations(method)) {
                    var selectors = AppliedMixinHooks.value(annotation, "method");
                    if (selectors == null) continue;
                    if (reads.stream().anyMatch(read -> AppliedMixinHooks.targets(selectors, read))) return blocked(name);
                    // The shortcut precedes ordinary HEAD callbacks, not wrappers or Main's blocking path.
                    if (target == ServerChunkCache.class && AppliedMixinHooks.targets(selectors, "getChunk")
                            && annotation.desc.endsWith("/Inject;")) return blocked(name);
                }
            }
        }
        return true;
    }
}

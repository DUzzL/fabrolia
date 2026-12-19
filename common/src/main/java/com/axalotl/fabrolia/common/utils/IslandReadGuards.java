package com.axalotl.fabrolia.common.utils;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Loader-side guards. An attachment or event on a chunk is fine; a change to
 * what the collision loop reads is not. No Minecraft class loads during inspection. */
public final class IslandReadGuards {
    private static final Map<String, byte[]> BEFORE = new ConcurrentHashMap<>();
    private static volatile boolean cursor, collisions, chunkChecked, paletteChecked, changedThreshold;
    private static volatile String changedRead;

    private IslandReadGuards() {}

    static void observe(String target, String mixin) {
        switch (target) {
            case "net.minecraft.server.level.ChunkLevel" -> changedThreshold = true;
            case "net.minecraft.core.Cursor3D" -> {
                if (mixin.equals("com.axalotl.fabrolia.common.mixin.entity.movement.CollisionCursorMixin")) cursor = true;
                else changedRead = target;
            }
            case "net.minecraft.world.level.BlockCollisions" -> {
                if (mixin.equals("com.axalotl.fabrolia.common.mixin.entity.movement.BlockCollisionsMixin")) collisions = true;
                else changedRead = target;
            }
        }
    }

    public static boolean unmodifiedThreshold() { return !changedThreshold; }
    public static boolean nativeCollisionReads() {
        // No extension, or a loader that did not inspect our two required
        // targets: observing mixin names alone does not prove native reads.
        return chunkChecked && paletteChecked && cursor && collisions && changedRead == null;
    }

    private static boolean readsBlocks(String name) {
        return switch (name) {
            case "net/minecraft/world/level/chunk/ChunkAccess", "net/minecraft/world/level/chunk/LevelChunk",
                 "net/minecraft/world/level/chunk/LevelChunkSection", "net/minecraft/world/level/chunk/PalettedContainer",
                 "net/minecraft/world/level/chunk/LinearPalette", "net/minecraft/world/level/chunk/SingleValuePalette",
                 "net/minecraft/world/level/LevelHeightAccessor", "net/minecraft/world/level/block/state/BlockState",
                 "net/minecraft/world/level/block/Block", "net/minecraft/world/level/chunk/HashMapPalette",
                 "net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase", "net/minecraft/core/TypedInstance",
                 "net/minecraft/util/SimpleBitStorage", "net/minecraft/util/ZeroBitStorage" -> true;
            default -> false;
        };
    }

    static void before(ClassNode target) {
        if (target.name.equals("net/minecraft/world/level/ChunkPos")
                || changedRead == null && readsBlocks(target.name)) BEFORE.put(target.name, readBodies(target));
    }

    static void after(ClassNode target, boolean finalTransform) {
        byte[] original = BEFORE.remove(target.name);
        if (original == null) return;
        boolean changed = !finalTransform || !Arrays.equals(original, readBodies(target));
        if (target.name.equals("net/minecraft/world/level/ChunkPos") && changed) changedThreshold = true;
        if (changed) changedRead = target.name;
        else if (target.name.equals("net/minecraft/world/level/chunk/LevelChunk")) chunkChecked = true;
        else if (target.name.equals("net/minecraft/world/level/chunk/PalettedContainer")) paletteChecked = true;
    }

    // Serialize only operations the skip replaces or consults, including overloads
    // and inherited methods newly introduced by a mixin. No reference to a ClassNode escapes.
    static byte[] readBodies(ClassNode target) {
        var writer = new ClassWriter(0);
        writer.visit(target.version, target.access, target.name, null, target.superName, null);
        for (var m : target.methods) {
            // CollisionShell reads the container's palette directly, not the
            // LevelChunkSection.maybeHas wrapper used by unrelated searches.
            if (m.name.equals("maybeHas") && target.name.endsWith("/LevelChunkSection")) continue;
            switch (m.name) {
                case "pack" -> {
                    if (target.name.endsWith("/ChunkPos") && m.desc.equals("(II)J")) m.accept(writer);
                }
                case "getBlockState", "getLevel", "getPos", "getSectionIndex", "getSectionIndexFromSectionY", "getMinSectionY", "getMinY",
                     "getSections", "hasOnlyAir", "getStates", "get", "maybeHas", "bitsPerEntry", "valueFor",
                     "hasLargeCollisionShape", "is", "type", "typeHolder", "getBlock", "defaultBlockState" -> m.accept(writer);
            }
        }
        return writer.toByteArray();
    }
}

package com.axalotl.fabrolia.common.platform;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;

import java.util.ServiceLoader;
import java.util.function.Predicate;

public class PlatformUtils {
    /** Loaded on first use, so the platform hooks below stay usable before mod init. */
    private static final class ModHolder {
        static final ModPlatform MOD_PLATFORM = PlatformUtils.load(ModPlatform.class);
    }
    private static MinecraftPlatform minecraftPlatform;

    public static void initialize() {
        PlatformUtils.minecraftPlatform = PlatformUtils.load(MinecraftPlatform.class);
    }

    public static void saveConfig() {
        ModHolder.MOD_PLATFORM.saveConfig();
    }

    public static void reloadConfig() {
        ModHolder.MOD_PLATFORM.reloadConfig();
    }

    public static boolean isModLoaded(String modId) {
        return ModHolder.MOD_PLATFORM.isModLoaded(modId);
    }

    public static String describeMixinOwner(IMixinConfig config) {
        return ModHolder.MOD_PLATFORM.describeMixinOwner(config);
    }

    public static Predicate<CommandSourceStack> commandRequirement(String node, int level) {
        MinecraftPlatform platform = minecraftPlatform;
        if (platform == null) {
            throw new IllegalStateException("command requirement for " + node
                    + " built before PlatformUtils.initialize()");
        }
        return platform.commandRequirement(node, level);
    }

    public static PearlLanding onEnderPearlLand(ServerPlayer player, ThrownEnderpearl pearl,
                                                Vec3 hitPosition, HitResult hitResult, Vec3 previousPosition) {
        return minecraftPlatform.onEnderPearlLand(player, pearl, hitPosition, hitResult, previousPosition);
    }

    /** Null-safe before {@link #initialize}: vanilla packet. */
    public static Packet<?> chunkPacket(LevelChunk chunk, ClientboundLevelChunkWithLightPacket packet) {
        MinecraftPlatform platform = minecraftPlatform;
        return platform == null ? packet : platform.chunkPacket(chunk, packet);
    }

    public static boolean firesChunkSent() {
        MinecraftPlatform platform = minecraftPlatform;
        return platform != null && platform.firesChunkSent();
    }

    public static boolean hooksSpawnAttempts() {
        MinecraftPlatform platform = minecraftPlatform;
        return platform != null && platform.hooksSpawnAttempts();
    }

    private static <T> T load(Class<T> clazz) {
        return ServiceLoader.load(clazz, clazz.getClassLoader()).findFirst()
                .orElseThrow(() -> new NullPointerException("Failed to load service for " + clazz.getName()));
    }
}
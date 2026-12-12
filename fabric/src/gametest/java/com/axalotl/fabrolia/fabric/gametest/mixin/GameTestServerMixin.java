package com.axalotl.fabrolia.fabric.gametest.mixin;

import com.mojang.datafixers.DataFixer;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.Services;
import net.minecraft.server.WorldStem;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.server.notifications.NotificationManager;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import java.net.Proxy;
import java.util.Optional;

@Mixin(GameTestServer.class)
abstract class GameTestServerMixin extends MinecraftServer {
    private GameTestServerMixin(Thread thread, LevelStorageSource.LevelStorageAccess storage, PackRepository packs,
                                WorldStem stem, Optional<GameRules> rules, Proxy proxy, DataFixer fixer,
                                Services services, LevelLoadListener listener, boolean safeMode,
                                NotificationManager notifications, long time) {
        super(thread, storage, packs, stem, rules, proxy, fixer, services, listener, safeMode, notifications, time);
    }

    /**
     * @author Fabrolia
     * @reason GameTestServer normally skips the managed wait. Exercise the same two task
     * drains and RCON fence as a dedicated server without weakening the production checks.
     */
    @Overwrite
    @Override
    protected void waitUntilNextTick() {
        super.waitUntilNextTick();
    }
}

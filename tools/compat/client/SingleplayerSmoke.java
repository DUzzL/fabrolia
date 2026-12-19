package com.axalotl.fabrolia.compat.smoke;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SingleplayerSmoke implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia/SingleplayerSmoke");
    private static final UUID PLAYER = UUIDUtil.createOfflinePlayerUUID("FabroliaCI");
    private static final int REQUIRED_TICKS = 40;
    private static final boolean HOLD_MAIN_CHUNK_SIMULATION = Boolean.getBoolean("fabrolia.compat.holdMainChunkSimulation");
    private static volatile boolean islandSpawnCompleted;

    private enum Phase { TITLE, CREATE, JOIN, DONE }

    private Phase phase = Phase.TITLE;
    private Screen lastScreen;
    private int firstClientTick = -1;
    private int firstServerTick;
    private volatile int serverTicks;

    @Override
    public void onInitializeClient() {
        var fabrolia = FabricLoader.getInstance().getModContainer("fabrolia");
        if (fabrolia.isPresent() != Boolean.getBoolean("fabrolia.compat.expectFabrolia")) {
            throw new IllegalStateException("Loaded Fabrolia does not match the requested client profile");
        }
        fabrolia.ifPresent(mod -> LOGGER.info("Testing Fabrolia {}", mod.getMetadata().getVersion().getFriendlyString()));
        String expectedTracking = System.getProperty("fabrolia.compat.vmpTracking", "none");
        if (!expectedTracking.equals("none")) {
            if (!FabricLoader.getInstance().isModLoaded("vmp")) {
                throw new IllegalStateException("Staged VMP was not loaded");
            }
            try {
                boolean actual = Class.forName("com.ishland.vmp.common.config.Config")
                        .getField("USE_OPTIMIZED_ENTITY_TRACKING").getBoolean(null);
                LOGGER.info("VMP optimized entity tracking: {}", actual);
                if (actual != Boolean.parseBoolean(expectedTracking)) {
                    throw new IllegalStateException("Unexpected VMP entity tracking mode");
                }
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Could not verify VMP entity tracking", error);
            }
        }
        if (HOLD_MAIN_CHUNK_SIMULATION) {
            LOGGER.info("Deferring the first Main chunk simulation until an island spawn completes");
        }
        ClientTickEvents.END_CLIENT_TICK.register(this::tickClient);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            // The player list is read on the owning server thread. Only a
            // counter, not the live server player, crosses to the client.
            if (server instanceof IntegratedServer) {
                serverTicks = server.getPlayerList().getPlayer(PLAYER) == null ? 0 : serverTicks + 1;
            }
        });
    }

    public static boolean waitingForIslandSpawn(ServerLevel level) {
        return HOLD_MAIN_CHUNK_SIMULATION && !islandSpawnCompleted
                && level.getServer() instanceof IntegratedServer && level.dimension() == Level.OVERWORLD;
    }

    public static void recordIslandSpawn(ServerLevel level) {
        // With no Main chunk simulation yet, a completed off-Main spawn belongs to the island.
        if (waitingForIslandSpawn(level) && Thread.currentThread() != level.getServer().getRunningThread()) {
            islandSpawnCompleted = true;
        }
    }

    private void tickClient(Minecraft client) {
        if (phase == Phase.DONE) {
            return;
        }
        Screen screen = client.gui.screen();
        if (screen != lastScreen) {
            lastScreen = screen;
            if (screen != null) {
                LOGGER.info("{}: {}", screen.getClass().getSimpleName(), screen.getNarrationMessage().getString());
            }
        }
        if (screen instanceof DisconnectedScreen || screen instanceof AlertScreen) {
            fail(client, screen.getNarrationMessage().getString());
            return;
        }
        if (client.gui.overlay() != null) {
            return;
        }
        if (phase == Phase.TITLE && screen instanceof TitleScreen && client.isGameLoadFinished()) {
            phase = Phase.CREATE;
            LOGGER.info("Opening vanilla world creation");
            CreateWorldScreen.openFresh(client, () -> fail(client, "World creation was cancelled"));
        } else if (phase == Phase.CREATE && screen instanceof CreateWorldScreen create) {
            create.getUiState().setName("Fabrolia Client Compatibility");
            create.getUiState().setSeed("315209");
            phase = Phase.JOIN;
            LOGGER.info("Creating fresh world and joining the integrated server");
            press(client, create, "selectWorld.create");
        } else if (phase == Phase.JOIN) {
            if (screen instanceof ConfirmScreen confirm
                    && confirm.getTitle().getContents() instanceof TranslatableContents title
                    && title.getKey().equals("selectWorld.warning.experimental.title")) {
                // Some modded registries mark even a new, disposable world as experimental.
                press(client, confirm, "gui.yes");
            } else if (screen instanceof TitleScreen) {
                fail(client, "Returned to the title screen before proving singleplayer login");
            } else if (screen == null) {
                verifyPlay(client);
            }
        }
    }

    private void press(Minecraft client, Screen screen, String key) {
        for (var child : screen.children()) {
            if (child instanceof Button button && button.active
                    && button.getMessage().getContents() instanceof TranslatableContents label
                    && label.getKey().equals(key)) {
                button.onPress(new KeyEvent(13, 13, 0, false));
                return;
            }
        }
        fail(client, "Button unavailable: " + key);
    }

    private void verifyPlay(Minecraft client) {
        var player = client.player;
        var level = client.level;
        var listener = client.getConnection();
        if ((HOLD_MAIN_CHUNK_SIMULATION && !islandSpawnCompleted)
                || player == null || level == null || !PLAYER.equals(player.getUUID()) || listener == null
                || !listener.getConnection().isMemoryConnection() || !listener.getConnection().isConnected()
                || client.getSingleplayerServer() == null) {
            firstClientTick = -1;
            return;
        }
        var chunk = player.chunkPosition();
        if (level.getChunkSource().getChunk(chunk.x(), chunk.z(), ChunkStatus.FULL, false) == null) {
            firstClientTick = -1;
            return;
        }
        int serverTick = serverTicks;
        if (serverTick == 0) {
            firstClientTick = -1;
            return;
        }
        if (firstClientTick < 0) {
            firstClientTick = player.tickCount;
            firstServerTick = serverTick;
            LOGGER.info("Local player has joined and received terrain");
        }
        int clientProgress = player.tickCount - firstClientTick;
        int serverProgress = serverTick - firstServerTick;
        if (clientProgress >= REQUIRED_TICKS && serverProgress >= REQUIRED_TICKS) {
            String evidence = """
                    {"clientTicks": %d, "serverTicksWithPlayer": %d, "loadedChunk": [%d, %d], "islandSpawnBeforeMainSimulation": %s}
                    """.formatted(clientProgress, serverProgress, chunk.x(), chunk.z(),
                            HOLD_MAIN_CHUNK_SIMULATION ? islandSpawnCompleted : null);
            try {
                Files.writeString(client.gameDirectory.toPath().resolve("login.json"), evidence,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (IOException error) {
                throw new UncheckedIOException("Could not record singleplayer login", error);
            }
            phase = Phase.DONE;
            client.stop();
        }
    }

    private void fail(Minecraft client, String reason) {
        LOGGER.error("Singleplayer login failed: {}", reason);
        phase = Phase.DONE;
        client.stop();
    }
}

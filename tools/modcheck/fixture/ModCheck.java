package com.axalotl.fabrolia.modcheck;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.axalotl.fabrolia.modcheck.mixin.ConfirmScreenAccessor;
import com.axalotl.fabrolia.modcheck.mixin.CreateWorldScreenInvoker;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.DatapackLoadFailureScreen;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.ErrorScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Plays one fresh singleplayer world and writes {@code result.json} only after every stage passed
 * and the integrated server stopped normally. The client thread owns {@link #stage}; the server
 * thread reacts to it and publishes a {@link ServerView}.
 */
public final class ModCheck implements ClientModInitializer {
    public static volatile boolean promotionObserved;
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia/ModCheck");

    private static final int STAGE_TICKS = 40;
    private static final int CHUNK_RADIUS = 2;
    /** Beyond the largest vanilla view distance, so the client must drop the home chunks. */
    private static final int AWAY_CHUNKS = 40;
    private static final boolean CROWD = Boolean.getBoolean("fabrolia.crowd.verify");
    private static final int VILLAGERS = CROWD ? 128 : 4;
    public static volatile boolean observedHelperAi;
    public static volatile boolean observedAnimalAi;
    private static final String VILLAGER_TAG = "fabrolia_modcheck";

    // The circuit inside the box, west to east: source, repeater, wires, lamp. It crosses a chunk border.
    private static final int SOURCE_X = -5;
    private static final int WIRE_X = -3;
    private static final int WIRES = 6;
    private static final int CIRCUIT_Z = -4;

    /** Set while a chunk is seeded, so that the ordinary change broadcast sends nothing. */
    private static final ThreadLocal<Boolean> SEEDING = ThreadLocal.withInitial(() -> false);
    private static final AttachmentType<Long> CHUNK_TOKEN = AttachmentRegistry.<Long>create(
            Identifier.fromNamespaceAndPath("fabrolia_modcheck", "chunk_token"),
            builder -> builder.syncWith(ByteBufCodecs.LONG, (target, player) -> !SEEDING.get()));

    private enum Stage {
        TITLE(420), CREATE(120), JOIN(300), POWER_ON(120), POWER_OFF(120), AWAY(180), RETURN(120), DONE(0);

        final int seconds;

        Stage(int seconds) {
            this.seconds = seconds;
        }
    }

    private record ServerView(Stage stage, int stageTicks, int ticks, UUID player, ChunkPos chunk, int villagers) {}

    /** Sampled on the server thread; only the entity reference is replaced from the loading thread. */
    private static final class ObservedVillager {
        final Vec3 start;
        volatile Entity entity;
        Entity sampled;
        int lastTick;
        int ticks;
        boolean moved;

        ObservedVillager(Entity entity) {
            this.start = entity.position();
            this.entity = entity;
        }

        boolean sample() {
            Entity current = entity;
            if (current != sampled) {
                sampled = current;
                lastTick = current.tickCount;
            }
            ticks += current.tickCount - lastTick;
            lastTick = current.tickCount;
            // The group spawns overlapping: ticking AI steps must push every member outwards.
            moved |= current.position().subtract(start).horizontalDistanceSqr() > 0.0025;
            return moved && ticks >= STAGE_TICKS;
        }
    }

    private final Map<UUID, ObservedVillager> villagers = new ConcurrentHashMap<>();
    private volatile Stage stage = Stage.TITLE;
    private volatile ServerView view;
    private volatile BlockPos origin;
    private volatile String serverFailure;
    private volatile String result;

    // Server thread only.
    private Stage serverStage = Stage.TITLE;
    private int serverTicks;
    private int serverStageTicks;

    // Client thread only.
    private long stageStarted;
    private String waitingFor = "the game to load";
    private Screen lastScreen;
    private int screenTicks;
    private int lastPlayerTick;
    private int clientTicks;
    private int clientStageTicks;

    @Override
    public void onInitializeClient() {
        String pack = System.getProperty("fabrolia.test.pack", "");
        if (!Set.of("focused", "full").contains(pack)) {
            throw new IllegalStateException("fabrolia.test.pack must be focused or full, not '" + pack + "'");
        }
        List<String> expected = List.of(System.getProperty("fabrolia.test.expectedMods", "").split(","));
        if (!expected.contains("fabrolia")) {
            throw new IllegalStateException("fabrolia.test.expectedMods must list the selected mods and fabrolia");
        }
        List<String> missing = expected.stream().filter(id -> !FabricLoader.getInstance().isModLoaded(id)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Selected mods were not loaded: " + missing);
        }
        LOGGER.info("Checking Fabrolia {} with the {} pack ({} expected mods)",
                FabricLoader.getInstance().getModContainer("fabrolia").orElseThrow()
                        .getMetadata().getVersion().getFriendlyString(), pack, expected.size());

        ServerChunkEvents.CHUNK_LOAD.register(ModCheck::seedChunk);
        ServerEntityEvents.ENTITY_LOAD.register(this::observeVillager);
        ServerTickEvents.END_SERVER_TICK.register(this::tickServer);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> writeResult());
        ClientTickEvents.END_CLIENT_TICK.register(this::tickClient);
    }

    // ---- server side ----

    /**
     * Fabric broadcasts a changed attachment to players whose view contains the chunk, even before
     * the chunk is sent. Suppressing that here leaves the initial sync, which must follow the chunk
     * packet, as the only way this value can reach the client. It is never changed again.
     */
    private static void seedChunk(ServerLevel level, LevelChunk chunk, boolean generated) {
        if (level.dimension() != Level.OVERWORLD) {
            return;
        }
        SEEDING.set(true);
        try {
            ((AttachmentTarget) chunk).setAttached(CHUNK_TOKEN, token(chunk.getPos()));
        } finally {
            SEEDING.set(false);
        }
    }

    private static long token(ChunkPos pos) {
        return pos.pack() * 0x9E3779B97F4A7C15L ^ 0x0FAB_0331L;
    }

    private void observeVillager(Entity entity, ServerLevel level) {
        if (entity instanceof Villager && entity.entityTags().contains(VILLAGER_TAG)) {
            ObservedVillager known = villagers.putIfAbsent(entity.getUUID(), new ObservedVillager(entity));
            if (known != null) {
                known.entity = entity; // Reloaded with its chunk.
            }
        }
    }

    private void tickServer(MinecraftServer server) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.size() != 1) {
            view = null;
            return;
        }
        ServerPlayer player = players.getFirst();
        Stage current = stage;
        if (current != serverStage) {
            serverStage = current;
            serverStageTicks = 0;
            enterStage(server, player, current);
        }
        serverTicks++;
        serverStageTicks++;
        int ticked = 0;
        for (ObservedVillager villager : villagers.values()) {
            if (villager.sample()) {
                ticked++;
            }
        }
        view = new ServerView(current, serverStageTicks, serverTicks, player.getUUID(), player.chunkPosition(), ticked);
    }

    /** World changes go through commands, the supported way to edit a ticking world from the server thread. */
    private void enterStage(MinecraftServer server, ServerPlayer player, Stage entered) {
        switch (entered) {
            case POWER_ON -> {
                if (!promotionObserved) {
                    throw new IllegalStateException("ModernFix never exercised the owner-only FULL view");
                }
                boolean focused = "focused".equals(System.getProperty("fabrolia.test.pack"));
                if (me.wesley1808.servercore.common.config.Config.get().activationRange().enabled() != focused) {
                    throw new IllegalStateException("Wrong ServerCore activation-range mode for this profile");
                }
                ChunkPos chunk = player.chunkPosition();
                BlockPos o = new BlockPos(chunk.getMinBlockX(),
                        Math.min(player.blockPosition().getY() + 24, 250), chunk.getMinBlockZ());
                origin = o;
                run(server, "fill " + at(o, -6, -1, -6) + " " + at(o, 6, 4, 6) + " minecraft:glass hollow");
                run(server, "fill " + at(o, -6, -1, -6) + " " + at(o, 6, -1, 6) + " minecraft:smooth_stone");
                teleport(server, player, 0);
                BlockPos pen = CROWD ? o.above(7) : o;
                if (CROWD) {
                    // Groups of four in contact, separated enough to admit independent AI turns.
                    run(server, "fill " + at(pen, -15, -1, -7) + " " + at(pen, 16, 4, 8) + " minecraft:glass hollow");
                }
                for (int i = 0; i < VILLAGERS; i++) {
                    int group = i / 4;
                    double x = pen.getX() + (CROWD ? (group % 8) * 4 - 14 : 3) + 0.4 + 0.2 * (i & 1);
                    double z = pen.getZ() + (CROWD ? (group / 8) * 4 - 6 : 3) + 0.4 + 0.2 * ((i >> 1) & 1);
                    run(server, "summon minecraft:villager " + x + " " + pen.getY() + " " + z
                            + " {Tags:[\"" + VILLAGER_TAG + "\"]}");
                    if (CROWD && (i & 1) == 0) {
                        String species = (i & 2) == 0 ? "cow" : "pig";
                        run(server, "summon minecraft:" + species + " " + (x + 0.3) + " " + pen.getY() + " " + z
                                + " {Tags:[\"" + VILLAGER_TAG + "\"]}");
                    }
                }
                run(server, "setblock " + at(o, WIRE_X + WIRES, 0, CIRCUIT_Z) + " minecraft:redstone_lamp");
                for (int i = 0; i < WIRES; i++) {
                    run(server, "setblock " + at(o, WIRE_X + i, 0, CIRCUIT_Z) + " minecraft:redstone_wire");
                }
                // The repeater fires from a scheduled tick, so the wires change during the level's own ticking.
                run(server, "setblock " + at(o, SOURCE_X + 1, 0, CIRCUIT_Z) + " minecraft:repeater[facing=west]");
                run(server, "setblock " + at(o, SOURCE_X, 0, CIRCUIT_Z) + " minecraft:redstone_block");
            }
            case POWER_OFF -> run(server, "setblock " + at(origin, SOURCE_X, 0, CIRCUIT_Z) + " minecraft:air");
            case AWAY -> teleport(server, player, AWAY_CHUNKS * 16);
            case RETURN -> {
                villagers.values().forEach(villager -> villager.ticks = 0);
                teleport(server, player, 0);
            }
            default -> { }
        }
    }

    private void teleport(MinecraftServer server, ServerPlayer player, int distance) {
        run(server, "tp " + player.getUUID() + " " + at(origin, distance, 0, 0));
    }

    private static String at(BlockPos origin, int x, int y, int z) {
        return (origin.getX() + x) + " " + (origin.getY() + y) + " " + (origin.getZ() + z);
    }

    private void run(MinecraftServer server, String command) {
        boolean[] succeeded = new boolean[1];
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack()
                .withCallback((success, value) -> succeeded[0] = success), command);
        if (!succeeded[0] && serverFailure == null) {
            serverFailure = "Command failed: " + command;
        }
    }

    /** Runs at the end of a server stop that did not throw. */
    private void writeResult() {
        String proof = result;
        if (proof == null) {
            return;
        }
        try {
            Files.writeString(FabricLoader.getInstance().getGameDir().resolve("result.json"), proof,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException error) {
            throw new UncheckedIOException("Could not write result.json", error);
        }
    }

    // ---- client side ----

    private void tickClient(Minecraft client) {
        if (stage == Stage.DONE) {
            return;
        }
        if (stageStarted == 0) {
            stageStarted = System.nanoTime();
        }
        if (serverFailure != null) {
            fail(client, serverFailure);
            return;
        }
        if (System.nanoTime() - stageStarted > stage.seconds * 1_000_000_000L) {
            fail(client, "Timed out waiting for " + waitingFor);
            return;
        }
        Screen screen = client.gui.screen();
        if (screen != lastScreen) {
            lastScreen = screen;
            screenTicks = 0;
            if (screen != null) {
                LOGGER.info("Screen {}: {}", screen.getClass().getName(), screen.getTitle().getString());
            }
        }
        screenTicks++;
        if (screen instanceof DisconnectedScreen || screen instanceof ErrorScreen || screen instanceof DeathScreen
                || screen instanceof DatapackLoadFailureScreen
                || screen instanceof AlertScreen && stage != Stage.TITLE) {
            fail(client, screen.getClass().getSimpleName() + ": " + screen.getNarrationMessage().getString());
            return;
        }
        if (client.gui.overlay() != null) {
            return;
        }
        switch (stage) {
            case TITLE -> {
                if (!client.isGameLoadFinished() || screen == null) {
                    return;
                }
                if (!(screen instanceof TitleScreen)) {
                    dismiss(client, screen);
                    return;
                }
                advance(Stage.CREATE, "the world creation screen");
                CreateWorldScreen.openFresh(client, () -> fail(client, "World creation was cancelled"));
            }
            case CREATE -> {
                if (screen instanceof CreateWorldScreen create) {
                    create.getUiState().setName("Fabrolia Mod Check");
                    create.getUiState().setSeed("315209");
                    create.getUiState().setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
                    // Creating the world blocks inside this call, so the stage has to change first.
                    advance(Stage.JOIN, "the local player to join");
                    ((CreateWorldScreenInvoker) create).fabroliaModcheck$create();
                }
            }
            default -> {
                if (screen instanceof TitleScreen) {
                    fail(client, "Returned to the title screen");
                } else if (client.player == null) {
                    // Modded registries can mark even a new world as experimental.
                    if (screen instanceof ConfirmScreen confirm
                            && confirm.getTitle().getContents() instanceof TranslatableContents title
                            && title.getKey().startsWith("selectWorld.warning.")) {
                        ((ConfirmScreenAccessor) confirm).fabroliaModcheck$callback().accept(true);
                    }
                } else if (screen == null) {
                    tickPlay(client);
                } else if (!(screen instanceof LevelLoadingScreen)) {
                    dismiss(client, screen);
                }
            }
        }
    }

    /** Closes a first-run or news screen of another mod: politely first, then by replacing it. */
    private void dismiss(Minecraft client, Screen screen) {
        if (screenTicks == 60) {
            LOGGER.info("Closing {}", screen.getClass().getName());
            screen.onClose();
        } else if (screenTicks == 120) {
            LOGGER.info("Replacing {}", screen.getClass().getName());
            client.gui.setScreen(client.level == null ? new TitleScreen() : null);
        }
    }

    private void tickPlay(Minecraft client) {
        var player = client.player;
        ClientLevel level = client.level;
        var listener = client.getConnection();
        ServerView server = view;
        if (level == null || listener == null || client.getSingleplayerServer() == null
                || !listener.getConnection().isMemoryConnection() || !listener.getConnection().isConnected()) {
            waitingFor = "the connection to the integrated server";
            return;
        }
        if (server == null || server.stage() != stage) {
            waitingFor = "the server to tick with the player";
            return;
        }
        if (player.tickCount != lastPlayerTick) {
            lastPlayerTick = player.tickCount;
            clientTicks++;
            clientStageTicks++;
        }
        if (clientStageTicks < STAGE_TICKS || server.stageTicks() < STAGE_TICKS) {
            waitingFor = "client and server ticks";
            return;
        }
        ChunkPos chunk = player.chunkPosition();
        if (!player.getUUID().equals(server.player()) || level.dimension() != Level.OVERWORLD
                || !chunk.equals(server.chunk())) {
            waitingFor = "client player in " + chunk + " to match the server's in " + server.chunk();
            return;
        }
        if (!chunksDelivered(client, level, chunk)) {
            return;
        }
        switch (stage) {
            case JOIN -> advance(Stage.POWER_ON, "the powered circuit");
            case POWER_ON -> {
                if (atHome(chunk) && circuitIs(level, true) && villagersTick(level, server)) {
                    advance(Stage.POWER_OFF, "the unpowered circuit");
                }
            }
            case POWER_OFF -> {
                if (circuitIs(level, false)) {
                    advance(Stage.AWAY, "the distant chunks");
                }
            }
            case AWAY -> {
                ChunkPos home = ChunkPos.containing(origin);
                if (chunk.getChessboardDistance(home) < AWAY_CHUNKS - 1 || clientChunk(level, home.x(), home.z()) != null) {
                    waitingFor = "the client to leave the home chunks";
                } else {
                    advance(Stage.RETURN, "the home chunks");
                }
            }
            case RETURN -> {
                if (atHome(chunk) && circuitIs(level, false) && villagersTick(level, server)) {
                    if (CROWD && (!observedHelperAi || !observedAnimalAi)) {
                        fail(client, "Crowd helper AI missing: villagers=" + observedHelperAi + ", animals=" + observedAnimalAi);
                        return;
                    }
                    result = "{\"clientTicks\": %d, \"serverTicks\": %d, \"attachment\": true, \"villagers\": %d, \"helperAI\": %b, \"animalAI\": %b}\n"
                            .formatted(clientTicks, server.ticks(), server.villagers(), observedHelperAi, observedAnimalAi);
                    LOGGER.info("All stages passed, stopping: {}", result.strip());
                    stage = Stage.DONE;
                    client.stop();
                }
            }
            default -> throw new IllegalStateException("Not a play stage: " + stage);
        }
    }

    /** Every chunk around the player is loaded on the client and carries its own seeded value. */
    private boolean chunksDelivered(Minecraft client, ClientLevel level, ChunkPos center) {
        for (int x = center.x() - CHUNK_RADIUS; x <= center.x() + CHUNK_RADIUS; x++) {
            for (int z = center.z() - CHUNK_RADIUS; z <= center.z() + CHUNK_RADIUS; z++) {
                LevelChunk chunk = clientChunk(level, x, z);
                if (chunk == null) {
                    waitingFor = "client chunk [" + x + ", " + z + "]";
                    return false;
                }
                Long value = ((AttachmentTarget) chunk).getAttached(CHUNK_TOKEN);
                if (value == null) {
                    waitingFor = "the initial attachment sync of delivered chunk [" + x + ", " + z + "]";
                    return false;
                }
                if (value != token(chunk.getPos())) {
                    fail(client, "Wrong attachment value on client chunk [" + x + ", " + z + "]: " + value);
                    return false;
                }
            }
        }
        return true;
    }

    private static LevelChunk clientChunk(ClientLevel level, int x, int z) {
        return level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
    }

    private boolean atHome(ChunkPos chunk) {
        waitingFor = "the player to arrive at the home chunk";
        return chunk.getChessboardDistance(ChunkPos.containing(origin)) <= 1;
    }

    /** The same result is required from vanilla wires and from Alternate Current. */
    private boolean circuitIs(ClientLevel level, boolean powered) {
        for (int i = 0; i < WIRES; i++) {
            BlockState wire = level.getBlockState(origin.offset(WIRE_X + i, 0, CIRCUIT_Z));
            int power = powered ? 15 - i : 0;
            if (wire.getBlock() != Blocks.REDSTONE_WIRE || wire.getValue(BlockStateProperties.POWER) != power) {
                waitingFor = "power " + power + " in wire " + i + ", which is " + wire;
                return false;
            }
        }
        BlockState lamp = level.getBlockState(origin.offset(WIRE_X + WIRES, 0, CIRCUIT_Z));
        if (lamp.getBlock() != Blocks.REDSTONE_LAMP || lamp.getValue(BlockStateProperties.LIT) != powered) {
            waitingFor = "the lamp to be " + (powered ? "lit" : "unlit") + ", which is " + lamp;
            return false;
        }
        return true;
    }

    private boolean villagersTick(ClientLevel level, ServerView server) {
        long visible = villagers.keySet().stream().filter(id -> level.getEntity(id) instanceof Villager).count();
        waitingFor = VILLAGERS + " villagers; " + server.villagers() + " ticked and moved on the server, "
                + visible + " are on the client";
        return server.villagers() == VILLAGERS && visible == VILLAGERS;
    }

    private void advance(Stage next, String expected) {
        LOGGER.info("{} passed, next is {}", stage, next);
        waitingFor = expected;
        stageStarted = System.nanoTime();
        clientStageTicks = 0;
        stage = next;
    }

    private void fail(Minecraft client, String reason) {
        LOGGER.error("Mod check failed in stage {}: {}", stage, reason);
        stage = Stage.DONE;
        client.stop();
    }
}

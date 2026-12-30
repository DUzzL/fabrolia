package com.axalotl.fabrolia.fabric;

import com.axalotl.fabrolia.common.FabroliaCommon;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.commands.FabroliaCommand;
import com.axalotl.fabrolia.common.compat.mobs.MobAdmission;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.config.OptimizationStatuses;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.fabric.compat.BalmFreshBlockEntities;
import com.axalotl.fabrolia.fabric.spawn.PerPlayerPlugin;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class FabroliaFabric extends FabroliaCommon implements ModInitializer {
    public static final Logger LOGGER = LogManager.getLogger(FabroliaFabric.class);

    @Override
    public void onInitialize() {
        LOGGER.info("Initializing Fabrolia...");
        this.initialize();
        com.axalotl.fabrolia.fabric.config.FabroliaConfig.init();
        PerPlayerPlugin.requireSelection();
        BalmFreshBlockEntities.installIfLoaded();

        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            LOGGER.info("Fabrolia Setting up thread-pool...");
            var mappings = FabricLoader.getInstance().getMappingResolver();
            MobAdmission.start(FabricLoader.getInstance().getAllMods().stream()
                    .filter(mod -> !mod.getMetadata().getType().equals("builtin"))
                    .map(mod -> mod.getOrigin()).filter(origin -> origin.getKind() == ModOrigin.Kind.PATH)
                    .flatMap(origin -> origin.getPaths().stream()),
                    name -> mappings.mapClassName("intermediary", name.replace('/', '.')).replace('.', '/'));
            ParallelProcessor.setServer(server);
            ParallelProcessor.setupThreadPool(FabroliaConfig.getParallelism());
            RegionScheduler.start(server);
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> OptimizationStatuses.start());

        // Event-driven FULL chunk tracking (works with C2ME, which bypasses updateChunkScheduling).
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk, newChunk) ->
                RegionScheduler.onChunkFullChange(world, chunk.getPos().pack(), true, chunk));
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) ->
                RegionScheduler.onChunkFullChange(world, chunk.getPos().pack(), false, chunk));

        // SERVER_STARTING precedes createLevels; create each level's runtime here before chunks load.
        ServerLevelEvents.LOAD.register((server, world) -> RegionScheduler.forLevel(world));
        ServerLevelEvents.UNLOAD.register((server, world) -> RegionScheduler.onLevelUnload(world));

        CommandRegistrationCallback.EVENT.register((dispatcher, _, _) -> FabroliaCommand.register(dispatcher));

        LOGGER.info("Fabrolia Initialized Successfully!");
    }
}

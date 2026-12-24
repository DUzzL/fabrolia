package com.axalotl.fabrolia.fabric;

import com.axalotl.fabrolia.common.FabroliaCommon;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.commands.FabroliaCommand;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.fabric.compat.BalmFreshBlockEntities;
import com.axalotl.fabrolia.fabric.spawn.PerPlayerPlugin;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.resources.Identifier;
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
            ParallelProcessor.setServer(server);
            ParallelProcessor.setupThreadPool(FabroliaConfig.getParallelism());
            // Region scheduler is a no-op when FabroliaConfig.enableRegionThreading=false.
            RegionScheduler.start(server);
        });

        // Reliable, event-driven per-region FULL-chunk tracking — a LevelChunk load/unload
        // IS the FULL gain/loss. Replaces the c2me-bypassed updateChunkScheduling seam whose
        // unload decrement was lost (regions never went empty → eviction reclaimed nothing).
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk, newChunk) ->
                RegionScheduler.onChunkFullChange(world, chunk.getPos().pack(), true, chunk));
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) ->
                RegionScheduler.onChunkFullChange(world, chunk.getPos().pack(), false, chunk));

        // SERVER_STARTING precedes createLevels, so start() bootstraps no level and
        // forLevel used to create each runtime lazily, after prepareLevels had
        // already made saved-ticket chunks FULL: those CHUNK_LOAD transitions found
        // no runtime and were lost (audit D-07). LOAD fires in createLevels on the
        // server thread, before any chunk of that level loads.
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents.LOAD.register(
                (server, world) -> RegionScheduler.forLevel(world));

        // Dynamic-dimension mods: a removed level stops ticking and leaves the memory.
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents.UNLOAD.register(
                (server, world) -> RegionScheduler.onLevelUnload(world));

        CommandRegistrationCallback.EVENT.register((dispatcher, _, _) -> FabroliaCommand.register(dispatcher));

        // Ahead of every other mod: what a mod changes when the server stops must not meet an island that
        // still runs its last tick.
        Identifier beforeOtherMods = Identifier.fromNamespaceAndPath("fabrolia", "before_other_mods");
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(beforeOtherMods, Event.DEFAULT_PHASE);
        ServerLifecycleEvents.SERVER_STOPPING.register(beforeOtherMods, _ -> {
            // Stop region scheduler FIRST so any in-flight cross-region tasks can drain
            // before the fabrolia pool they may submit follow-up work to goes away.
            ParallelProcessor.stopServerRuntime();
        });

        LOGGER.info("Fabrolia Initialized Successfully!");
    }
}

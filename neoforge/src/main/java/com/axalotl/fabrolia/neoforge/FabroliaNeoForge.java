package com.axalotl.fabrolia.neoforge;

import com.axalotl.fabrolia.common.FabroliaCommon;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.commands.FabroliaCommand;
import com.axalotl.fabrolia.common.compat.mobs.MobAdmission;
import com.axalotl.fabrolia.common.config.OptimizationStatuses;
import com.axalotl.fabrolia.common.regions.FreshBlockEntities;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.neoforge.world.NeoForgeFreshBlockEntities;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.javafmlmod.FMLModContainer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import org.slf4j.Logger;

import static com.axalotl.fabrolia.common.config.FabroliaConfig.getParallelism;
import static com.axalotl.fabrolia.neoforge.config.FabroliaConfig.FILE_NAME;
import static com.axalotl.fabrolia.neoforge.config.FabroliaConfig.SPEC;
import static com.axalotl.fabrolia.neoforge.config.FabroliaConfig.loadConfig;

@Mod(FabroliaNeoForge.MOD_ID)
public class FabroliaNeoForge extends FabroliaCommon {
    public static final String MOD_ID = "fabrolia";
    public static final Logger LOGGER = LogUtils.getLogger();

    public FabroliaNeoForge(FMLModContainer container) {
        LOGGER.info("Initializing Fabrolia...");
        // Initialize platform here: command requirements are built during RegisterCommandsEvent,
        // before ServerAboutToStartEvent.
        this.initialize();
        FreshBlockEntities.install(new NeoForgeFreshBlockEntities());
        NeoForge.EVENT_BUS.register(this);
        LOGGER.info("Initializing Fabrolia Config...");
        // ModConfig.Type.LOCAL is both sides, not synced.
        container.registerConfig(ModConfig.Type.LOCAL, SPEC, FILE_NAME);
        LOGGER.info("Fabrolia Initialized Successfully!");
    }

    /** Runs before loadLevel so world loading uses fabrolia.toml; level runtimes follow in LevelEvent.Load. */
    @SubscribeEvent
    public void onServerAboutToStart(ServerAboutToStartEvent event) {
        LOGGER.info("Fabrolia Setting up thread-pool...");
        loadConfig();
        MobAdmission.start(ModList.get().getModFiles().stream()
                .filter(info -> info.getMods().stream().noneMatch(mod -> mod.getModId().equals("minecraft")))
                .map(info -> info.getFile().getFilePath()), name -> name);
        ParallelProcessor.setServer(event.getServer());
        ParallelProcessor.setupThreadPool(getParallelism());
        RegionScheduler.start(event.getServer());
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        OptimizationStatuses.start();
    }

    @SubscribeEvent
    public void registerCommandsEvent(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        FabroliaCommand.register(dispatcher);
    }

    /** Event-driven FULL-chunk tracking (the vanilla updateChunkScheduling seam can be bypassed by C2ME). */
    @SubscribeEvent
    public void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel sl && event.getChunk() instanceof LevelChunk lc) {
            RegionScheduler.onChunkFullChange(sl, lc.getPos().pack(), true, lc);
        }
    }

    @SubscribeEvent
    public void onChunkUnload(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel sl && event.getChunk() instanceof LevelChunk lc) {
            RegionScheduler.onChunkFullChange(sl, lc.getPos().pack(), false, lc);
        }
    }

    @SubscribeEvent
    public void onLevelLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel sl) {
            RegionScheduler.forLevel(sl);
        }
    }

    @SubscribeEvent
    public void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel sl) {
            RegionScheduler.onLevelUnload(sl);
        }
    }
}

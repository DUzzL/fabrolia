package com.axalotl.fabrolia.fabric.compat;

import com.axalotl.fabrolia.common.regions.FreshBlockEntities;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;

/**
 * Balm's {@code OnLoadHandler.onLoad()} on Fabric.
 *
 * <p>Balm collects the block entities a chunk loads or adds in a list on the level and calls
 * {@code onLoad} at the head of {@code Level.tickBlockEntities}. Fabrolia does not run that method
 * for a level with islands, so the calls never came (a Waystones waystone stayed unnamed, a
 * container of Cooking for Blockheads did not connect), while several islands wrote to the list.
 * {@code BalmLevelMixin} sends them to {@link FreshBlockEntities} instead.
 *
 * <p>Balm is optional and not on the compile class path; its interface is called by method handle.
 */
public final class BalmFreshBlockEntities implements FreshBlockEntities.Hook {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia");

    private final Class<?> handlerType;
    private final MethodHandle onLoad;
    private final VarHandle ownList;

    private BalmFreshBlockEntities() throws ReflectiveOperationException {
        this.handlerType = Class.forName("net.blay09.mods.balm.world.level.block.entity.OnLoadHandler");
        this.onLoad = MethodHandles.publicLookup()
                .findVirtual(this.handlerType, "onLoad", MethodType.methodType(void.class))
                .asType(MethodType.methodType(void.class, BlockEntity.class));
        this.ownList = MethodHandles.privateLookupIn(Level.class, MethodHandles.lookup())
                .findVarHandle(Level.class, "balm$pendingBlockEntityOnLoadCallbacks", List.class);
    }

    public static void installIfLoaded() {
        if (!FabricLoader.getInstance().isModLoaded("balm")) return;
        try {
            FreshBlockEntities.install(new BalmFreshBlockEntities());
        } catch (ReflectiveOperationException unknownVersion) {
            LOGGER.warn("Fabrolia does not know this version of balm. Block entities of mods that use it"
                    + " may miss their load step", unknownVersion);
        }
    }

    @Override
    public boolean loads(BlockEntity blockEntity) {
        return this.handlerType.isInstance(blockEntity);
    }

    /** Balm has no check. */
    @Override
    public boolean skips(BlockEntity blockEntity) {
        return false;
    }

    @Override
    public void onLoad(BlockEntity blockEntity) {
        try {
            this.onLoad.invokeExact(blockEntity);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable checked) {
            throw new IllegalStateException(checked); // the interface declares none
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<BlockEntity> takeOwnList(ServerLevel level) {
        List<BlockEntity> own = (List<BlockEntity>) this.ownList.get((Level) level);
        if (own.isEmpty()) return List.of();
        List<BlockEntity> taken = new ArrayList<>(own);
        own.clear();
        return taken;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void addToOwnList(ServerLevel level, List<BlockEntity> blockEntities) {
        ((List<BlockEntity>) this.ownList.get((Level) level)).addAll(blockEntities);
    }
}

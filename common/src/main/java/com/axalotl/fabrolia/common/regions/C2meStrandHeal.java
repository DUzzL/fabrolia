package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Detects C2ME's {@code ItemHolder.FLAG_BROKEN} latch. When a chunk upgrade throws, C2ME sets
 * {@code FLAG_BROKEN} without failing pending status futures and skips the holder forever, hanging
 * later {@code getChunk(FULL)} calls. Rather than retrying a partially failed upgrade, Fabrolia
 * fail-stops on a broken latch; without C2ME (or if reflection fails), the probe declines.
 */
public final class C2meStrandHeal {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-C2meHeal");

    private C2meStrandHeal() {}

    public enum Probe {
        /** Holder is not C2ME's, or reflection bootstrap failed. */
        NOT_APPLICABLE,
        /** C2ME holder inspected; {@code FLAG_BROKEN} is not set. */
        NOT_BROKEN
    }

    private static volatile boolean bootstrapTried;
    private static volatile boolean bootstrapOk;
    private static Field newHolderField;
    private static Method getFlags;
    private static Method isOpen;
    private static Method getStatus;
    private static Method getTargetStatus;
    private static int flagBroken = 2;

    private static final String VANILLA_IFACE =
            "com.ishland.c2me.rewrites.chunksystem.common.NewChunkHolderVanillaInterface";

    /**
     * Called from chunk-bridge timeout paths. Declines if optional bootstrap fails; fail-stops if a
     * recognized C2ME holder has {@code FLAG_BROKEN} or reflection throws after entry.
     */
    public static Probe inspectAndMaybeHeal(Object chunkHolder, Object chunkMap, long pos) {
        try {
            if (chunkHolder == null || chunkMap == null) {
                return Probe.NOT_APPLICABLE;
            }
            if (!chunkHolder.getClass().getName().equals(VANILLA_IFACE)) {
                return Probe.NOT_APPLICABLE;
            }
            if (!bootstrap(chunkHolder.getClass())) {
                return Probe.NOT_APPLICABLE;
            }
            Object itemHolder = newHolderField.get(chunkHolder);
            if (itemHolder == null || !(Boolean) isOpen.invoke(itemHolder)) {
                return Probe.NOT_APPLICABLE;
            }
            int flags = (Integer) getFlags.invoke(itemHolder);
            Object status = getStatus.invoke(itemHolder);
            Object target = getTargetStatus.invoke(itemHolder);
            if ((flags & flagBroken) == 0) {
                LOGGER.warn("[fabrolia] c2me holder at [{}, {}] stalled but NOT broken-latched "
                                + "(flags={} status={} target={}) — dormant-busy family, report this",
                        ChunkPos.getX(pos), ChunkPos.getZ(pos), flags, status, target);
                return Probe.NOT_BROKEN;
            }
            IllegalStateException failure = new IllegalStateException(
                    "c2me FLAG_BROKEN after failed chunk upgrade at ["
                            + ChunkPos.getX(pos) + ", " + ChunkPos.getZ(pos)
                            + "] status=" + status + " target=" + target
                            + " (no clearFlag/markDirty retry performed)");
            publishFatalAndRethrow(failure);
            return Probe.NOT_BROKEN;
        } catch (InvocationTargetException targetFailure) {
            Throwable cause = targetFailure.getCause();
            publishFatalAndRethrow(cause == null ? targetFailure : cause);
            return Probe.NOT_APPLICABLE;
        } catch (ReflectiveOperationException reflectionFailure) {
            publishFatalAndRethrow(reflectionFailure);
            return Probe.NOT_APPLICABLE;
        }
    }

    private static synchronized boolean bootstrap(Class<?> vanillaIfaceClass) {
        if (bootstrapTried) {
            return bootstrapOk;
        }
        bootstrapTried = true;
        try {
            newHolderField = vanillaIfaceClass.getDeclaredField("newHolder");
            newHolderField.setAccessible(true);
            Class<?> itemHolder = Class.forName("com.ishland.flowsched.scheduler.ItemHolder",
                    false, vanillaIfaceClass.getClassLoader());
            getFlags = itemHolder.getMethod("getFlags");
            isOpen = itemHolder.getMethod("isOpen");
            getStatus = itemHolder.getMethod("getStatus");
            getTargetStatus = itemHolder.getMethod("getTargetStatus");
            flagBroken = itemHolder.getField("FLAG_BROKEN").getInt(null);
            bootstrapOk = true;
        } catch (ReflectiveOperationException | SecurityException | LinkageError unavailable) {
            LOGGER.warn("[fabrolia] c2me strand probe unavailable on this c2me build: {}",
                    unavailable.toString());
            bootstrapOk = false;
        }
        return bootstrapOk;
    }

    private static void publishFatalAndRethrow(Throwable failure) {
        FailStops.<RuntimeException>rethrow(
                RegionScheduler.publishFatalAndSelectWinner(failure));
    }
}

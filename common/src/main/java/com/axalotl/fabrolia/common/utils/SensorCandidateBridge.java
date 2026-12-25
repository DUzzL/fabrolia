package com.axalotl.fabrolia.common.utils;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Pluggable provider (Rustmi) for the nearest-living-entities sensor query in
 * {@code NearestLivingEntitiesSensorMixin}. Must return the same entity set as vanilla
 * ({@code e != body && e.isAlive()}, live box check) in any order, or {@code null} to decline
 * and fall back to vanilla. Exceptions propagate without falling back.
 */
public final class SensorCandidateBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(SensorCandidateBridge.class);

    public interface Provider {
        /** Living entities matching vanilla's sensor query, or {@code null} to decline. */
        List<LivingEntity> nearestLiving(ServerLevel level, LivingEntity body, double followRange);
    }

    private static volatile Provider provider;

    private SensorCandidateBridge() {}

    /** Last registration wins. */
    public static void register(Provider p) {
        provider = p;
        LOGGER.info("Sensor candidate provider registered: {}", p.getClass().getName());
    }

    /** Queries the provider, returning {@code null} only when absent or explicitly declined. */
    public static List<LivingEntity> tryNearestLiving(ServerLevel level, LivingEntity body, double followRange) {
        Provider p = provider;
        if (p == null) return null;
        return p.nearestLiving(level, body, followRange);
    }
}

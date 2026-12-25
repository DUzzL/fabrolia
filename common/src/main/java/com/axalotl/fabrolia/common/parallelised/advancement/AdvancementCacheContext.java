package com.axalotl.fabrolia.common.parallelised.advancement;

import java.util.IdentityHashMap;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/**
 * Per-trigger evaluation scope that caches a player's {@code saveWithoutId} tag across all
 * listeners before any award runs (awards run outside the scope and see fresh NBT).
 * In fire-time mode, {@code ender_pearls} is omitted (safe for {@code NbtUtils.compareNbt} subset
 * matching); predicates touching {@code ender_pearls} or an unowned player raise {@link RouteSignal}
 * so the caller routes to the fenced Main lane for full serialization.
 */
public final class AdvancementCacheContext {
    private static final int NONE = 0;
    private static final int FIRE_TIME = 1;
    private static final int QUIESCENT = 2;

    private static final String ENDER_PEARLS = "ender_pearls";

    static final Object ROUTE = new Object();

    private static final class Frame {
        int mode;
        boolean routeRequested;
        IdentityHashMap<ServerPlayer, CompoundTag> cache;
    }

    private static final ThreadLocal<Frame> FRAME = ThreadLocal.withInitial(Frame::new);

    private AdvancementCacheContext() {}

    @FunctionalInterface
    interface Evaluation<A, B, C> {
        Object evaluate(A a, B b, C c);
    }

    /**
     * Preallocated, stackless, suppression-free (try-with-resources in entity serialization may call addSuppressed).
     */
    static final class RouteSignal extends RuntimeException {
        static final RouteSignal INSTANCE = new RouteSignal();

        private RouteSignal() {
            super("advancement evaluation needs the fenced Main lane", null, false, false);
        }
    }

    static <A, B, C> Object evaluateAtFireTime(Evaluation<A, B, C> body, A a, B b, C c) {
        Frame frame = FRAME.get();
        int mode = frame.mode;
        boolean routeRequested = frame.routeRequested;
        IdentityHashMap<ServerPlayer, CompoundTag> cache = frame.cache;
        frame.mode = FIRE_TIME;
        frame.routeRequested = false;
        frame.cache = null;
        try {
            Object result = body.evaluate(a, b, c);
            // Guard against predicates that catch and swallow RouteSignal.
            return frame.routeRequested ? ROUTE : result;
        } catch (RouteSignal signal) {
            return ROUTE;
        } finally {
            frame.mode = mode;
            frame.routeRequested = routeRequested;
            frame.cache = cache;
        }
    }

    /** Evaluates with complete player serialization under quiescent ownership. */
    static <A, B, C> Object evaluateQuiescent(Evaluation<A, B, C> body, A a, B b, C c) {
        Frame frame = FRAME.get();
        int mode = frame.mode;
        boolean routeRequested = frame.routeRequested;
        IdentityHashMap<ServerPlayer, CompoundTag> cache = frame.cache;
        frame.mode = QUIESCENT;
        frame.routeRequested = false;
        frame.cache = null;
        try {
            return body.evaluate(a, b, c);
        } finally {
            frame.mode = mode;
            frame.routeRequested = routeRequested;
            frame.cache = cache;
        }
    }

    /** Routes fire-time player NBT compares that inspect ender pearls or an unowned player. */
    public static void checkFireTimeCompare(Entity entity, CompoundTag expected) {
        if (!(entity instanceof ServerPlayer player)) return;
        Frame frame = FRAME.get();
        if (frame.mode == FIRE_TIME && (expected.contains(ENDER_PEARLS)
                || !com.axalotl.fabrolia.common.regions.PlayerTurnOwnership.currentThreadOwns(player))) {
            frame.routeRequested = true;
            throw RouteSignal.INSTANCE;
        }
    }

    public static boolean excludesEnderPearls() {
        return FRAME.get().mode == FIRE_TIME;
    }

    public static CompoundTag getOrComputePlayerNbt(ServerPlayer player, Supplier<CompoundTag> vanillaFetch) {
        Frame frame = FRAME.get();
        if (frame.mode == NONE) {
            return null;
        }
        IdentityHashMap<ServerPlayer, CompoundTag> cache = frame.cache;
        if (cache == null) {
            cache = new IdentityHashMap<>(4);
            frame.cache = cache;
        }
        CompoundTag tag = cache.get(player);
        if (tag == null) {
            tag = vanillaFetch.get();
            cache.put(player, tag);
        }
        return tag;
    }
}

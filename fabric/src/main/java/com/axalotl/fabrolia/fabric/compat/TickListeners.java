package com.axalotl.fabrolia.fabric.compat;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.Set;

/**
 * Gives every listener of Fabric API's tick events a window of its own ({@link ForeignMainWork}). Without it all
 * listeners of an event share one, so that a mod which only reads would wait for islands because another one writes.
 */
public final class TickListeners {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-ModWork");
    private static final String TICK_EVENTS = "net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents$";
    private static final Set<String> BLOCK_USE = Set.of(
            "net.fabricmc.fabric.api.event.player.UseBlockCallback",
            "net.fabricmc.fabric.api.event.player.BlockEvents$UseItemOnCallback",
            "net.fabricmc.fabric.api.event.player.BlockEvents$UseWithoutItemCallback",
            "net.fabricmc.fabric.api.event.player.ItemEvents$UseOnCallback");
    private static boolean unknownEvent;
    private static boolean hooked;

    private TickListeners() {}

    /** @return what the event has to call for {@code listener}, which is being registered */
    public static Object inWindow(Object event, Object listener) {
        hooked = true;
        Class<?> type = listenerType(event);
        if (listener != null && type != null && BLOCK_USE.contains(type.getName())
                && ForeignMainWork.isForeign(listener.getClass())
                && !listener.getClass().getName().startsWith("net.fabricmc.")) {
            LOGGER.debug("Clicks on blocks stay on the server thread for {}", listener.getClass().getName());
            ForeignMainWork.listensToBlockUse = () -> true;
        }
        if (listener == null || type == null || !type.getName().startsWith(TICK_EVENTS)
                || !ForeignMainWork.isForeign(listener.getClass())) return listener;
        if (type == ServerTickEvents.StartTick.class && listener instanceof ServerTickEvents.StartTick start) {
            return new Start(start);
        }
        if (type == ServerTickEvents.EndTick.class && listener instanceof ServerTickEvents.EndTick end) {
            return new End(end);
        }
        if (type == ServerTickEvents.StartLevelTick.class && listener instanceof ServerTickEvents.StartLevelTick start) {
            return new StartLevel(start);
        }
        if (type == ServerTickEvents.EndLevelTick.class && listener instanceof ServerTickEvents.EndLevelTick end) {
            return new EndLevel(end);
        }
        return listener;
    }

    /** To be called after a registration: if the hook did not see it, clicks stay on the server thread. */
    public static void checkHook() {
        if (!hooked) ForeignMainWork.listensToBlockUse = () -> true;
    }

    /** The event keeps its listeners in an array of their type. Its class is not part of Fabric's API. */
    private static Class<?> listenerType(Object event) {
        for (Class<?> owner = event.getClass(); owner != null; owner = owner.getSuperclass()) {
            try {
                Field handlers = owner.getDeclaredField("handlers");
                handlers.setAccessible(true);
                return handlers.get(event).getClass().getComponentType();
            } catch (NoSuchFieldException inherited) {
                // Declared further up.
            } catch (ReflectiveOperationException | RuntimeException changed) {
                break;
            }
        }
        if (!unknownEvent) {
            unknownEvent = true;
            ForeignMainWork.listensToBlockUse = () -> true;
            LOGGER.warn("Unknown event class {}: the tick listeners of all mods share one window", event.getClass());
        }
        return null;
    }

    private record Start(ServerTickEvents.StartTick listener) implements ServerTickEvents.StartTick {
        @Override
        public void onStartTick(MinecraftServer server) {
            ForeignMainWork.run(listener, null, () -> listener.onStartTick(server));
        }

        @Override
        public String toString() {
            return listener.toString();
        }
    }

    private record End(ServerTickEvents.EndTick listener) implements ServerTickEvents.EndTick {
        @Override
        public void onEndTick(MinecraftServer server) {
            ForeignMainWork.run(listener, null, () -> listener.onEndTick(server));
        }

        @Override
        public String toString() {
            return listener.toString();
        }
    }

    private record StartLevel(ServerTickEvents.StartLevelTick listener) implements ServerTickEvents.StartLevelTick {
        @Override
        public void onStartTick(ServerLevel level) {
            ForeignMainWork.run(listener, level, () -> listener.onStartTick(level));
        }

        @Override
        public String toString() {
            return listener.toString();
        }
    }

    private record EndLevel(ServerTickEvents.EndLevelTick listener) implements ServerTickEvents.EndLevelTick {
        @Override
        public void onEndTick(ServerLevel level) {
            ForeignMainWork.run(listener, level, () -> listener.onEndTick(level));
        }

        @Override
        public String toString() {
            return listener.toString();
        }
    }
}

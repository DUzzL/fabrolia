package com.axalotl.fabrolia.common.regions;

import net.minecraft.resources.Identifier;

import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * All-island fence for vanilla's JSON-RPC management service (dedicated server).
 *
 * <p>Management tasks run on Main between ticks, where islands still tick in Fabrolia. Known
 * read-only methods skip the fence; all others (including mod-registered methods) run under the
 * bounded fence. Body {@link RuntimeException}s propagate as JSON-RPC errors; other Throwables are fatal.
 */
public final class ManagementRpcFence {
    private static final long FENCE_TRY_NANOS = 5_000_000_000L;

    /** Read-only {@code minecraft:} paths ({@code IncomingRpcMethods}). */
    static final Set<String> READ_ONLY = Set.of(
            "allowlist", "bans", "ip_bans", "operators", "players", "gamerules", "server/status",
            "serversettings/autosave", "serversettings/difficulty", "serversettings/enforce_allowlist",
            "serversettings/use_allowlist", "serversettings/max_players",
            "serversettings/pause_when_empty_seconds", "serversettings/player_idle_timeout",
            "serversettings/allow_flight", "serversettings/motd", "serversettings/spawn_protection_radius",
            "serversettings/force_game_mode", "serversettings/game_mode", "serversettings/view_distance",
            "serversettings/simulation_distance", "serversettings/accept_transfers",
            "serversettings/status_heartbeat_interval", "serversettings/operator_user_permission_level",
            "serversettings/hide_online_players", "serversettings/status_replies",
            "serversettings/entity_broadcast_range");

    /** Management method bodies that ran under the all-island fence taken for them. */
    static final LongAdder FENCED = new LongAdder();

    private ManagementRpcFence() {}

    public static boolean readOnly(Identifier method) {
        return "minecraft".equals(method.getNamespace()) && READ_ONLY.contains(method.getPath());
    }

    /** The Main task body of one management method, fenced unless the method only reads. */
    public static <T> Supplier<T> wrap(Identifier method, Supplier<T> body) {
        if (readOnly(method)) return body;
        return () -> runFenced(method, body);
    }

    static <T> T runFenced(Identifier method, Supplier<T> body) {
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            throw fail("JSON-RPC method " + method + " entered on a region worker");
        }
        if (IslandCommands.inRoutedBatch() || !IslandCommands.requiresMainFence()
                || IslandCommands.fenceWindowHeld()) {
            // No island runs beside this body, or this thread already holds the quiescent window.
            Outcome<T> outcome = new Outcome<>();
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(body));
            return outcome.result();
        }
        if (CommandState.mainWindowHeld()) {
            throw fail("JSON-RPC method " + method + " inside a command-state window");
        }
        if (!IslandCommands.quiesceAllExcept(null, FENCE_TRY_NANOS)) {
            throw fail("could not fence the JSON-RPC method body: " + method);
        }
        Outcome<T> outcome = new Outcome<>();
        Throwable failure = null;
        try {
            RegionScheduler.commitSuccessIfHealthy(FENCED::increment);
            RegionScheduler.runSuccessBodyIfHealthy(() -> outcome.run(body));
        } catch (Throwable thrown) {
            // Not an ordinary JSON-RPC error: close the start gate before the first claim is released.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        IslandCommands.releaseAllExceptAndPropagate(failure);
        return outcome.result();
    }

    private static RuntimeException fail(String message) {
        IslandCommands.publishAndPropagate(new IllegalStateException(message));
        return new IllegalStateException(message);
    }

    /** Keeps a body's RuntimeException out of the success gate, which treats every Throwable as fatal. */
    private static final class Outcome<T> {
        private T value;
        private RuntimeException ordinary;

        void run(Supplier<T> body) {
            try {
                value = body.get();
            } catch (RuntimeException e) {
                ordinary = e;
            }
        }

        T result() {
            if (ordinary != null) throw ordinary;
            return value;
        }
    }
}

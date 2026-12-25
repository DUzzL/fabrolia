package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Diagnostic per-tick trace of island clocks against Main ({@code -Dfabrolia.debug.clockTrace=N},
 * max lines; off by default). Logs microsecond {@code System.nanoTime()} stamps at island births,
 * unit completions, level heads, and fence edges.
 */
public final class ClockTrace {
    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-ClockTrace");
    static final int LIMIT = Integer.getInteger("fabrolia.debug.clockTrace", 0);
    public static final boolean ENABLED = LIMIT > 0;
    private static final AtomicInteger LINES = new AtomicInteger();

    private ClockTrace() {}

    private static boolean take() {
        return LINES.incrementAndGet() <= LIMIT;
    }

    private static long us(long nanos) {
        return nanos / 1_000L;
    }

    static void birth(String dim, long id, long gameTime, long lead) {
        if (!take()) return;
        MinecraftServer server = RegionScheduler.getServer();
        long behind = server == null ? 0L : System.nanoTime() - server.getNextTickTime();
        LOGGER.info("CT birth t={} dim={} island={} gt={} lead={} L0={} mainBehindUs={}", us(System.nanoTime()),
                dim, id, gameTime, lead, gameTime + lead, us(behind));
    }

    static void levelHead(ServerLevel level) {
        if (!take()) return;
        MinecraftServer server = level.getServer();
        long now = System.nanoTime();
        LOGGER.info("CT level t={} dim={} W={} G={} mainBehindUs={}", us(now), level.dimension().identifier(),
                level.getGameTime(), server.getTickCount(), us(now - server.getNextTickTime()));
    }

    static void unit(IslandRegistry.PIsland island, long startNanos, long endNanos, long nextL, long oldDeadline,
                     long newDeadline, boolean missed) {
        if (!take()) return;
        ServerLevel level = island.level;
        long w = level == null ? -1L : IslandClock.wallTime(level);
        LOGGER.info("CT unit start={} end={} dim={} island={} L={} W={} deadline={} next={} missed={} lagUs={}",
                us(startNanos), us(endNanos), level == null ? "?" : level.dimension().identifier(), island.id, nextL,
                w, us(oldDeadline), us(newDeadline), missed, us(island.lagNanos));
    }

    /** Unit held at {@code l} on its open halo frontier for Main's rebuild or scheduled-tick preflight. */
    static void held(IslandRegistry.PIsland island, long l, boolean frontier) {
        if (!take()) return;
        ServerLevel level = island.level;
        LOGGER.info("CT hold t={} dim={} island={} L={} frontier={}", us(System.nanoTime()),
                level == null ? "?" : level.dimension().identifier(), island.id, l, frontier);
    }

    /** Main runs a routed island body bound to its island's L. */
    static void routed(long ownerTime, long island, String command) {
        if (!take()) return;
        LOGGER.info("CT routed t={} L={} island={} mainTick={} cmd={}", us(System.nanoTime()), ownerTime, island,
                MainClock.tick(), command);
    }

    /** Player entity body ({@code E}: ServerPlayer.tick) or {@code doTick} ({@code D}). */
    public static void playerBody(char kind, ServerPlayer player) {
        if (!take()) return;
        Thread thread = Thread.currentThread();
        long l = thread instanceof RegionWorkerThread ? IslandClock.contextTime() : Long.MIN_VALUE;
        MinecraftServer server = RegionScheduler.getServer();
        LOGGER.info("CT pbody t={} k={} p={} th={} L={} mainTick={} G={} dead={}", us(System.nanoTime()), kind,
                player.getScoreboardName(), thread.getName(), l, MainClock.tick(),
                server == null ? -1 : server.getTickCount(), player.isDeadOrDying());
    }

    /** Purge pass kept a ticket whose chunk still loads ({@code IslandTicketSteps.waitsForLoad}). */
    public static void ticketAwaitsLoad(ServerLevel level, TicketType type, long chunkPos) {
        if (!take()) return;
        MinecraftServer server = RegionScheduler.getServer();
        LOGGER.info("CT ticket-load t={} dim={} type={} chunk={},{} G={}", us(System.nanoTime()),
                level.dimension().identifier(), BuiltInRegistries.TICKET_TYPE.getKey(type),
                ChunkPos.getX(chunkPos), ChunkPos.getZ(chunkPos),
                server == null ? -1 : server.getTickCount());
    }

    /** Main edge: {@code #tick} head, connection tick, or publish. */
    public static void mainEdge(String edge) {
        if (!take()) return;
        MinecraftServer server = RegionScheduler.getServer();
        LOGGER.info("CT main t={} edge={} mainTick={} G={}", us(System.nanoTime()), edge, MainClock.tick(),
                server == null ? -1 : server.getTickCount());
    }

    /** Main edge with a duration in µs: end of the lead wait or a nested call. */
    static void mainSpan(String edge, long nanos) {
        if (!take()) return;
        MinecraftServer server = RegionScheduler.getServer();
        LOGGER.info("CT main t={} edge={} dt={} mainTick={} G={}", us(System.nanoTime()), edge, nanos / 1_000L,
                MainClock.tick(), server == null ? -1 : server.getTickCount());
    }

    /** Lifecycle mutation of an A5 player on Main (routed tp, kill, dimension change). */
    static void lifecycle(ServerPlayer player, String kind, String phase, long lastTurnL, boolean owes) {
        if (!take()) return;
        LOGGER.info("CT lifecycle t={} p={} kind={} phase={} lastTurnL={} mainTick={} owes={} th={}",
                us(System.nanoTime()), player.getScoreboardName(), kind, phase, lastTurnL, MainClock.tick(), owes,
                Thread.currentThread().getName());
    }

    /** Main's listener-tick decision for an A5 player at its connection tick or replay. */
    static void listener(ServerPlayer player, String decision, String phase) {
        if (!take()) return;
        MinecraftServer server = RegionScheduler.getServer();
        LOGGER.info("CT listener t={} p={} d={} phase={} mainTick={} G={}", us(System.nanoTime()),
                player.getScoreboardName(), decision, phase, MainClock.tick(),
                server == null ? -1 : server.getTickCount());
    }

    /** Main drains an A5 player's Main ingress. */
    static void ingress(ServerPlayer player, int size) {
        if (!take()) return;
        MinecraftServer server = RegionScheduler.getServer();
        LOGGER.info("CT ingress t={} p={} n={} mainTick={} G={}", us(System.nanoTime()),
                player == null ? "?" : player.getScoreboardName(), size, MainClock.tick(),
                server == null ? -1 : server.getTickCount());
    }

    /** A5 Main handoff published (call site, thread, packet, and owed ticks). */
    static void handoffPublished(ServerPlayer player, AsyncIslandPlayerTicks.PlayerState state, boolean entity) {
        if (!take()) return;
        StackTraceElement[] st = new Throwable().getStackTrace();
        StringBuilder site = new StringBuilder();
        for (int i = 2; i < Math.min(st.length, 5); i++) {
            if (i > 2) site.append('<');
            site.append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
        }
        AsyncIslandPlayerTicks.InboundPacket mip = state.mainInteractionPacket;
        String packet = mip == null || mip.packet() == null ? "-" : mip.packet().getClass().getSimpleName();
        LOGGER.info("CT hpub t={} p={} site={} packet={} entity={} owedE={} owedD={} lastTurnL={} L={} mainTick={} th={}",
                us(System.nanoTime()), player.getScoreboardName(), site, packet, entity, state.owedHandoffEntityL,
                state.owedHandoffListenerL, state.lastIslandTurnL, IslandClock.contextTime(), MainClock.tick(),
                Thread.currentThread().getName());
    }

    /** A5 Main handoff continuation finished (player is Main's). */
    static void handoffDone(ServerPlayer player) {
        if (!take()) return;
        LOGGER.info("CT handoff t={} p={} mainTick={}", us(System.nanoTime()), player.getScoreboardName(),
                MainClock.tick());
    }

    /** A5 player's late turn (listener tick / doTick) on its island at L. */
    static void playerLate(IslandRegistry.PIsland island) {
        if (!take()) return;
        ServerLevel level = island.level;
        LOGGER.info("CT late t={} dim={} island={} L={}", us(System.nanoTime()),
                level == null ? "?" : level.dimension().identifier(), island.id, IslandClock.contextTime());
    }

    /** Level-order wait that exceeded its bound. */
    static void orderTimeout(IslandRegistry.PIsland island, long l, IslandRegistry.PIsland other, long waitedNanos,
                             long stallNanos, String kind) {
        if (!take()) return;
        LOGGER.info("CT order-timeout t={} island={} L={} other={} otherL={} otherClaim={} waitedUs={} stallUs={} kind={}",
                us(System.nanoTime()), island.id, l, other.id, other.logicalTick, other.unitClaim.get(),
                us(waitedNanos), us(stallNanos), kind);
    }

    /** Island coordinator queued a routed body for Main. */
    static void routedQueued(long ownerTime, long island, String command) {
        if (!take()) return;
        LOGGER.info("CT rq t={} L={} island={} mainTick={} th={} cmd={}", us(System.nanoTime()), ownerTime, island,
                MainClock.tick(), Thread.currentThread().getName(), command);
    }

    /** Main deferred an observing routed body behind players. */
    static void routedDeferred(long ownerTime, long island, String command) {
        if (!take()) return;
        LOGGER.info("CT rdefer t={} L={} island={} mainTick={} cmd={}", us(System.nanoTime()), ownerTime, island,
                MainClock.tick(), command);
    }

    /** Player park exceeded its bound (times in microseconds). */
    static void parkTimeout(IslandRegistry.PIsland island, long l, long wallNanos, long frameNanos, long stallNanos,
                            boolean capped, String record) {
        if (!take()) return;
        LOGGER.info("CT parkTimeout t={} island={} L={} wallUs={} frameUs={} stallUs={} capped={} {}",
                us(System.nanoTime()), island.id, l, us(wallNanos), us(frameNanos), us(stallNanos), capped, record);
    }

    /** Samples the Server thread's top stack frames while a player park waits (diagnostic only). */
    static void mainStack(String label, IslandRegistry.PIsland island, long l) {
        if (!take()) return;
        MinecraftServer server = RegionScheduler.getServer();
        Thread main = server == null ? null : server.getRunningThread();
        if (main == null) return;
        StackTraceElement[] stack = main.getStackTrace();
        StringBuilder b = new StringBuilder(1024);
        int n = Math.min(stack.length, 14);
        for (int i = 0; i < n; i++) {
            if (i > 0) b.append(" < ");
            StackTraceElement e = stack[i];
            String cls = e.getClassName();
            b.append(cls.substring(cls.lastIndexOf('.') + 1)).append('.').append(e.getMethodName())
                    .append(':').append(e.getLineNumber());
        }
        LOGGER.info("CT mainStack t={} label={} island={} L={} mainTick={} state={} stack={}", us(System.nanoTime()),
                label, island.id, l, MainClock.tick(), main.getState(), b);
    }

    /** An order wait that excluded stalls of the waiter (so far in this wait) and then ended in time. */
    static void orderStall(IslandRegistry.PIsland island, long l, IslandRegistry.PIsland other, long stallNanos,
                           long stallMaxNanos) {
        if (!take()) return;
        LOGGER.info("CT order-stall t={} island={} L={} other={} otherL={} stallUs={} stallMaxUs={}",
                us(System.nanoTime()), island.id, l, other.id, other.logicalTick, us(stallNanos), us(stallMaxNanos));
    }

    /** A fenced landing scan found {@code island} not complete against {@code boundary} (nanoTime). */
    static void landingScan(IslandRegistry.PIsland island, int cls, long boundary, long next, long started) {
        if (!take()) return;
        MinecraftServer server = RegionScheduler.getServer();
        ServerLevel level = island.level;
        long now = System.nanoTime();
        LOGGER.info("CT land t={} dim={} island={} class={} L={} W={} boundaryUs={} nextUs={} startedUs={} mainTick={}"
                        + " mainBehindUs={}", us(now), level == null ? "?" : level.dimension().identifier(), island.id,
                cls, island.logicalTick, level == null ? -1L : IslandClock.wallTime(level), us(boundary), us(next),
                us(started), MainClock.tick(), server == null ? 0L : us(now - server.getNextTickTime()));
    }

    /** A Nether portal body ran: its source tick, the tick its destination islands had to have run,
     *  the lowest tick they had, Main's tick and how long the body waited for them. */
    static void netherBody(ServerLevel source, long sourceTick, long through, long destinationTick, long waitedNanos,
                           boolean bounded, boolean denied) {
        if (!take()) return;
        LOGGER.info("CT nether t={} from={} S={} through={} D={} mainTick={} waitedUs={} bounded={} denied={}",
                us(System.nanoTime()), source.dimension().identifier(), sourceTick,
                through == Long.MIN_VALUE ? "-" : String.valueOf(through), destinationTick, MainClock.tick(),
                us(waitedNanos), bounded, denied);
    }

    static void fence(String edge) {
        if (!take()) return;
        LOGGER.info("CT fence t={} {}", us(System.nanoTime()), edge);
    }
}

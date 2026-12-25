package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Provenance of work an island left to Main (pearl landing, distant-player stat, reward function).
 *
 * <p>Command blocks of tick {@code t} run before entities of {@code t}, so other islands' work from
 * {@code t - 1} (or {@code t} in an earlier-ticked level) precedes them; their own island's work always does.
 * {@code tick == -1} means no island tick left the work.
 */
public record HandedOver(long tick, IslandRegistry.PIsland island) {

    private static final HandedOver NO_ISLAND = new HandedOver(-1L, null);

    /** Main-confined: work currently running on Main, or null. */
    private static HandedOver running;
    /** Main-confined: bodies still waiting for a fence, outermost first. */
    private static final ArrayDeque<Waiting> WAITING = new ArrayDeque<>();

    public static HandedOver here() {
        long tick = IslandClock.gameTime();
        return tick < 0L ? NO_ISLAND : new HandedOver(tick, IslandMainCall.runningIsland());
    }

    public boolean fromIsland() {
        return tick >= 0L;
    }

    /** Whether vanilla did this work before a command block of {@code island} ran in {@code tick}. */
    public boolean precedes(long tick, IslandRegistry.PIsland island) {
        return this.tick < tick || this.island != null
                && (this.island == island || this.tick == tick && inEarlierLevel(island));
    }

    private boolean inEarlierLevel(IslandRegistry.PIsland island) {
        int own = levelOrder(this.island);
        return own >= 0 && own < levelOrder(island);
    }

    private static int levelOrder(IslandRegistry.PIsland island) {
        ServerLevel level = island == null ? null : island.domainLevel();
        return level == null ? -1 : CommandLevelOrder.order(level);
    }

    /** Main: runs {@code body} under this provenance. */
    void run(Runnable body) {
        HandedOver outer = running;
        running = this;
        try {
            body.run();
        } finally {
            running = outer;
        }
    }

    /** Main: registers {@code body} while waiting for a fence, so an island command running during the wait sees it. */
    static Waiting beforeFence(Runnable body) {
        if (running == null || !running.fromIsland()) return null;
        Waiting waiting = new Waiting(running, body);
        WAITING.addLast(waiting);
        return waiting;
    }

    /** Main, under a fence, before a command block runs: flushes waiting bodies that precede it. */
    static void runWaitingBefore(long tick, IslandRegistry.PIsland island) {
        if (WAITING.isEmpty()) return;
        for (Waiting waiting : List.copyOf(WAITING)) {
            if (waiting.from.precedes(tick, island)) waiting.runOnce();
        }
    }

    static final class Waiting {
        private final HandedOver from;
        private Runnable body;

        private Waiting(HandedOver from, Runnable body) {
            this.from = from;
            this.body = body;
        }

        void ends() {
            WAITING.remove(this);
        }

        void runOnce() {
            Runnable once = body;
            body = null;
            if (once != null) once.run();
        }
    }
}

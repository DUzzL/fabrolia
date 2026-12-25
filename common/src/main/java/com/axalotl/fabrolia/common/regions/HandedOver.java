package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Where work comes from that an island left to Main: the landing of a pearl, a statistic of a distant player, a
 * reward function. In vanilla it happened inside that island's tick.
 *
 * <p>A command block of tick {@code t} runs before the entities of {@code t}, so what the other islands left behind
 * in {@code t - 1} precedes it and what they leave in {@code t} follows it, unless their level ticks before its own.
 * What its own island left so far precedes it in any case: that island stands still until the command is done.
 *
 * @param tick   the game time of the island tick, -1 for work that no island tick left
 * @param island the island, or null
 */
public record HandedOver(long tick, IslandRegistry.PIsland island) {

    private static final HandedOver NO_ISLAND = new HandedOver(-1L, null);

    /** Main-confined: the work that Main runs now, or null. */
    private static HandedOver running;
    /** Main-confined: bodies of such work whose fence Main still waits for, the outermost first. */
    private static final ArrayDeque<Waiting> WAITING = new ArrayDeque<>();

    /** The island tick that runs on this thread. */
    public static HandedOver here() {
        long tick = IslandClock.gameTime();
        return tick < 0L ? NO_ISLAND : new HandedOver(tick, IslandMainCall.runningIsland());
    }

    public boolean fromIsland() {
        return tick >= 0L;
    }

    /** Whether vanilla did this work before a command block of {@code island} ran its command in {@code tick}. */
    public boolean precedes(long tick, IslandRegistry.PIsland island) {
        return this.tick < tick || this.island != null
                && (this.island == island || this.tick == tick && inEarlierLevel(island));
    }

    /** Vanilla ticks one level after the other: all of the Overworld's tick comes before the Nether's command blocks. */
    private boolean inEarlierLevel(IslandRegistry.PIsland island) {
        int own = levelOrder(this.island);
        return own >= 0 && own < levelOrder(island);
    }

    private static int levelOrder(IslandRegistry.PIsland island) {
        ServerLevel level = island == null ? null : island.domainLevel();
        return level == null ? -1 : CommandLevelOrder.order(level);
    }

    /** Main: runs {@code body}, which is this work. */
    void run(Runnable body) {
        HandedOver outer = running;
        running = this;
        try {
            body.run();
        } finally {
            running = outer;
        }
    }

    /**
     * Main is about to wait for a fence before it runs {@code body}. In that wait it also runs the command blocks of
     * the islands, and one of them can come after this work.
     *
     * @return null when Main does not run the work of an island
     */
    static Waiting beforeFence(Runnable body) {
        if (running == null || !running.fromIsland()) return null;
        Waiting waiting = new Waiting(running, body);
        WAITING.addLast(waiting);
        return waiting;
    }

    /** Main, under a fence, before a command block's command: makes the changes that wait for a fence of their own. */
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

        /** The wait is over, with or without the fence. */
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

package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.FailStops;

/**
 * Physical-Main scope around routed advancement work. Acquires the global command fence lazily
 * before the first routed item that needs it and keeps it through rewards/cascades until {@link #end}.
 * Tracks the owner thread so unrelated mod threads cannot borrow the fence or sticky receipt.
 */
public final class AdvancementBatchScope {

    private static volatile Thread owner;
    private static boolean stickyHeld;
    /**
     * Separate from {@code owner} so chunk callbacks re-entering during fence acquisition cannot borrow reward-body
     * capability.
     */
    private static int rewardBodyDepth;

    // Preallocated so detecting a leaked reward body cannot OOME before releasing the sticky fence.
    private static final IllegalStateException LEAKED_REWARD_BODY =
            new IllegalStateException("advancement batch ended with an active reward body");

    private AdvancementBatchScope() {}

    public static boolean active() {
        return owner == Thread.currentThread();
    }

    /** Post-shutdown check (tests global state rather than current-thread ownership). */
    static boolean shutdownClean() {
        return owner == null && !stickyHeld && rewardBodyDepth == 0;
    }

    /** True only inside a serial award/replay body (monitors released, safe to take unbounded fence). */
    public static boolean rewardFunctionActive() {
        return owner == Thread.currentThread() && rewardBodyDepth > 0;
    }

    public static void begin() {
        var server = RegionScheduler.getServer();
        if (server != null && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("advancement batch entered off physical Main");
        }
        Thread current = Thread.currentThread();
        if (owner != null) {
            throw new IllegalStateException("advancement batch scope already active");
        }
        stickyHeld = false;
        rewardBodyDepth = 0;
        owner = current;
    }

    static void ensureEvaluationFence() {
        if (!IslandCommands.requiresMainFence()) return;
        if (owner != Thread.currentThread()) {
            throw new IllegalStateException("advancement evaluation entered outside its exact Main batch");
        }
        if (IslandCommands.fenceWindowHeld()) return;
        boolean took = IslandCommands.quiesceAllExcept(null);
        if (took) {
            stickyHeld = true;
        } else if (IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()) {
            IslandCommands.publishAndPropagate(
                    new IllegalStateException("advancement batch could not establish its exact Main fence"));
        }
    }

    /** Shares the tick-head sticky fence for partitioned function remainders; {@link #end} releases. */
    public static void ensureFunctionRemainderFence() {
        ensureEvaluationFence();
    }

    static void enterRewardBody() {
        if (owner != Thread.currentThread()) {
            throw new IllegalStateException("advancement reward body entered outside its exact batch owner");
        }
        if (rewardBodyDepth == Integer.MAX_VALUE) {
            throw new IllegalStateException("advancement reward body depth overflow");
        }
        rewardBodyDepth++;
    }

    static void exitRewardBody() {
        if (owner != Thread.currentThread()) {
            throw new IllegalStateException("advancement reward body ended outside its exact batch owner");
        }
        if (rewardBodyDepth <= 0) {
            throw new IllegalStateException("advancement reward body scope is not active");
        }
        rewardBodyDepth--;
    }

    /** Marks that the function fence took the window inside this batch; {@link #end} releases it. */
    public static void noteStickyFence() {
        if (!rewardFunctionActive()) {
            throw new IllegalStateException("advancement batch sticky fence armed outside an exact reward body");
        }
        if (stickyHeld) {
            throw new IllegalStateException("advancement batch sticky fence already armed");
        }
        stickyHeld = true;
    }

    public static void end() {
        if (owner != Thread.currentThread()) {
            throw new IllegalStateException("advancement batch ended by a non-owner");
        }
        Throwable failure = rewardBodyDepth == 0 ? null : LEAKED_REWARD_BODY;
        boolean release = stickyHeld;
        stickyHeld = false;
        rewardBodyDepth = 0;
        owner = null;
        if (release) {
            failure = IslandCommands.releaseAllExcept(failure);
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }
}

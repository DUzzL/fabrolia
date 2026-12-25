package com.axalotl.fabrolia.common.regions;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;

import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks {@link EmbeddedChannel} connections (e.g. fake players) whose event loops never run queued
 * tasks on their own, so physical-Main fixed points can drain their tracked pool tasks.
 */
public final class PassiveConnectionLoops {
    private static final Set<EmbeddedChannel> NOTED = ConcurrentHashMap.newKeySet();

    private PassiveConnectionLoops() {
    }

    /** Called after {@code channel}'s loop accepted a task so the next Main fixed point drains it. */
    public static void noteQueued(Channel channel) {
        if (channel instanceof EmbeddedChannel embedded) NOTED.add(embedded);
    }

    /** Main fixed-point only (no pool step live): runs all noted embedded loops' pending tasks. */
    // EmbeddedEventLoop's task queue is not thread-safe.
    static void runQueued() {
        if (NOTED.isEmpty()) return;
        Iterator<EmbeddedChannel> noted = NOTED.iterator();
        while (noted.hasNext()) {
            EmbeddedChannel channel = noted.next();
            noted.remove();
            try {
                channel.runPendingTasks();
            } catch (Throwable failure) {
                // Re-note so fail-stop sweeps still reach any remaining tasks on this channel.
                NOTED.add(channel);
                throw failure;
            }
        }
    }

    static boolean isEmpty() {
        return NOTED.isEmpty();
    }
}

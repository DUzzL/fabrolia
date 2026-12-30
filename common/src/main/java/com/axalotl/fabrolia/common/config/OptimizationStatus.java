package com.axalotl.fabrolia.common.config;

import java.time.Duration;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** One row. Changes are immediately visible; console notices coalesce during the cooldown. */
public final class OptimizationStatus {
    public enum State { ON, OFF, SUSPENDED }

    public record View(State state, String reason, boolean restart) {}

    private static final long COOLDOWN = Duration.ofMinutes(1).toNanos();
    private final LongSupplier clock;
    private final BiConsumer<Long, Runnable> schedule;
    private final Consumer<View> notice;
    private volatile View view;
    private View announced;
    private long lastNotice;
    private boolean scheduled;

    OptimizationStatus(LongSupplier clock, BiConsumer<Long, Runnable> schedule, Consumer<View> notice) {
        this.clock = clock;
        this.schedule = schedule;
        this.notice = notice;
    }

    View view() {
        return view;
    }

    void update(boolean configured, String reason, boolean restart) {
        State state = !configured ? State.OFF : reason == null ? State.ON : State.SUSPENDED;
        update(state, configured || restart ? reason : null, restart);
    }

    void offForMode(String reason) {
        update(State.OFF, reason, false);
    }

    private synchronized void update(State state, String reason, boolean restart) {
        View previous = view;
        if (previous != null && previous.state == state && previous.restart == restart
                && Objects.equals(previous.reason, reason)) return;
        view = new View(state, reason, restart);
        publish();
    }

    private synchronized void delayedNotice() {
        scheduled = false;
        publish();
    }

    private void publish() {
        if (view.equals(announced)) return;
        boolean recovering = announced != null && announced.state == State.SUSPENDED;
        if (view.state == State.OFF || view.state == State.ON && !recovering) return;
        long now = clock.getAsLong();
        long remaining = COOLDOWN - (now - lastNotice);
        if (announced != null && remaining > 0) {
            if (!scheduled) {
                scheduled = true;
                schedule.accept(remaining, this::delayedNotice);
            }
            return;
        }
        announced = view;
        lastNotice = now;
        notice.accept(view);
    }
}

package com.axalotl.fabrolia.common.utils;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import java.util.concurrent.CompletableFuture;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

/**
 * Per-chunk completion handshake and reader pin for {@code SectionStorage.unpackChunk}.
 * Under concurrency, a loser of {@code loadedChunks.add} would return before the winner's
 * disk join and fan-out populate {@code storage}; here losers join the winner's future outside
 * {@code loadLock}. All maps are guarded by the storage's {@code loadLock}, composing with
 * vanilla {@code pendingLoads}/{@code loadedChunks} and C2ME's {@code c2me$unloadPoi}.
 */
public final class PoiChunkLoadFence {

    /** Guarded by the storage {@code loadLock}; never accessed without it. */
    private final Long2ObjectOpenHashMap<LoadAttempt> inFlight = new Long2ObjectOpenHashMap<>();
    private final Long2IntOpenHashMap readers = new Long2IntOpenHashMap();
    private final Long2ObjectOpenHashMap<Runnable> deferredUnloads = new Long2ObjectOpenHashMap<>();

    /**
     * Pins a column until its result is acquired without holding locks across the body or disk join.
     * Also joins any in-flight unpack so callers never observe a half-published column.
     */
    public <T> T acquire(Object loadLock, long chunkKey, Supplier<T> body) {
        LoadAttempt loading;
        synchronized (loadLock) {
            readers.addTo(chunkKey, 1);
            loading = inFlight.get(chunkKey);
        }
        try {
            if (loading != null) awaitCompletion(loading);
            return body.get();
        } finally {
            synchronized (loadLock) {
                int remaining = readers.get(chunkKey) - 1;
                if (remaining == 0) readers.remove(chunkKey);
                else readers.put(chunkKey, remaining);
            }
        }
    }

    /** Main-only. Keep the request: C2ME's downgrade does not retry this call. */
    public void unload(Object loadLock, long chunkKey, LongPredicate pending, Runnable body) {
        synchronized (loadLock) {
            deferredUnloads.remove(chunkKey);
            if (blocksUnload(chunkKey, pending)) {
                deferredUnloads.put(chunkKey, body);
            } else {
                body.run();
            }
        }
    }

    /** A newer C2ME disk residency supersedes the old residency's deferred unload. */
    public void cancelUnload(Object loadLock, long chunkKey) {
        synchronized (loadLock) {
            deferredUnloads.remove(chunkKey);
        }
    }

    /** Storage close terminalizes requests without touching closed storage. */
    public void discardUnloads(Object loadLock) {
        synchronized (loadLock) {
            deferredUnloads.clear();
        }
    }

    /** Main-only, after pending loads have been unpacked by the normal tick. */
    public void drainUnloads(Object loadLock, LongPredicate pending) {
        synchronized (loadLock) {
            var entries = deferredUnloads.long2ObjectEntrySet().iterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                try {
                    if (blocksUnload(entry.getLongKey(), pending)) continue;
                } catch (Throwable failure) {
                    entries.remove();
                    rethrow(failure);
                }
                Runnable body = entry.getValue();
                entries.remove();
                body.run();
            }
        }
    }

    private boolean blocksUnload(long chunkKey, LongPredicate pending) {
        LoadAttempt loading = inFlight.get(chunkKey);
        if (loading != null) rethrow(loading.failure);
        return readers.containsKey(chunkKey)
                || (loading != null && !loading.completion.isDone())
                || pending.test(chunkKey);
    }

    private static void awaitCompletion(LoadAttempt attempt) {
        try {
            attempt.completion.join();
        } catch (Throwable completionSignal) {
            rethrow(attempt.failure);
        }
    }

    private static final class LoadAttempt {
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private volatile Throwable failure;
    }

    /** Caller must hold {@code loadLock}. */
    public boolean isInFlight(long chunkKey) {
        return this.inFlight.containsKey(chunkKey);
    }

    /**
     * Runs {@code original} exclusively for {@code chunkKey} while losers join its completion
     * future outside {@code loadLock}. A failed attempt remains poisoned so later callers rethrow
     * instead of retrying or overwriting disk data with an empty column.
     */
    public boolean runExclusively(Object loadLock, long chunkKey, LongPredicate alreadyLoaded, Runnable original) {
        LoadAttempt waitFor;
        LoadAttempt mine = null;
        synchronized (loadLock) {
            waitFor = this.inFlight.get(chunkKey);
            if (waitFor == null) {
                if (alreadyLoaded.test(chunkKey)) {
                    return false;
                }
                mine = new LoadAttempt();
                this.inFlight.put(chunkKey, mine);
            }
        }
        if (waitFor != null) {
            // Untimed join: winner always completes, and a timeout would reopen the ISE window.
            awaitCompletion(waitFor);
            return false;
        }
        try {
            original.run();
        } catch (Throwable thrown) {
            mine.failure = thrown;
            mine.completion.completeExceptionally(thrown);
            throw thrown;
        }
        synchronized (loadLock) {
            this.inFlight.remove(chunkKey);
        }
        mine.completion.complete(null);
        return true;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void rethrow(Throwable failure) throws T {
        if (failure != null) throw (T) failure;
    }
}

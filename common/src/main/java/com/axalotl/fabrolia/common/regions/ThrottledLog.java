package com.axalotl.fabrolia.common.regions;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;

/** Per-site log throttle: changed signatures print immediately; repeats wait 10 s and report suppressed counts. */
public final class ThrottledLog {

    private static final long COOLDOWN_NANOS = 10_000_000_000L;

    private static final class Site {
        volatile String lastSig;
        final AtomicLong lastPrint = new AtomicLong();
        final LongAdder suppressed = new LongAdder();
    }

    private static final ConcurrentHashMap<String, Site> SITES = new ConcurrentHashMap<>();

    private ThrottledLog() {}

    public static void warn(Logger log, String siteKey, String sig, String fmt, Object... args) {
        Site site = SITES.computeIfAbsent(siteKey, k -> new Site());
        long now = System.nanoTime();
        boolean changed = !sig.equals(site.lastSig);
        long last = site.lastPrint.get();
        boolean cooled = now - last > COOLDOWN_NANOS;
        if (changed || cooled) {
            if ((changed || site.lastPrint.compareAndSet(last, now))) {
                if (changed) {
                    site.lastSig = sig;
                    site.lastPrint.set(now);
                }
                long sup = site.suppressed.sumThenReset();
                log.warn(fmt + (sup > 0 ? " (" + sup + " similar suppressed in the last 10s)" : ""), args);
                return;
            }
        }
        site.suppressed.increment();
    }
}

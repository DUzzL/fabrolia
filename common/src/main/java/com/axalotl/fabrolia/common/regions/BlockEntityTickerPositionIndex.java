package com.axalotl.fabrolia.common.regions;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Registration-time position fallback for rebindable block-entity tickers.
 * Lithium replaces sleeping block entities with a shared no-op ticker returning {@code null} from
 * {@code getPos()}; keeping the position seen at registration lets cold rebuilds (including after
 * runtime {@code regions on}) route them to their owning cell. Weak keys bound dormant retention,
 * and synchronization covers C2ME registration racing a main-thread rebuild.
 */
final class BlockEntityTickerPositionIndex<K, P> {

    private final Map<K, P> registrationPositions =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Remember only complete registration observations. */
    void remember(K ticker, P position) {
        if (ticker != null && position != null) {
            registrationPositions.put(ticker, position);
        }
    }

    /** A live position is authoritative; registration is only a null fallback. */
    P resolve(K ticker, P livePosition) {
        return livePosition != null ? livePosition : registrationPositions.get(ticker);
    }
}

package com.axalotl.fabrolia.common.regions;

/**
 * Duck on {@code ServerGamePacketListenerImpl}: the listener's chunk-delivery
 * retirement tombstone.
 *
 * <p>{@link ChunkDelivery} creates a listener's session only on physical Main,
 * in {@code beginTrackingLevel} or on a first mark that precedes the membership,
 * and removes it when the listener
 * leaves the world (disconnect, reconfiguration, server stop). The tombstone is
 * set before that removal and never cleared, so a late callback can tell "this
 * listener's session already retired" (ignore) from "this listener never began
 * one" (a broken invariant, fail loud). A listener object is never reused for a
 * second session: reconfiguration re-entry builds a new listener.</p>
 */
public interface FabroliaDeliveryListener {
    /** Called by ChunkDelivery before the session is removed. Idempotent. */
    void fabrolia$markDeliveryRetired();

    boolean fabrolia$deliveryRetired();
}

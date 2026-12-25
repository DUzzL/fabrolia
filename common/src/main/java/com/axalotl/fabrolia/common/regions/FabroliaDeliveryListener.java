package com.axalotl.fabrolia.common.regions;

/**
 * Duck on {@code ServerGamePacketListenerImpl} holding the chunk-delivery retirement tombstone.
 *
 * <p>{@link ChunkDelivery} sets the tombstone permanently on physical Main before removing a
 * listener's session so late callbacks distinguish retired sessions (ignore) from uninitialized ones
 * (fail-stop). Listeners are never reused across reconfiguration.
 */
public interface FabroliaDeliveryListener {
    /** Called by ChunkDelivery before the session is removed. Idempotent. */
    void fabrolia$markDeliveryRetired();

    boolean fabrolia$deliveryRetired();
}

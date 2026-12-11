package com.axalotl.fabrolia.common.regions;

/** Transient order metadata, absent on ticks loaded from disk. */
public interface ScheduledOrderAccess {
    TickOrderKey.Tag fabrolia$scheduledOrderTag();

    void fabrolia$setScheduledOrder(TickOrderKey.Tag tag);
}

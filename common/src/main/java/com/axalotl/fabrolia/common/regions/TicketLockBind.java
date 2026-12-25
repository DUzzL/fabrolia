package com.axalotl.fabrolia.common.regions;

/** Implemented by {@code TicketStorageSyncMixin} to bind {@code TicketStorage} to its {@code ChunkMap} monitor. */
public interface TicketLockBind {
    void fabrolia$setTicketLock(Object lock);
}

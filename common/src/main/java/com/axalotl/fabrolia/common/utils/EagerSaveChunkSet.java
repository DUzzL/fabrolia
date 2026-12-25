package com.axalotl.fabrolia.common.utils;

import it.unimi.dsi.fastutil.longs.AbstractLongSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Concurrent {@code ChunkMap#chunksToEagerlySave} set in first-add order (like vanilla's
 * {@code LongLinkedOpenHashSet}). Island workers add while Main iterates and removes without
 * holding the monitor across chunk saves. Removing a chunk re-dirtied after yield re-queues
 * it at the tail, matching vanilla's remove + markUnsaved order.
 */
public final class EagerSaveChunkSet extends AbstractLongSet {

    private static final class Node {
        final long pos;
        /** Latest add stamp; written under the set monitor. */
        long stamp;

        Node(long pos, long stamp) {
            this.pos = pos;
            this.stamp = stamp;
        }
    }

    /** Position to its one live node; guarded by this. */
    private final Long2ObjectOpenHashMap<Node> live = new Long2ObjectOpenHashMap<>();
    /** Live nodes in first-add order, plus dead ones not yet unlinked by an iterator. */
    private final ConcurrentLinkedQueue<Node> order = new ConcurrentLinkedQueue<>();
    private long clock;

    @Override
    public synchronized boolean add(long pos) {
        Node node = this.live.get(pos);
        if (node != null) {
            node.stamp = ++this.clock;
            return false;
        }
        node = new Node(pos, ++this.clock);
        this.live.put(pos, node);
        this.order.offer(node);
        return true;
    }

    @Override
    public synchronized boolean contains(long pos) {
        return this.live.containsKey(pos);
    }

    /** Leaves the node queued as dead; the next iterator passing it unlinks it. */
    @Override
    public synchronized boolean remove(long pos) {
        return this.live.remove(pos) != null;
    }

    @Override
    public synchronized int size() {
        return this.live.size();
    }

    @Override
    public synchronized void clear() {
        this.live.clear();
        this.order.clear();
    }

    @Override
    public LongIterator iterator() {
        return new LongIterator() {
            private final Iterator<Node> nodes = EagerSaveChunkSet.this.order.iterator();
            private Node next;
            private long nextStamp;
            private Node last;
            private long lastStamp;
            /** The queue iterator's last returned node is {@link #last}. */
            private boolean queueOnLast;

            @Override
            public boolean hasNext() {
                while (this.next == null && this.nodes.hasNext()) {
                    this.queueOnLast = false;
                    Node candidate = this.nodes.next();
                    synchronized (EagerSaveChunkSet.this) {
                        if (EagerSaveChunkSet.this.live.get(candidate.pos) == candidate) {
                            this.next = candidate;
                            this.nextStamp = candidate.stamp;
                            continue;
                        }
                    }
                    this.nodes.remove();   // dead: removed directly or by another iterator
                }
                return this.next != null;
            }

            @Override
            public long nextLong() {
                if (!hasNext()) throw new NoSuchElementException();
                this.last = this.next;
                this.lastStamp = this.nextStamp;
                this.next = null;
                this.queueOnLast = true;
                return this.last.pos;
            }

            @Override
            public void remove() {
                Node node = this.last;
                if (node == null) throw new IllegalStateException();
                this.last = null;
                synchronized (EagerSaveChunkSet.this) {
                    Long2ObjectOpenHashMap<Node> map = EagerSaveChunkSet.this.live;
                    if (map.get(node.pos) == node) {
                        if (node.stamp == this.lastStamp) {
                            map.remove(node.pos);
                        } else {
                            Node fresh = new Node(node.pos, node.stamp);
                            map.put(node.pos, fresh);
                            EagerSaveChunkSet.this.order.offer(fresh);
                        }
                    }
                }
                // A lookahead hasNext() may have moved the queue iterator past this
                // node; the dead node is then unlinked by a later pass.
                if (this.queueOnLast) this.nodes.remove();
                this.queueOnLast = false;
            }
        };
    }
}

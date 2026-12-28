package com.axalotl.fabrolia.common.compat;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedAttachmentsTest {
    /** Equal, but not the same: attachment types are told apart by identity. */
    private record Type(String name) {
    }

    private interface Body {
        void run(int thread) throws Exception;
    }

    private static void together(int threads, Body body) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> started = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            int me = i;
            started.add(Thread.ofPlatform().daemon().start(() -> {
                try {
                    body.run(me);
                } catch (Throwable thrown) {
                    failure.compareAndSet(null, thrown);
                }
            }));
        }
        for (Thread thread : started) {
            thread.join(60_000);
            assertFalse(thread.isAlive(), "a map that never answers");
        }
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /** An IdentityHashMap in its place loses the entry, throws, or never returns. */
    @Test
    void anEntryIsThereWhileOtherIslandsAddAndRemoveTheirs() throws Exception {
        SharedAttachments<Type, Integer> map = new SharedAttachments<>();
        Type always = new Type("always");
        map.put(always, 1);
        together(4, thread -> {
            Type[] own = new Type[8];
            for (int i = 0; i < own.length; i++) own[i] = new Type("own");
            for (int i = 0; i < 20_000; i++) {
                Type type = own[i % own.length];
                assertNull(map.put(type, i));
                assertEquals(i, map.get(type));
                assertEquals(1, map.get(always));
                int seen = 0;
                for (Map.Entry<Type, Integer> entry : map.entrySet()) if (entry.getKey() == always) seen++;
                assertEquals(1, seen);
                assertEquals(i, map.remove(type));
                assertFalse(map.containsKey(type));
            }
        });
        assertEquals(Map.of(always, 1), Map.copyOf(map));
    }

    @Test
    void theFirstValueOfAnAttachmentIsOneForAllIslands() throws Exception {
        SharedAttachments<Type, Object> map = new SharedAttachments<>();
        CyclicBarrier start = new CyclicBarrier(3);
        Object[][] got = new Object[3][5_000];
        Type[] types = new Type[5_000];
        for (int i = 0; i < types.length; i++) types[i] = new Type("t");
        AtomicInteger stored = new AtomicInteger();
        together(3, thread -> {
            for (int i = 0; i < types.length; i++) {
                if (i % 100 == 0) start.await();
                Object mine = new Object();
                Object others = map.claimFirst(types[i], mine);
                if (others == null) {
                    stored.incrementAndGet();
                    assertNull(map.put(types[i], mine));
                    map.firstStored(types[i]);
                }
                got[thread][i] = others == null ? mine : others;
            }
        });
        assertEquals(types.length, stored.get());
        for (int i = 0; i < types.length; i++) {
            assertSame(map.get(types[i]), got[0][i]);
            assertSame(got[0][i], got[1][i]);
            assertSame(got[0][i], got[2][i]);
        }
    }

    @Test
    void finishingAListenerDoesNotReleaseTheNextIslandsReservation() throws Exception {
        var map = new SharedAttachments<Type, Object>();
        var type = new Type("score");
        Object value = new Object();
        assertNull(map.claimFirst(type, value));
        map.put(type, value);
        // A listener removes the first value. Another island reserves the very same default.
        map.remove(type);
        var reserved = new CompletableFuture<Object>();
        var publish = new CompletableFuture<Void>();
        var other = CompletableFuture.runAsync(() -> {
            reserved.complete(map.claimFirst(type, value));
            publish.orTimeout(5, TimeUnit.SECONDS).join();
            map.put(type, value);
            map.firstStored(type);
        });
        try {
            assertNull(reserved.get(5, TimeUnit.SECONDS), "the removed value is no longer reserved");
            map.firstStored(type);
            assertSame(value, map.claimFirst(type, new Object()), "a later reservation still belongs to its maker");
        } finally {
            publish.complete(null);
            other.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void itBehavesLikeTheMapItReplaces() {
        SharedAttachments<Type, String> map = new SharedAttachments<>();
        IdentityHashMap<Type, String> plain = new IdentityHashMap<>();
        Type a = new Type("same");
        Type b = new Type("same");
        for (Map<Type, String> each : List.of(map, plain)) {
            assertNull(each.put(a, "a"));
            assertNull(each.putIfAbsent(b, "b"));
            assertEquals("b", each.computeIfAbsent(b, type -> "c"));
            assertEquals("a", each.put(a, "x"));
            each.replaceAll((type, value) -> value + "!");
            assertEquals("b!", each.remove(b));
            assertNull(each.get(b));
            assertEquals(1, each.size());
        }
        assertEquals(Map.copyOf(plain), Map.copyOf(map));
        IdentityHashMap<?, ?> copy = (IdentityHashMap<?, ?>) map.clone();
        assertEquals(map, copy);
        assertEquals(map.hashCode(), copy.hashCode());

        Map<Type, String> before = map.snapshot();
        map.load(new IdentityHashMap<>(Map.of(b, "loaded")));
        assertEquals("loaded", map.get(b));
        assertNull(map.get(a));
        assertEquals("x!", before.get(a), "a walk that began keeps its state");
        assertThrows(UnsupportedOperationException.class, () -> before.remove(a));
        map.clear();
        assertTrue(map.isEmpty());
    }

    @Test
    void bothLoadersKeepLevelAndServerAttachmentsInIt() throws IOException {
        String fabric = TestSources.repoSource("fabric/src/main/java/com/axalotl/fabrolia/fabric/mixin/attachment/"
                + "SharedAttachmentTargetsMixin.java");
        assertTrue(fabric.contains("@Mixin(value = {Level.class, GlobalAttachmentsImpl.class}, priority = 1500)"));
        for (String method : List.of("setAttached", "acknowledgeSyncedEntry", "onAttachedSet", "fabric_readAttachmentsFromNbt")) {
            assertTrue(fabric.contains("@ModifyExpressionValue(method = \"" + method + "\""), method);
        }
        assertTrue(TestSources.repoSource("fabric/src/main/resources/fabrolia.fabric.mixins.json")
                .contains("\"attachment.SharedAttachmentTargetsMixin\""));

        String neoForge = TestSources.repoSource("neoforge/src/main/java/com/axalotl/fabrolia/neoforge/mixin/attachment/"
                + "AttachmentHolderMixin.java");
        assertTrue(neoForge.contains("instanceof ServerLevel || (Object) this instanceof SessionData"));
        assertTrue(neoForge.contains("this.attachments = new SharedAttachments<>();"));
        String config = TestSources.repoSource("neoforge/src/main/resources/fabrolia.neoforge.mixins.json");
        assertTrue(config.contains("\"attachment.AttachmentHolderMixin\""));
        assertTrue(config.contains("\"attachment.AttachmentSyncMixin\""));
    }

    /** Main waits for islands while it holds the lock of the connection list: an island must never ask for it. */
    @Test
    void anIslandThatChangesAServerAttachmentLeavesTheConnectionListAlone() throws IOException {
        String mixin = TestSources.repoSource("fabric/src/main/java/com/axalotl/fabrolia/fabric/mixin/attachment/"
                + "GlobalAttachmentsImplMixin.java");
        assertTrue(mixin.contains("@WrapOperation(method = \"fabric_syncChange\""));
        assertTrue(mixin.contains("ServerConnectionListener;getConnections()Ljava/util/List;"));
        assertTrue(mixin.contains("if (!(Thread.currentThread() instanceof RegionWorkerThread)) return original.call(listener);"));
        assertTrue(mixin.contains("this.server.getPlayerList().getPlayers()"));
        assertTrue(TestSources.repoSource("fabric/src/main/resources/fabrolia.fabric.mixins.json")
                .contains("\"attachment.GlobalAttachmentsImplMixin\""));
    }
}

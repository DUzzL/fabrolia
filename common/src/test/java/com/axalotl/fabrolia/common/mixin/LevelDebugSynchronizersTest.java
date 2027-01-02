package com.axalotl.fabrolia.common.mixin;

import com.axalotl.fabrolia.common.mixin.world.LevelDebugSynchronizersMixin;
import com.axalotl.fabrolia.common.regions.AsyncIslandPacketPolicy;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ServerboundDebugSubscriptionRequestPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.debug.DebugSubscription;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.util.debug.ServerDebugSubscribers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When vanilla's debug renderers read the world, and so need the islands at rest. */
class LevelDebugSynchronizersTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void onlyARendererOfThisLevelAndTheFirstAndLastSubscriptionNeedTheIslandsAtRest() throws Exception {
        World w = new World();
        assertFalse(w.debug.fabrolia$readsWorldNext(w.subscribers), "nobody looks");
        assertFalse(w.debug.fabrolia$awake());

        w.subscribe(DebugSubscriptions.DEDICATED_SERVER_TICK_TIME);
        assertTrue(w.debug.fabrolia$readsWorldNext(w.subscribers), "every loaded chunk and mob is registered");
        w.sleeping(false);
        assertTrue(w.debug.fabrolia$awake());
        assertFalse(w.debug.fabrolia$readsWorldNext(w.subscribers), "the tick chart has no source in the world");

        w.subscribe(DebugSubscriptions.BRAINS);
        assertTrue(w.debug.fabrolia$readsWorldNext(w.subscribers), "live brains");
        w.playerLeavesLevel();
        assertFalse(w.debug.fabrolia$readsWorldNext(w.subscribers), "the operator looks at another level");

        w.subscribe();
        assertTrue(w.debug.fabrolia$readsWorldNext(w.subscribers), "everything is forgotten");
        w.sleeping(true);
        assertFalse(w.debug.fabrolia$readsWorldNext(w.subscribers));
    }

    @Test
    void debugSubscriptionRequestsStayOnMainToPreventTickToctou() throws Exception {
        World w = new World();
        // Another operator keeps LevelDebugSynchronizers awake with a non-world subscription.
        w.subscribe(DebugSubscriptions.DEDICATED_SERVER_TICK_TIME);
        w.sleeping(false);
        assertFalse(w.debug.fabrolia$readsWorldNext(w.subscribers),
                "awake level with no world-reading subscriber runs LevelDebugSynchronizers.tick unfenced");

        // Adding a world-reading subscription flips readsWorldNext to true; updating it from an island
        // worker between fabrolia$readsWorldNext and LevelDebugSynchronizers.tick bypasses the fence.
        w.player.wanted = Set.of(DebugSubscriptions.BRAINS);
        assertTrue(w.debug.fabrolia$readsWorldNext(w.subscribers));
        assertSame(AsyncIslandPacketPolicy.Lane.MAIN_FIFO,
                AsyncIslandPacketPolicy.classifyType(ServerboundDebugSubscriptionRequestPacket.class),
                "ServerboundDebugSubscriptionRequestPacket must run on MAIN_FIFO so workers cannot race Main's check");
    }

    @Test
    void theLevelTickAsksBeforeItPolls() throws Exception {
        String hook = TestSources.section(TestSources.fabroliaSource("common/mixin/world/ServerLevelMixin.java"),
                "private void fabrolia$admitLevelDebugSynchronizersTick(", "/** Whole-level W-vs-entry cut");
        int asks = hook.indexOf("fabrolia$readsWorldNext(subscribers)");
        int fenced = hook.indexOf("runFencedMainMutation(");
        int plain = hook.indexOf("runSuccessBodyIfHealthy(");
        assertTrue(asks >= 0 && asks < fenced && fenced < plain, hook);
    }

    private static final class World {
        final Synchronizers debug = new Synchronizers();
        final ServerDebugSubscribers subscribers = new ServerDebugSubscribers(null);
        final Player player = TestUnsafe.allocate(Player.class);
        final Level level = TestUnsafe.allocate(Level.class);

        World() throws Exception {
            player.wanted = Set.of();
            level.here = List.of(player);
            Map<DebugSubscription<?>, Object> sources = new HashMap<>();
            for (DebugSubscription<?> subscription : List.of(DebugSubscriptions.BRAINS, DebugSubscriptions.POIS)) {
                sources.put(subscription, new Object());
            }
            field("level", level);
            field("sourceSynchronizers", sources);
            sleeping(true);
        }

        void field(String name, Object value) throws Exception {
            TestUnsafe.field(LevelDebugSynchronizers.class, name);
            TestUnsafe.set(LevelDebugSynchronizersMixin.class, debug, name, value);
        }

        void sleeping(boolean value) throws Exception {
            field("sleeping", value);
        }

        void subscribe(DebugSubscription<?>... wanted) throws Exception {
            player.wanted = Set.of(wanted);
            Map<DebugSubscription<?>, List<ServerPlayer>> enabled = new HashMap<>();
            for (DebugSubscription<?> subscription : wanted) enabled.put(subscription, List.of(player));
            TestUnsafe.set(ServerDebugSubscribers.class, subscribers, "enabledSubscriptions", enabled);
        }

        void playerLeavesLevel() {
            level.here = List.of();
        }
    }

    private static final class Synchronizers extends LevelDebugSynchronizersMixin {
    }

    private static final class Player extends ServerPlayer {
        Set<DebugSubscription<?>> wanted;

        private Player() {
            super(null, null, null, null);
        }

        @Override
        public Set<DebugSubscription<?>> debugSubscriptions() {
            return wanted;
        }
    }

    private static final class Level extends ServerLevel {
        List<ServerPlayer> here;

        private Level() {
            super(null, null, null, null, null, null, null, false);
        }

        @Override
        public List<ServerPlayer> players() {
            return here;
        }
    }
}

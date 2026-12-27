package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.regions.FunctionPartition;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.IslandUnits;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.network.chat.Component;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link AdvancementBuffer#applyHere}: Main applies a reward while the tick that earned it waits. */
@Isolated
@Timeout(20)
final class RewardAtOnceTest {

    private static final class Chat extends PlayerList {
        Thread main;
        List<String> events;

        private Chat() {
            super(null, null, null, null);
        }

        @Override
        public void broadcastSystemMessage(Component message, boolean overlay) {
            events.add(message.getString() + (Thread.currentThread() == main ? " on Main" : " elsewhere"));
        }
    }

    private final AdvancementHolder holder =
            AdvancementOwnerRoutingTest.advancement("five", AdvancementRewards.EMPTY, "a", "b", "c", "d", "never");
    private final List<String> events = new ArrayList<>();
    private PlayerAdvancements advancements;
    private Chat chat;

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void theTickGoesOnWithTheRewardAndWithAllThatCameBefore() throws Exception {
        prepare();
        IslandUnits.run(level -> {
            AdvancementBuffer.awardOnOwner(advancements, List.of(key("a")), false);
            note("the island's own: ");
            AdvancementBuffer.publish(new AdvancementBuffer.RoutedAward(advancements, key("b")));
            announce("for the chat");
            AdvancementBuffer.awardOnOwner(advancements, List.of(key("c")), true);
            note("every tick again: ");
            AdvancementBuffer.awardOnOwner(advancements, List.of(key("d")), false);
            note("an event: ");
        }, () -> { });
        assertEquals(List.of("the island's own: a", "every tick again: a", "for the chat on Main", "an event: abcd"),
                events);
        assertFalse(AdvancementBuffer.hasBacklog(advancements));
    }

    /** A reward can send away whom the line turns to next. An announcement moves nobody, and a tellraw can follow it. */
    @Test
    void aFunctionLineAnnouncesAtOnceAndOwesTheReward() throws Exception {
        prepare();
        IslandUnits.run(level -> {
            FunctionPartition pass = everything();
            IslandFunctionScope.run(pass, () -> {
                AdvancementBuffer.announceInPass(announcement("first"), pass);
                note("in the line: ");
                AdvancementBuffer.publish(new AdvancementBuffer.RoutedAward(advancements, key("a")));
                AdvancementBuffer.applyHere();
                AdvancementBuffer.announceInPass(announcement("behind it"), pass);
                note("still in the line: ");
            });
            AdvancementBuffer.applyHere();
            note("after the line: ");
        }, () -> { });
        assertEquals(List.of("first on Main", "in the line: ", "owed", "owed", "still in the line: ",
                "behind it on Main", "after the line: a"), events);
    }

    /** Main holds the claims of the islands at both ends, and its fence would wait for them without end. */
    @Test
    void aPortalCrossingLeavesTheRewardToTheTickHead() throws Exception {
        prepare();
        ThreadLocal<Object> active = TestUnsafe.getStatic(NetherPortalTransfers.class, "ACTIVE");
        Class<?> scope = Class.forName(NetherPortalTransfers.class.getName() + "$Scope");
        Object crossing = TestUnsafe.allocate(scope);
        TestUnsafe.set(scope, crossing, "transfer",
                TestUnsafe.allocate(Class.forName(NetherPortalTransfers.class.getName() + "$Transfer")));
        AdvancementBuffer.publish(new AdvancementBuffer.RoutedAward(advancements, key("a")));
        active.set(crossing);
        try {
            AdvancementBuffer.applyHere();
            note("in the crossing: ");
        } finally {
            active.remove();
        }
        assertTrue(AdvancementBuffer.beginTickHeadWindow(false));
        assertNull(AdvancementBuffer.endTickHeadWindow(null));
        note("after the tick head: ");
        assertEquals(List.of("in the crossing: ", "after the tick head: a"), events);
    }

    private void prepare() throws Exception {
        advancements = AdvancementOwnerRoutingTest.newAdvancements(AdvancementOwnerRoutingTest.newPlayer());
        chat = TestUnsafe.allocate(Chat.class);
        chat.main = Thread.currentThread();
        chat.events = events;
    }

    private void announce(String text) {
        AdvancementBuffer.publish(announcement(text));
    }

    private AdvancementBuffer.RoutedAnnouncement announcement(String text) {
        return new AdvancementBuffer.RoutedAnnouncement(chat, Component.literal(text), false);
    }

    private void note(String when) {
        StringBuilder done = new StringBuilder(when);
        for (String name : List.of("a", "b", "c", "d")) {
            if (advancements.getOrStartProgress(holder).getCriterion(name).isDone()) done.append(name);
        }
        events.add(done.toString());
    }

    private PlayerAdvancements.TriggerInstanceKey key(String criterion) {
        return new PlayerAdvancements.TriggerInstanceKey(holder, criterion);
    }

    private FunctionPartition everything() {
        return new FunctionPartition() {
            @Override public void oweRewards() { events.add("owed"); }
            @Override protected List<Entity> candidates() { return List.of(); }
            @Override public boolean owns(Entity e) { return true; }
            @Override public boolean ownsChunk(ServerLevel l, int x, int z) { return true; }
            @Override public String describe() { return "test pass"; }
        };
    }
}

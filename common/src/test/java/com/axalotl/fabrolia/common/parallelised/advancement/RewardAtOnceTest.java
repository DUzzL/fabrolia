package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.regions.FunctionPartition;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.IslandUnits;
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

    @Test
    void aFunctionPassLeavesItToMainsNextTickHead() throws Exception {
        prepare();
        IslandUnits.run(level -> {
            IslandFunctionScope.run(everything(), () -> {
                AdvancementBuffer.publish(new AdvancementBuffer.RoutedAward(advancements, key("a")));
                AdvancementBuffer.applyHere();
            });
            note("after the pass: ");
        }, () -> {
            AdvancementBuffer.beginTickHeadWindow(false);
            AdvancementBuffer.endTickHeadWindow(null);
            note("after the tick head: ");
        });
        assertEquals(List.of("after the pass: ", "after the tick head: a"), events);
    }

    private void prepare() throws Exception {
        advancements = AdvancementOwnerRoutingTest.newAdvancements(AdvancementOwnerRoutingTest.newPlayer());
        chat = TestUnsafe.allocate(Chat.class);
        chat.main = Thread.currentThread();
        chat.events = events;
    }

    private void announce(String text) {
        AdvancementBuffer.publish(new AdvancementBuffer.RoutedAnnouncement(chat, Component.literal(text), false));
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

    private static FunctionPartition everything() {
        return new FunctionPartition() {
            @Override protected List<Entity> candidates() { return List.of(); }
            @Override public boolean owns(Entity e) { return true; }
            @Override public boolean ownsChunk(ServerLevel l, int x, int z) { return true; }
            @Override public String describe() { return "test pass"; }
        };
    }
}

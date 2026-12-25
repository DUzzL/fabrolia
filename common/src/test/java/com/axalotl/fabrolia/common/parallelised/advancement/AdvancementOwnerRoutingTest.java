package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.HandedOver;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.MainFallbackStats;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementRequirements;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.advancements.AdvancementTree;
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.advancements.triggers.Criterion;
import net.minecraft.advancements.triggers.ImpossibleTrigger;
import net.minecraft.commands.CacheableFunction;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Owner-thread advancement contract with one live async level: awards/revokes return
 * vanilla's synchronous result on the owner; routing decisions of the C2 point; routed work survives removal; no fence without routed work.
 */
@Isolated
@Timeout(20)
final class AdvancementOwnerRoutingTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void ownerAwardAndRevokeReturnVanillaResultsSynchronously() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            AdvancementHolder holder = advancement("pair", AdvancementRewards.EMPTY, "a", "b");
            ServerPlayer player = fixture.player();
            PlayerAdvancements advancements = fixture.advancements(player);

            assertTrue(AdvancementOwnership.ownsPlayer(player),
                    "physical Main owns a player no island session can reach");
            assertTrue(award(advancements, player, holder, "a"), "first grant changes progress");
            assertTrue(advancements.getOrStartProgress(holder).getCriterion("a").isDone(),
                    "the grant is visible when award returns");
            assertFalse(award(advancements, player, holder, "a"), "a repeated grant is vanilla's false");
            assertTrue(revoke(advancements, player, holder, "a"));
            assertFalse(advancements.getOrStartProgress(holder).getCriterion("a").isDone());
            assertFalse(revoke(advancements, player, holder, "a"), "a repeated revoke is vanilla's false");
        }
    }

    @Test
    void noFenceAndNoScopeWorkWhenNothingIsRouted() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            assertTrue(IslandCommands.requiresMainFence());
            // Every taken all-island fence records one wait event; a borrowed or absent one does not.
            long fences = MainFallbackStats.FENCE_WAITS.events();

            assertTrue(AdvancementBuffer.beginTickHeadWindow(false));
            assertFalse(IslandCommands.fenceWindowHeld(), "an empty window holds no fence");
            assertNull(AdvancementBuffer.endTickHeadWindow(null));
            AdvancementBuffer.applyDeferred();
            AdvancementBuffer.drainBeforeRemoval(fixture.player());

            assertEquals(fences, MainFallbackStats.FENCE_WAITS.events(), "no advancement site quiesced");
            assertFalse(AdvancementBatchScope.active());
        }
    }

    @Test
    void routedWorkKeepsFifoOrderNeverFencesAtBatchEndAndIsAppliedBeforeRemoval() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            AdvancementHolder holder = advancement("pair", AdvancementRewards.EMPTY, "a", "b");
            ServerPlayer player = fixture.player();
            PlayerAdvancements advancements = fixture.advancements(player);
            List<String> effects = new ArrayList<>();
            RecordingPlayerList chat = fixture.playerList(effects, advancements, holder);

            AdvancementBuffer.publish(new AdvancementBuffer.RoutedAward(advancements,
                    new PlayerAdvancements.TriggerInstanceKey(holder, "a")));
            AdvancementBuffer.publish(new AdvancementBuffer.RoutedAnnouncement(chat,
                    Component.literal("made it"), false));
            assertTrue(AdvancementBuffer.hasBacklog(advancements));

            AdvancementBuffer.applyDeferred();
            assertEquals(2, fixture.routed.size(), "the level batch end never acquires the fence;"
                    + " the fence-free announcement stays behind the award");
            assertFalse(advancements.getOrStartProgress(holder).getCriterion("a").isDone());

            assertThrows(IllegalStateException.class, () -> AdvancementBuffer.drainBeforeRemoval(player),
                    "removal without quiescent ownership must not save around routed work");
            assertEquals(2, fixture.routed.size());

            long fences = MainFallbackStats.FENCE_WAITS.events();
            fixture.holdAllClaims();
            // The removal is reached from inside a running command (a kick).
            ThreadLocal<Object> commandContext = commandExecutionContext();
            Object enclosing = new Object();
            commandContext.set(enclosing);
            try {
                AdvancementBuffer.drainBeforeRemoval(player);
            } finally {
                assertTrue(commandContext.get() == enclosing, "the enclosing command context is restored");
                commandContext.remove();
            }
            assertTrue(advancements.getOrStartProgress(holder).getCriterion("a").isDone(),
                    "the routed award reached the PlayerAdvancements before its save");
            assertEquals(List.of("award-applied:made it"), effects, "FIFO order is kept");
            assertEquals(List.of(Boolean.TRUE), chat.topLevel,
                    "routed work runs as its own execution, not queued behind the enclosing command");
            assertTrue(fixture.routed.isEmpty());
            assertFalse(AdvancementBuffer.hasBacklog(advancements));
            assertEquals(fences, MainFallbackStats.FENCE_WAITS.events(), "the removal fence was borrowed");
            assertFalse(AdvancementBatchScope.active());
        }
    }

    /** The console revokes an advancement at the end of the tick in which an island granted it. */
    @Test
    void aFencedCommandComesAfterWhatTheIslandsLeftToMain() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            AdvancementHolder holder = advancement("pair", AdvancementRewards.EMPTY, "a", "b");
            ServerPlayer player = fixture.player();
            PlayerAdvancements advancements = fixture.advancements(player);
            AdvancementBuffer.publish(new AdvancementBuffer.RoutedAward(advancements,
                    new PlayerAdvancements.TriggerInstanceKey(holder, "a")));

            IslandCommands.settleHandedOver();
            assertEquals(1, fixture.routed.size(), "without the fence it stays where it is");

            fixture.holdAllClaims();
            long fences = MainFallbackStats.FENCE_WAITS.events();
            IslandCommands.settleHandedOver();
            assertTrue(fixture.routed.isEmpty());
            assertTrue(revoke(advancements, player, holder, "a"), "the command finds the advancement");
            assertFalse(advancements.getOrStartProgress(holder).getCriterion("a").isDone(), "and nothing grants it again");
            assertEquals(fences, MainFallbackStats.FENCE_WAITS.events());
            assertFalse(AdvancementBatchScope.active());
        }
    }

    /**
     * A command block of tick 6 runs before the entities of tick 6: the rewards of tick 5 come first, those that a
     * faster island already left in tick 6 stay behind it, and with them the later work of the same player.
     */
    @Test
    void aCommandBlockComesBetweenTheRewardsOfTwoTicks() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            AdvancementHolder holder = advancement("some", AdvancementRewards.EMPTY, "a", "b", "c", "never");
            ServerPlayer one = fixture.player();
            ServerPlayer two = fixture.player();
            PlayerAdvancements first = fixture.advancements(one);
            PlayerAdvancements second = fixture.advancements(two);
            publish(first, holder, "a", 5L);
            publish(second, holder, "a", 6L);
            publish(second, holder, "b", 5L);
            publish(first, holder, "b", 5L);
            publish(first, holder, "c", 6L);

            java.util.function.Predicate<HandedOver> before = from -> from.precedes(6L, null);
            assertTrue(AdvancementBuffer.hasPreceding(before));
            fixture.holdAllClaims();
            AdvancementBuffer.applyPreceding(before);

            assertTrue(isDone(first, holder, "a"));
            assertTrue(isDone(first, holder, "b"));
            assertFalse(isDone(first, holder, "c"), "vanilla gives it after the command block");
            assertFalse(isDone(second, holder, "a"));
            assertFalse(isDone(second, holder, "b"), "the work of one player keeps its order");
            assertEquals(3, fixture.routed.size());
            assertTrue(AdvancementBuffer.hasBacklog(first));
            assertFalse(AdvancementBatchScope.active());

            // Main waits for the fence of a drain and runs the command block meanwhile.
            publish(first, holder, "a", 5L);
            AdvancementBatchScope.begin();
            AdvancementBuffer.applyPreceding(from -> from.precedes(7L, null));
            AdvancementBatchScope.end();
            assertTrue(fixture.routed.isEmpty());
            assertTrue(isDone(second, holder, "b"));
            assertFalse(AdvancementBuffer.hasBacklog(first));
        }
    }

    private static void publish(PlayerAdvancements advancements, AdvancementHolder holder, String criterion,
                                long tick) throws Exception {
        AdvancementBuffer.Queued queued = AdvancementBuffer.publish(new AdvancementBuffer.RoutedAward(advancements,
                new PlayerAdvancements.TriggerInstanceKey(holder, criterion)));
        TestUnsafe.setUnchecked(AdvancementBuffer.Queued.class, queued, "from", new HandedOver(tick, null));
    }

    private static boolean isDone(PlayerAdvancements advancements, AdvancementHolder holder, String criterion) {
        return advancements.getOrStartProgress(holder).getCriterion(criterion).isDone();
    }

    @Test
    void aCompletionNeedingTheFenceIsRoutedWholeSoRefiresBeforeTheDrainAreKept() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            ServerPlayer player = fixture.player();
            PlayerAdvancements advancements = fixture.advancements(player);
            AdvancementRewards function = new AdvancementRewards(0, HolderSet.empty(), List.of(),
                    Optional.of(new CacheableFunction(Identifier.fromNamespaceAndPath("test", "count"))));
            AdvancementHolder counter = advancement("counter", function, "hit");
            AdvancementHolder pair = advancement("pair", AdvancementRewards.EMPTY, "a", "b");
            registerListeners(advancements, counter);
            registerListeners(advancements, pair);
            PlayerAdvancements.TriggerInstanceKey hit = new PlayerAdvancements.TriggerInstanceKey(counter, "hit");
            PlayerAdvancements.TriggerInstanceKey pairA = new PlayerAdvancements.TriggerInstanceKey(pair, "a");
            PlayerAdvancements.TriggerInstanceKey pairB = new PlayerAdvancements.TriggerInstanceKey(pair, "b");

            AdvancementBuffer.awardOnOwner(advancements, List.of(pairA), true);
            assertTrue(advancements.getOrStartProgress(pair).getCriterion("a").isDone(),
                    "an award running no global reward applies inline on the owner");
            assertTrue(fixture.routed.isEmpty());

            AdvancementBuffer.awardOnOwner(advancements, List.of(hit), true);
            assertFalse(advancements.getOrStartProgress(counter).getCriterion("hit").isDone(),
                    "the completion whose reward needs the fence is routed whole");
            assertTrue(listeners(advancements).containsKey(hit),
                    "its listener stays registered until the drain applies it");

            // The same tick fires the counter again, then completes the pair.
            AdvancementBuffer.awardOnOwner(advancements, List.of(hit, pairB), true);
            List<PlayerAdvancements.TriggerInstanceKey> order = new ArrayList<>();
            for (AdvancementBuffer.Queued queued : fixture.routed) {
                order.add(assertInstanceOf(AdvancementBuffer.RoutedAward.class, queued.item).key());
            }
            assertEquals(List.of(hit, hit, pairB), order,
                    "every refire is kept and later awards follow it through the FIFO");
            assertFalse(advancements.getOrStartProgress(pair).getCriterion("b").isDone());
        }
    }

    @Test
    void routedWorkForARespawnedPlayerTargetsTheCurrentLifecycleObject() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ServerPlayer died = fixture.player();
            ServerPlayer respawned = fixture.player();
            java.util.UUID uuid = java.util.UUID.randomUUID();
            TestUnsafe.setUnchecked(net.minecraft.world.entity.Entity.class, died, "uuid", uuid);
            TestUnsafe.setUnchecked(net.minecraft.world.entity.Entity.class, respawned, "uuid", uuid);
            PlayerList players = fixture.dedicatedPlayerList();
            TestUnsafe.setUnchecked(PlayerList.class, players, "playersByUUID", new HashMap<>(Map.of(uuid, respawned)));
            TestUnsafe.setUnchecked(MinecraftServer.class, fixture.server, "playerList", players);

            assertTrue(AdvancementBuffer.currentPlayer(died) == died, "a live player is rewarded itself");
            TestUnsafe.setUnchecked(net.minecraft.world.entity.Entity.class, died, "removalReason", net.minecraft.world.entity.Entity.RemovalReason.KILLED);
            assertTrue(AdvancementBuffer.currentPlayer(died) == respawned,
                    "work routed before a respawn rewards the player list's current object");
            TestUnsafe.setUnchecked(PlayerList.class, players, "playersByUUID", new HashMap<>());
            assertTrue(AdvancementBuffer.currentPlayer(died) == died,
                    "without a successor the captured object is kept");
        }
    }

    @Test
    void completionNeedsTheFenceOnlyWhenItRunsAGlobalReward() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            ServerPlayer player = fixture.player();
            PlayerAdvancements advancements = fixture.advancements(player);
            AdvancementRewards function = new AdvancementRewards(0, HolderSet.empty(), List.of(),
                    Optional.of(new CacheableFunction(Identifier.fromNamespaceAndPath("test", "reward"))));
            AdvancementHolder single = advancement("single", function, "a");
            AdvancementHolder pair = advancement("pair", function, "a", "b");
            AdvancementHolder plain = advancement("plain", AdvancementRewards.EMPTY, "a");

            assertTrue(AdvancementRewardRouting.completionNeedsFence(advancements, single, "a"),
                    "completing it runs a reward function no plan proved owner-local");
            assertFalse(AdvancementRewardRouting.completionNeedsFence(advancements, pair, "a"),
                    "a partial grant runs no reward");
            assertTrue(award(advancements, player, pair, "b"));
            assertTrue(AdvancementRewardRouting.completionNeedsFence(advancements, pair, "a"),
                    "the last open criterion completes it");
            assertFalse(AdvancementRewardRouting.completionNeedsFence(advancements, pair, "b"),
                    "an already granted criterion changes nothing");
            assertFalse(AdvancementRewardRouting.completionNeedsFence(advancements, plain, "a"),
                    "a completion without rewards stays inline");
        }
    }

    @Test
    void rewardFunctionsGrantsAndAnnouncementsRouteOnlyOutsideQuiescentMain() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            ServerPlayer player = fixture.player();
            PlayerAdvancements advancements = fixture.advancements(player);
            CommandFunction<CommandSourceStack> reward =
                    new PlainTextFunction<>(Identifier.fromNamespaceAndPath("test", "reward"), List.of());
            CommandSourceStack source = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO,
                    null, LevelBasedPermissionSet.GAMEMASTER, fixture.server, player);
            AtomicBoolean executed = new AtomicBoolean();
            List<String> effects = new ArrayList<>();
            RecordingPlayerList chat = fixture.playerList(effects, null, null);
            AdvancementRewards loot = new AdvancementRewards(0,
                    HolderSet.direct(Holder.direct(LootTable.EMPTY)), List.of(), Optional.empty());
            AdvancementRewards xp = new AdvancementRewards(5, HolderSet.empty(), List.of(), Optional.empty());

            assertFalse(AdvancementRewardRouting.routeAnnouncement(chat, Component.empty(), false, player),
                    "physical Main owns the player list");
            assertFalse(AdvancementRewardRouting.routeGrant(xp, player), "xp is owner-safe");

            onOtherThread(() -> AdvancementRewardRouting.dispatchRewardFunction(reward, source, () -> executed.set(true)));
            assertFalse(executed.get(), "a function no plan proved owner-local never runs unfenced");
            assertInstanceOf(AdvancementBuffer.RoutedReward.class, fixture.routed.peek().item);
            assertTrue(AdvancementBuffer.hasBacklog(advancements));

            onOtherThread(() -> assertTrue(AdvancementRewardRouting.routeGrant(xp, player),
                    "behind routed work the whole grant follows the player's FIFO"));
            assertTrue(AdvancementRewardRouting.routeAnnouncement(chat, Component.empty(), false, player),
                    "behind routed work the announcement follows the player's FIFO");
            assertEquals(3, fixture.routed.size());
            fixture.clearRouted();

            onOtherThread(() -> assertTrue(AdvancementRewardRouting.routeGrant(loot, player), "loot needs the fence"));
            fixture.clearRouted();

            onOtherThread(() -> assertTrue(
                    AdvancementRewardRouting.routeAnnouncement(chat, Component.empty(), false, player),
                    "only Main iterates the player list"));
            fixture.clearRouted();

            fixture.holdAllClaims();
            AdvancementRewardRouting.dispatchRewardFunction(reward, source, () -> executed.set(true));
            assertTrue(executed.get(), "under the held fence the reward runs as vanilla");
            assertFalse(AdvancementRewardRouting.routeGrant(loot, player));
            assertTrue(fixture.routed.isEmpty());
        }
    }

    /** An owner-local reward function grants something that only Main can give: not inside its scope, but right after it. */
    @Test
    void whatARewardFunctionGrantsItselfFollowsItAtOnce() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            ServerPlayer player = fixture.player();
            fixture.advancements(player);
            TestUnsafe.setUnchecked(net.minecraft.world.entity.Entity.class, player, "level",
                    TestUnsafe.allocate(net.minecraft.server.level.ServerLevel.class));
            CommandFunction<CommandSourceStack> reward = com.axalotl.fabrolia.common.regions.OwnerLocalFunctions
                    .reward(fixture.server, "test:own", "scoreboard players add @s hits 1");
            CommandSourceStack source = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO,
                    null, LevelBasedPermissionSet.GAMEMASTER, fixture.server, player);
            List<String> effects = new ArrayList<>();
            RecordingPlayerList chat = fixture.playerList(effects, null, null);
            Runnable function = () -> {
                AdvancementBuffer.publish(new AdvancementBuffer.RoutedAnnouncement(chat, Component.literal("grant"), false));
                AdvancementBuffer.applyHere();
                effects.add("function");
            };

            AdvancementRewardRouting.dispatchRewardFunction(reward, source, function);
            assertEquals(List.of("function", "award-missing:grant"), effects);

            effects.clear();
            com.axalotl.fabrolia.common.regions.IslandFunctionScope.run(passOver(player), () -> {
                AdvancementRewardRouting.dispatchRewardFunction(reward, source, function);
                assertTrue(com.axalotl.fabrolia.common.regions.IslandFunctionScope.current().takeOwedRewards(),
                        "the pass sees to it after its line");
            });
            assertEquals(List.of("function"), effects);
        } finally {
            com.axalotl.fabrolia.common.regions.OwnerLocalFunctions.clear();
        }
    }

    /** Neither Main nor a region worker: it cannot wait for Main ({@link RewardAtOnceTest} has the one that can). */
    private static void onOtherThread(Runnable body) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });
        thread.start();
        thread.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /** A function-pass ownership scope over exactly {@code player} (guards only). */
    private static com.axalotl.fabrolia.common.regions.FunctionPartition passOver(ServerPlayer player) {
        return new com.axalotl.fabrolia.common.regions.FunctionPartition() {
            @Override protected List<net.minecraft.world.entity.Entity> candidates() { return List.of(player); }
            @Override public boolean owns(net.minecraft.world.entity.Entity e) { return e == player; }
            @Override public boolean ownsChunk(net.minecraft.server.level.ServerLevel l, int x, int z) { return true; }
            @Override public String describe() { return "test pass"; }
        };
    }

    /**
     * HIGH-1: inside a Main function pass under the held fence the vanilla
     * shortcut must not run a reward function no plan proved owner-local (vanilla
     * would queue it into the pass's ExecutionContext and run it under the pass's
     * guards — a fail-stop), nor loot or the chat announcement: all are routed.
     */
    @Test
    void rewardWorkRaisedInsideAFenceHeldFunctionPassIsRoutedNotRunUnderThePass() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            fixture.holdAllClaims();
            ServerPlayer player = fixture.player();
            fixture.advancements(player);
            CommandFunction<CommandSourceStack> reward =
                    new PlainTextFunction<>(Identifier.fromNamespaceAndPath("test", "global_reward"), List.of());
            CommandSourceStack source = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO,
                    null, LevelBasedPermissionSet.GAMEMASTER, fixture.server, player);
            AdvancementRewards loot = new AdvancementRewards(0,
                    HolderSet.direct(Holder.direct(LootTable.EMPTY)), List.of(), Optional.empty());
            RecordingPlayerList chat = fixture.playerList(new ArrayList<>(), null, null);
            AtomicBoolean executed = new AtomicBoolean();
            AtomicBoolean grantRouted = new AtomicBoolean();
            AtomicBoolean announcementRouted = new AtomicBoolean();

            com.axalotl.fabrolia.common.regions.IslandFunctionScope.run(passOver(player), () -> {
                AdvancementRewardRouting.dispatchRewardFunction(reward, source, () -> executed.set(true));
                grantRouted.set(AdvancementRewardRouting.routeGrant(loot, player));
                announcementRouted.set(AdvancementRewardRouting.routeAnnouncement(
                        chat, Component.empty(), false, player));
            });

            assertFalse(executed.get(), "not run (or queued) under the pass's guards");
            assertInstanceOf(AdvancementBuffer.RoutedReward.class, fixture.routed.peek().item);
            assertTrue(grantRouted.get(), "loot leaves the pass");
            assertTrue(announcementRouted.get(), "the announcement leaves the pass");
            fixture.clearRouted();

            AdvancementRewardRouting.dispatchRewardFunction(reward, source, () -> executed.set(true));
            assertTrue(executed.get(), "outside any pass the held fence still runs it as vanilla");
        }
    }

    /**
     * HIGH-2: an island head only takes players whose tick its thread owns. A
     * player physical Main owns (here: no island session) is not an island-head
     * member — strict C1 would reject its award/revoke there — while any other
     * entity is.
     */
    @Test
    void anIslandHeadNeverTakesAPlayerItsThreadDoesNotOwn() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.publishAsyncLevel();
            ServerPlayer player = fixture.player();
            net.minecraft.world.entity.Entity other =
                    (net.minecraft.world.entity.Entity) fixture.unsafe.allocateInstance(
                            net.minecraft.world.entity.Marker.class);
            AtomicReference<Boolean> playerMember = new AtomicReference<>();
            AtomicReference<Boolean> otherMember = new AtomicReference<>();
            Thread coordinator = new Thread(() -> {
                playerMember.set(com.axalotl.fabrolia.common.regions.FunctionPartition
                        .tickOwnedByCurrentThread(player));
                otherMember.set(com.axalotl.fabrolia.common.regions.FunctionPartition
                        .tickOwnedByCurrentThread(other));
            });
            coordinator.start();
            coordinator.join();
            assertFalse(playerMember.get());
            assertTrue(otherMember.get());
            assertTrue(com.axalotl.fabrolia.common.regions.FunctionPartition.tickOwnedByCurrentThread(player)
                    || !AdvancementOwnership.ownsPlayer(player), "Main's own answer is the C1 answer");
        }
    }

    private static boolean award(PlayerAdvancements advancements, ServerPlayer player,
                                 AdvancementHolder holder, String criterion) {
        return AdvancementOwnership.mutateOnOwner("award", player, holder.id(),
                () -> advancements.award(holder, criterion));
    }

    private static boolean revoke(PlayerAdvancements advancements, ServerPlayer player,
                                  AdvancementHolder holder, String criterion) {
        return AdvancementOwnership.mutateOnOwner("revoke", player, holder.id(),
                () -> advancements.revoke(holder, criterion));
    }

    static AdvancementHolder advancement(String path, AdvancementRewards rewards, String... criteria) {
        Map<String, Criterion<?>> map = new LinkedHashMap<>();
        for (String name : criteria) {
            map.put(name, new Criterion<>(CriteriaTriggers.IMPOSSIBLE, new ImpossibleTrigger.TriggerInstance()));
        }
        Advancement advancement = new Advancement(Optional.empty(), Optional.empty(), rewards, map,
                AdvancementRequirements.allOf(List.of(criteria)), false);
        return new AdvancementHolder(Identifier.fromNamespaceAndPath("test", path), advancement);
    }

    private static void registerListeners(PlayerAdvancements advancements, AdvancementHolder holder)
            throws Exception {
        java.lang.reflect.Method register = PlayerAdvancements.class.getDeclaredMethod(
                "registerListeners", AdvancementHolder.class);
        register.setAccessible(true);
        register.invoke(advancements, holder);
    }

    private static Map<PlayerAdvancements.TriggerInstanceKey, ?> listeners(PlayerAdvancements advancements) {
        Map<PlayerAdvancements.TriggerInstanceKey, ?> map =
                advancements.getTriggerMapForType(CriteriaTriggers.IMPOSSIBLE);
        return map == null ? Map.of() : map;
    }

    /** A player no listener or island session has reached (constructor-time shape). */
    static ServerPlayer newPlayer() throws Exception {
        ServerPlayer player = TestUnsafe.allocate(ServerPlayer.class);
        TestUnsafe.setUnchecked(net.minecraft.world.entity.player.Player.class, player, "gameProfile", new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "Owner"));
        return player;
    }

    static PlayerAdvancements newAdvancements(ServerPlayer player) throws Exception {
        PlayerAdvancements advancements = TestUnsafe.allocate(PlayerAdvancements.class);
        TestUnsafe.setUnchecked(PlayerAdvancements.class, advancements, "progress", new LinkedHashMap<>());
        TestUnsafe.setUnchecked(PlayerAdvancements.class, advancements, "visible", new HashSet<>());
        TestUnsafe.setUnchecked(PlayerAdvancements.class, advancements, "progressChanged", new HashSet<>());
        TestUnsafe.setUnchecked(PlayerAdvancements.class, advancements, "rootsToUpdate", new HashSet<>());
        TestUnsafe.setUnchecked(PlayerAdvancements.class, advancements, "activeTriggers", new IdentityHashMap<>());
        TestUnsafe.setUnchecked(PlayerAdvancements.class, advancements, "tree", new AdvancementTree());
        TestUnsafe.setUnchecked(PlayerAdvancements.class, advancements, "player", player);
        TestUnsafe.setUnchecked(ServerPlayer.class, player, "advancements", advancements);
        return advancements;
    }

    @SuppressWarnings("unchecked")
    private static ThreadLocal<Object> commandExecutionContext() {
        return (ThreadLocal<Object>) TestUnsafe.getUnchecked(net.minecraft.commands.Commands.class, null, "CURRENT_EXECUTION_CONTEXT");
    }

    /** Records the announcement together with the award state it observed. */
    static class RecordingPlayerList extends PlayerList {
        List<String> effects;
        PlayerAdvancements advancements;
        AdvancementHolder holder;
        List<Boolean> topLevel;

        private RecordingPlayerList() {
            super(null, null, null, null);
        }

        @Override
        public void broadcastSystemMessage(Component message, boolean overlay) {
            boolean applied = advancements != null
                    && advancements.getOrStartProgress(holder).getCriterion("a").isDone();
            effects.add((applied ? "award-applied:" : "award-missing:") + message.getString());
            topLevel.add(commandExecutionContext().get() == null);
        }
    }

    /** Real vanilla PlayerAdvancements and schedule semantics, one fake async level. */
    private static final class Fixture implements AutoCloseable {
        final MinecraftServer server;
        private final sun.misc.Unsafe unsafe;
        private final Queue<TickTask> tasks = new ConcurrentLinkedQueue<>();
        private final Object previousServer = TestUnsafe.getUnchecked(ParallelProcessor.class, null, "server");
        private final Object previousPool = TestUnsafe.getUnchecked(RegionScheduler.class, null, "pool");
        private final Object previousFailure = TestUnsafe.getUnchecked(RegionScheduler.class, null, "orphanFatalFailure");
        private final Object previousFence = TestUnsafe.getUnchecked(IslandCommands.class, null, "ACTIVE_FENCE");
        private final Map<Object, Object> levels;
        private final Map<Object, Object> previousLevels;
        final Queue<AdvancementBuffer.Queued> routed;
        private final Map<?, ?> backlog;
        private RegionizedServer runtime;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            unsafe = (sun.misc.Unsafe) TestUnsafe.getUnchecked(sun.misc.Unsafe.class, null, "theUnsafe");
            server = (MinecraftServer) unsafe.allocateInstance(
                    com.axalotl.fabrolia.common.regions.TestDedicatedServer.class);
            TestUnsafe.setUnchecked(MinecraftServer.class, server, "serverThread", Thread.currentThread());
            TestUnsafe.setUnchecked(MinecraftServer.class, server, "levels", Map.of());
            TestUnsafe.setUnchecked(BlockableEventLoop.class, server, "pendingRunnables", tasks);
            levels = (Map<Object, Object>) TestUnsafe.getUnchecked(RegionScheduler.class, null, "PER_LEVEL");
            previousLevels = new HashMap<>(levels);
            routed = (Queue<AdvancementBuffer.Queued>) TestUnsafe.getUnchecked(AdvancementBuffer.class, null, "ROUTED");
            backlog = (Map<?, ?>) TestUnsafe.getUnchecked(AdvancementBuffer.class, null, "BACKLOG");
            if (!routed.isEmpty() || !backlog.isEmpty()) {
                throw new IllegalStateException("another test retained advancement work");
            }
            levels.clear();
            TestUnsafe.setUnchecked(ParallelProcessor.class, null, "server", server);
            TestUnsafe.setUnchecked(RegionScheduler.class, null, "pool", null);
            TestUnsafe.setUnchecked(RegionScheduler.class, null, "orphanFatalFailure", null);
            TestUnsafe.setUnchecked(IslandCommands.class, null, "ACTIVE_FENCE", null);
        }

        /** An async level whose fence classification is live; no claims held yet. */
        void publishAsyncLevel() throws Exception {
            runtime = (RegionizedServer) unsafe.allocateInstance(RegionizedServer.class);
            runtime.asyncActive = true;
            levels.put(new Object(), runtime);
        }

        /** Physical Main owns every claim of the fake level: the fence window is held. */
        void holdAllClaims() throws Exception {
            Class<?> ownership = Class.forName(RegionizedServer.class.getName() + "$MainAllClaimsOwnership");
            Constructor<?> constructor = ownership.getDeclaredConstructor(Object.class, Thread.class, boolean.class);
            constructor.setAccessible(true);
            TestUnsafe.setUnchecked(RegionizedServer.class, runtime, "mainAllClaimsOwnership", constructor.newInstance(new Object(), Thread.currentThread(), false));
        }

        ServerPlayer player() throws Exception {
            return newPlayer();
        }

        PlayerAdvancements advancements(ServerPlayer player) throws Exception {
            return newAdvancements(player);
        }

        RecordingPlayerList playerList(List<String> effects, PlayerAdvancements advancements,
                                       AdvancementHolder holder) throws Exception {
            RecordingPlayerList list = (RecordingPlayerList) unsafe.allocateInstance(RecordingPlayerList.class);
            list.effects = effects;
            list.advancements = advancements;
            list.holder = holder;
            list.topLevel = new ArrayList<>();
            return list;
        }

        /** The server's own player-list type, with only its UUID index. */
        PlayerList dedicatedPlayerList() throws Exception {
            return (PlayerList) unsafe.allocateInstance(net.minecraft.server.dedicated.DedicatedPlayerList.class);
        }

        void clearRouted() {
            routed.clear();
            backlog.clear();
        }

        @Override
        public void close() {
            try {
                if (AdvancementBatchScope.active()) AdvancementBatchScope.end();
            } finally {
                tasks.clear();
                clearRouted();
                levels.clear();
                levels.putAll(previousLevels);
                TestUnsafe.setUnchecked(IslandCommands.class, null, "ACTIVE_FENCE", previousFence);
                TestUnsafe.setUnchecked(RegionScheduler.class, null, "pool", previousPool);
                TestUnsafe.setUnchecked(RegionScheduler.class, null, "orphanFatalFailure", previousFailure);
                TestUnsafe.setUnchecked(ParallelProcessor.class, null, "server", previousServer);
            }
        }
    }
}

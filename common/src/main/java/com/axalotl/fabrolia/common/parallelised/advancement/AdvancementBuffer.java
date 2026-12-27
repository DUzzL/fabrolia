package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.axalotl.fabrolia.common.regions.FunctionPartition;
import com.axalotl.fabrolia.common.regions.HandedOver;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.NetherPortalTransfers;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.stats.Stat;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * Evaluates and awards advancement criteria synchronously on the player's owning thread.
 * Work the owner cannot execute (off-owner triggers, foreign-state NBT predicates, fence-requiring
 * rewards/loot, chat announcements, off-owner stats) goes into one global FIFO applied by physical
 * Main. A per-player backlog keeps later triggers of that player behind its queued items in vanilla
 * order. Non-repeating triggers drain immediately via {@link #applyHere}; repeating triggers and
 * non-blocking callers drain at the tick-head window, entity-batch end, player removal, or shutdown.
 */
public final class AdvancementBuffer {

    private AdvancementBuffer() {}

    private static final ConcurrentLinkedQueue<Queued> ROUTED = new ConcurrentLinkedQueue<>();
    /** Outstanding routed items per PlayerAdvancements; absent means zero. */
    private static final ConcurrentHashMap<PlayerAdvancements, Integer> BACKLOG = new ConcurrentHashMap<>();
    /** Sum of {@link #BACKLOG} so the empty-backlog probe is a single volatile read. */
    private static final AtomicInteger BACKLOG_TOTAL = new AtomicInteger();

    /** Per-tick repeating triggers (datapack loops): Main applies their rewards once per tick under one fence. */
    private static final class Repeating {
        static final Set<CriterionTrigger<?>> TRIGGERS = Set.of(CriteriaTriggers.TICK, CriteriaTriggers.LOCATION,
                CriteriaTriggers.INVENTORY_CHANGED, CriteriaTriggers.ENTER_BLOCK, CriteriaTriggers.USING_ITEM,
                CriteriaTriggers.LEVITATION, CriteriaTriggers.HONEY_BLOCK_SLIDE,
                CriteriaTriggers.RIDE_ENTITY_IN_LAVA_TRIGGER);
    }

    public static void trigger(ServerPlayer player, Predicate<?> matcher, CriterionTrigger<?> trigger) {
        PlayerAdvancements advancements = player.getAdvancements();
        if (AdvancementOwnership.quiescentOutsidePass()) {
            // A routed item's own cascade nests synchronously; other quiescent callers queue behind backlog.
            if (hasBacklog(advancements) && !AdvancementBatchScope.rewardFunctionActive()) {
                routeTrigger(player, advancements, matcher, trigger);
            } else {
                triggerQuiescent(player, advancements, matcher, trigger);
            }
        } else if (AdvancementOwnership.ownsPlayer(player)) {
            if (hasBacklog(advancements)) {
                routeTrigger(player, advancements, matcher, trigger);
            } else {
                triggerOnOwner(player, advancements, matcher, trigger);
            }
        } else {
            routeTrigger(player, advancements, matcher, trigger);
        }
    }

    private static void triggerQuiescent(ServerPlayer player, PlayerAdvancements advancements,
                                         Predicate<?> matcher, CriterionTrigger<?> trigger) {
        Map<PlayerAdvancements.TriggerInstanceKey, ?> listeners = advancements.getTriggerMapForType(trigger);
        if (listeners == null || listeners.isEmpty()) return;
        LootContext context = EntityPredicate.createContext(player, player);
        @SuppressWarnings("unchecked")
        List<PlayerAdvancements.TriggerInstanceKey> matched =
                (List<PlayerAdvancements.TriggerInstanceKey>) AdvancementCacheContext.evaluateQuiescent(
                        AdvancementBuffer::collect, listeners, matcher, context);
        if (matched == null) return;
        for (int i = 0, n = matched.size(); i < n; i++) {
            PlayerAdvancements.TriggerInstanceKey key = matched.get(i);
            advancements.award(key.advancement(), key.criterion());
        }
    }

    private static void triggerOnOwner(ServerPlayer player, PlayerAdvancements advancements,
                                       Predicate<?> matcher, CriterionTrigger<?> trigger) {
        Map<PlayerAdvancements.TriggerInstanceKey, ?> listeners = advancements.getTriggerMapForType(trigger);
        if (listeners == null || listeners.isEmpty()) return;
        LootContext context = EntityPredicate.createContext(player, player);
        Object evaluated = AdvancementCacheContext.evaluateAtFireTime(
                AdvancementBuffer::collect, listeners, matcher, context);
        if (evaluated == AdvancementCacheContext.ROUTE) {
            routeTrigger(player, advancements, matcher, trigger);
            return;
        }
        @SuppressWarnings("unchecked")
        List<PlayerAdvancements.TriggerInstanceKey> matched =
                (List<PlayerAdvancements.TriggerInstanceKey>) evaluated;
        if (matched == null) return;
        awardOnOwner(advancements, matched, Repeating.TRIGGERS.contains(trigger));
    }

    /**
     * Awards fire-time matches on the owner; completions needing the fence route whole (keeping
     * listeners registered for refires) and force later matches behind them in the FIFO.
     */
    static void awardOnOwner(PlayerAdvancements advancements,
                             List<PlayerAdvancements.TriggerInstanceKey> matched, boolean repeating) {
        for (int i = 0, n = matched.size(); i < n; i++) {
            PlayerAdvancements.TriggerInstanceKey key = matched.get(i);
            if (hasBacklog(advancements) || AdvancementRewardRouting.completionNeedsFence(
                    advancements, key.advancement(), key.criterion())) {
                publish(new RoutedAward(advancements, key));
                if (!repeating) applyHere();
            } else {
                advancements.award(key.advancement(), key.criterion());
            }
        }
    }

    /**
     * Resolves fire-time matcher arguments under the advancements monitor; defers player: condition and award to Main.
     */
    private static void routeTrigger(ServerPlayer player, PlayerAdvancements advancements,
                                     Predicate<?> matcher, CriterionTrigger<?> trigger) {
        Object evaluated = AdvancementCacheContext.evaluateAtFireTime(
                AdvancementBuffer::buildPending, player, matcher, trigger);
        if (evaluated == null) return;
        publish(evaluated == AdvancementCacheContext.ROUTE
                ? new DeferredTrigger(advancements, player, matcher, trigger) : (PendingTrigger) evaluated);
        if (!Repeating.TRIGGERS.contains(trigger)) applyHere();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object collect(Map<PlayerAdvancements.TriggerInstanceKey, ?> listeners,
                                  Predicate<?> matcher, LootContext context) {
        Predicate<Object> test = (Predicate) matcher;
        List<PlayerAdvancements.TriggerInstanceKey> matched = null;
        for (Map.Entry<PlayerAdvancements.TriggerInstanceKey, ?> entry : listeners.entrySet()) {
            Object instance = entry.getValue();
            if (test.test(instance) && matchesPlayerPredicate(instance, context)) {
                if (matched == null) matched = new ArrayList<>(4);
                matched.add(entry.getKey());
            }
        }
        return matched;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object buildPending(ServerPlayer player, Predicate<?> matcher,
                                       CriterionTrigger<?> trigger) {
        Predicate<Object> test = (Predicate) matcher;
        PlayerAdvancements advancements = player.getAdvancements();
        synchronized (advancements) {
            Map<PlayerAdvancements.TriggerInstanceKey, ?> listeners =
                    advancements.getTriggerMapForType(trigger);
            if (listeners == null || listeners.isEmpty()) return null;
            int n = listeners.size();
            PlayerAdvancements.TriggerInstanceKey[] keys = new PlayerAdvancements.TriggerInstanceKey[n];
            Object[] instances = new Object[n];
            int kept = 0;
            for (Map.Entry<PlayerAdvancements.TriggerInstanceKey, ?> entry : listeners.entrySet()) {
                if (kept >= n) break;
                Object instance = entry.getValue();
                if (test.test(instance)) {
                    keys[kept] = entry.getKey();
                    instances[kept] = instance;
                    kept++;
                }
            }
            if (kept == 0) return null;
            if (kept < n) {
                keys = Arrays.copyOf(keys, kept);
                instances = Arrays.copyOf(instances, kept);
            }
            return new PendingTrigger(advancements, player,
                    EntityPredicate.createContext(player, player), keys, instances);
        }
    }

    private static boolean matchesPlayerPredicate(Object instance, LootContext context) {
        if (instance instanceof SimpleCriterionTrigger.SimpleInstance simple) {
            Optional<Holder<LootItemCondition>> condition = simple.player();
            return condition.isEmpty() || condition.get().value().test(context);
        }
        return true;
    }

    sealed interface Routed permits PendingTrigger, DeferredTrigger, RoutedAward, RoutedReward,
            RoutedGrant, RoutedAnnouncement, RoutedStat {
        /** Whose per-player FIFO position this item holds; {@code null} when untracked. */
        PlayerAdvancements backlogOwner();

        boolean needsFence();

        void apply();
    }

    record PendingTrigger(PlayerAdvancements advancements, ServerPlayer player, LootContext context,
                          PlayerAdvancements.TriggerInstanceKey[] keys, Object[] instances)
            implements Routed {
        public PlayerAdvancements backlogOwner() { return advancements; }

        public boolean needsFence() { return true; }

        public void apply() {
            ServerPlayer target = currentPlayer(player);
            LootContext evaluation = target == player ? context : EntityPredicate.createContext(target, target);
            @SuppressWarnings("unchecked")
            List<PlayerAdvancements.TriggerInstanceKey> matched =
                    (List<PlayerAdvancements.TriggerInstanceKey>) AdvancementCacheContext.evaluateQuiescent(
                            PendingTrigger::matchConditions, keys, instances, evaluation);
            if (matched == null) return;
            for (int i = 0, n = matched.size(); i < n; i++) {
                PlayerAdvancements.TriggerInstanceKey key = matched.get(i);
                advancements.award(key.advancement(), key.criterion());
            }
        }

        private static Object matchConditions(PlayerAdvancements.TriggerInstanceKey[] keys, Object[] instances,
                                              LootContext evaluation) {
            List<PlayerAdvancements.TriggerInstanceKey> hits = null;
            for (int i = 0; i < keys.length; i++) {
                if (matchesPlayerPredicate(instances[i], evaluation)) {
                    if (hits == null) hits = new ArrayList<>(4);
                    hits.add(keys[i]);
                }
            }
            return hits;
        }
    }

    record DeferredTrigger(PlayerAdvancements advancements, ServerPlayer player, Predicate<?> matcher,
                           CriterionTrigger<?> trigger) implements Routed {
        public PlayerAdvancements backlogOwner() { return advancements; }

        public boolean needsFence() { return true; }

        public void apply() {
            triggerQuiescent(currentPlayer(player), advancements, matcher, trigger);
        }
    }

    record RoutedAward(PlayerAdvancements advancements, PlayerAdvancements.TriggerInstanceKey key)
            implements Routed {
        public PlayerAdvancements backlogOwner() { return advancements; }

        public boolean needsFence() { return true; }

        public void apply() {
            advancements.award(key.advancement(), key.criterion());
        }
    }

    record RoutedReward(PlayerAdvancements advancements, CommandFunction<CommandSourceStack> function,
                        CommandSourceStack source) implements Routed {
        public PlayerAdvancements backlogOwner() { return advancements; }

        public boolean needsFence() { return true; }

        public void apply() {
            CommandSourceStack effective = source;
            if (source.getEntity() instanceof ServerPlayer captured) {
                ServerPlayer current = currentPlayer(captured);
                // Vanilla builds the reward source from the player it rewards now.
                if (current != captured) effective = AdvancementRewardRouting.rewardSource(current);
            }
            effective.getServer().getFunctions().execute(function, effective);
        }
    }

    record RoutedGrant(PlayerAdvancements advancements, ServerPlayer player, AdvancementRewards rewards)
            implements Routed {
        public PlayerAdvancements backlogOwner() { return advancements; }

        public boolean needsFence() { return true; }

        public void apply() {
            rewards.grant(currentPlayer(player));
        }
    }

    /**
     * Off-owner stat change (e.g. breeding/kill/raid on another island); applied fenced on Main in player FIFO order.
     */
    record RoutedStat(PlayerAdvancements advancements, ServerPlayer player,
                      Stat<?> stat, int count, boolean reset) implements Routed {
        public PlayerAdvancements backlogOwner() { return advancements; }

        public boolean needsFence() { return true; }

        public void apply() {
            ServerPlayer target = currentPlayer(player);
            if (reset) target.resetStat(stat);
            else target.awardStat(stat, count);
        }
    }

    public static void routeStat(ServerPlayer player, Stat<?> stat, int count, boolean reset) {
        publish(new RoutedStat(player.getAdvancements(), player, stat, count, reset));
    }

    /** Main owns the player list; broadcast needs no fence and changes no player state. */
    record RoutedAnnouncement(PlayerList playerList, Component message, boolean overlay) implements Routed {
        public PlayerAdvancements backlogOwner() { return null; }

        public boolean needsFence() { return false; }

        public void apply() {
            playerList.broadcastSystemMessage(message, overlay);
        }
    }

    /** Resolves respawned players whose {@code PlayerAdvancements} outlived the captured {@code ServerPlayer}. */
    static ServerPlayer currentPlayer(ServerPlayer captured) {
        if (!captured.isRemoved()) return captured;
        MinecraftServer server = ParallelProcessor.getServer();
        PlayerList players = server == null ? null : server.getPlayerList();
        ServerPlayer current = players == null ? null : players.getPlayer(captured.getUUID());
        return current != null ? current : captured;
    }

    static boolean hasBacklog(PlayerAdvancements advancements) {
        return advancements != null && BACKLOG_TOTAL.get() != 0 && BACKLOG.containsKey(advancements);
    }

    static final class Queued {
        final Routed item;
        final HandedOver from = HandedOver.here();

        private Queued(Routed item) {
            this.item = item;
        }
    }

    /** Counts backlog before publishing to ROUTED so concurrent probes never miss queued work. */
    static Queued publish(Routed item) {
        PlayerAdvancements owner = item.backlogOwner();
        if (owner != null) {
            BACKLOG_TOTAL.incrementAndGet();
            BACKLOG.merge(owner, 1, Integer::sum);
        }
        Queued queued = new Queued(item);
        RegionScheduler.runSuccessBodyIfHealthy(() -> ROUTED.add(queued));
        return queued;
    }

    /**
     * Drains routed work on Main now. Inside a function pass it defers to line end (a reward can
     * move the entity the line targets next); threads that cannot wait for Main leave it to the next drain.
     * So does Main inside a portal crossing: it holds island claims there that its own fence would wait for.
     */
    public static void applyHere() {
        if (ROUTED.isEmpty()) return;
        FunctionPartition pass = IslandFunctionScope.current();
        if (pass != null) {
            pass.oweRewards();
        } else if (IslandMainCall.inIslandTick()) {
            IslandMainCall.runHere("an advancement reward", AdvancementBuffer::applyHere);
        } else if (AdvancementOwnership.onPhysicalMain() && !IslandCommands.globalFenceTransitionInProgress()
                && NetherPortalTransfers.currentTransfer() == null) {
            if (AdvancementBatchScope.active()) drainRouted(false);
            else runInScope(() -> drainRouted(true));
        }
    }

    /**
     * Sends an announcement before the pass continues (e.g. before a following {@code tellraw}) unless behind other
     * work.
     */
    static void announceInPass(RoutedAnnouncement announcement, FunctionPartition pass) {
        Queued queued = publish(announcement);
        if (announcementNext()) announceHere();
        if (ROUTED.contains(queued)) pass.oweRewards();
    }

    private static void announceHere() {
        if (IslandMainCall.inIslandTick()) {
            IslandMainCall.runInPass("an announcement", AdvancementBuffer::announceHere);
        } else if (AdvancementOwnership.onPhysicalMain()) {
            IslandFunctionScope.runUnscoped(() -> {
                if (AdvancementBatchScope.active()) drainAnnouncements();
                else runInScope(AdvancementBuffer::drainAnnouncements);
            });
        }
    }

    private static boolean announcementNext() {
        Queued head = ROUTED.peek();
        return head != null && head.item instanceof RoutedAnnouncement;
    }

    private static void drainAnnouncements() {
        while (announcementNext()
                && RegionScheduler.callSuccessBooleanIfHealthy(AdvancementBuffer::applyOneRouted)) { }
    }

    /** Main-only inside batch scope; stops at a fence-requiring item when {@code mayAcquireFence} is false. */
    private static void drainRouted(boolean mayAcquireFence) {
        for (;;) {
            Queued head = ROUTED.peek();
            if (head == null) return;
            if (head.item.needsFence() && !AdvancementOwnership.quiescentContext()) {
                if (!mayAcquireFence) return;
                AdvancementBatchScope.ensureEvaluationFence();
            }
            if (!RegionScheduler.callSuccessBooleanIfHealthy(AdvancementBuffer::applyOneRouted)) return;
        }
    }

    private static boolean applyOneRouted() {
        Queued head = ROUTED.poll();
        if (head == null) return false;
        applyDetached(head.item);
        return true;
    }

    private static void applyDetached(Routed item) {
        fabrolia$runRewardBody(() -> CommandContextIsolation.runTopLevel(item::apply));
        PlayerAdvancements owner = item.backlogOwner();
        if (owner != null) {
            BACKLOG.computeIfPresent(owner, (ignored, count) -> count > 1 ? count - 1 : null);
            BACKLOG_TOTAL.decrementAndGet();
        }
    }

    private static void fabrolia$runRewardBody(Runnable body) {
        Throwable failure = null;
        AdvancementBatchScope.enterRewardBody();
        try {
            body.run();
        } catch (Throwable thrown) {
            failure = thrown;
        }
        try {
            AdvancementBatchScope.exitRewardBody();
        } catch (Throwable cleanup) {
            failure = FailStops.mergeFailure(failure, cleanup);
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    private static void runInScope(Runnable drain) {
        Throwable failure = null;
        AdvancementBatchScope.begin();
        try {
            drain.run();
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable thrown) {
            // Select fatal winner before end() releases a sticky global fence.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        try {
            AdvancementBatchScope.end();
        } catch (Throwable cleanup) {
            failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
        }
        if (failure != null) {
            FailStops.<RuntimeException>rethrow(failure);
        }
    }

    public static boolean hasDeferred() {
        return !ROUTED.isEmpty()
                && !IslandCommands.globalFenceTransitionInProgress() && !AdvancementBatchScope.active();
    }

    /** Main entity-batch end: applies routed work without acquiring a fence (borrows held fence or quiescent state). */
    public static void applyDeferred() {
        if (!hasDeferred()) return;
        runInScope(() -> drainRouted(false));
    }

    public static boolean hasPreceding(Predicate<HandedOver> precedes) {
        if (ROUTED.isEmpty()) return false;
        for (Queued queued : ROUTED) {
            if (precedes.test(queued.from)) return true;
        }
        return false;
    }

    /**
     * Main under fence before a command block: applies routed work that vanilla ran before it, keeping per-player
     * order.
     */
    public static void applyPreceding(Predicate<HandedOver> precedes) {
        if (AdvancementBatchScope.rewardFunctionActive() || !hasPreceding(precedes)) return;
        if (AdvancementBatchScope.active()) drainPreceding(precedes);
        else runInScope(() -> drainPreceding(precedes));
    }

    private static void drainPreceding(Predicate<HandedOver> precedes) {
        Set<PlayerAdvancements> stays = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Queued queued : ROUTED) {
            PlayerAdvancements owner = queued.item.backlogOwner();
            if (stays.contains(owner) || !precedes.test(queued.from)) {
                stays.add(owner);
                continue;
            }
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                if (ROUTED.remove(queued)) applyDetached(queued.item);
            });
        }
    }

    /**
     * Main tick head before {@code #minecraft:tick}: opens a batch scope, takes one shared sticky
     * fence when {@code tickFunctionsQueued} or routed work requires it, and drains routed items.
     * A {@code true} return must be paired with {@link #endTickHeadWindow}.
     */
    public static boolean beginTickHeadWindow(boolean tickFunctionsQueued) {
        RegionScheduler.throwWorkerFailureIfAny();
        if (IslandCommands.globalFenceTransitionInProgress() || AdvancementBatchScope.active()) {
            return false;
        }
        Throwable failure = null;
        AdvancementBatchScope.begin();
        try {
            if (tickFunctionsQueued) {
                // Fence first so work a late island hands over while quiescing settles before tick functions.
                AdvancementBatchScope.ensureEvaluationFence();
                IslandCommands.settleHandedOver();
            }
            if (!ROUTED.isEmpty()) {
                drainRouted(true);
            }
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        if (failure == null) {
            return true;
        }
        FailStops.<RuntimeException>rethrow(fabrolia$closeTickHeadWindow(failure));
        return false;
    }

    /** Drains work routed by tick functions without taking a new fence, then closes the tick-head scope. */
    public static Throwable endTickHeadWindow(Throwable primary) {
        Throwable failure = primary;
        if (failure == null) {
            try {
                drainRouted(false);
                RegionScheduler.throwWorkerFailureIfAny();
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            }
        }
        return fabrolia$closeTickHeadWindow(failure);
    }

    private static Throwable fabrolia$closeTickHeadWindow(Throwable failure) {
        try {
            AdvancementBatchScope.end();
        } catch (Throwable cleanup) {
            failure = RegionScheduler.publishFatalAndSelectWinner(FailStops.mergeFailure(failure, cleanup));
        }
        return failure;
    }

    /** Head of {@code PlayerList.remove} (under removal fence): drains FIFO before the leaving player is saved. */
    public static void drainBeforeRemoval(ServerPlayer player) {
        if (ROUTED.isEmpty()) return;
        if (!AdvancementOwnership.quiescentContext()) {
            throw new IllegalStateException("routed advancement work cannot be applied before "
                    + player.getScoreboardName() + " is saved: PlayerList.remove runs without"
                    + " quiescent Main ownership");
        }
        if (AdvancementBatchScope.active()) {
            drainRouted(false);
            return;
        }
        runInScope(() -> drainRouted(false));
    }

    /** Main shutdown pass draining retained routed work; emptiness probe is covered by shutdown's fixed-point loop. */
    public static void drainShutdownPassIfPending() {
        MinecraftServer server = ParallelProcessor.getServer();
        if (server != null && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("advancement shutdown drain entered off physical Main");
        }
        if (ROUTED.isEmpty()) return;
        if (AdvancementBatchScope.active()) {
            drainRouted(true);
            return;
        }
        runInScope(() -> drainRouted(true));
    }

    /** Verifies no routed advancement state survived healthy server shutdown. */
    public static void verifyEmptyAfterShutdown() {
        MinecraftServer server = ParallelProcessor.getServer();
        if (server != null && !RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("advancement shutdown verification entered off physical Main");
        }
        if (!ROUTED.isEmpty() || !BACKLOG.isEmpty() || BACKLOG_TOTAL.get() != 0
                || !AdvancementBatchScope.shutdownClean()) {
            throw new IllegalStateException("advancement work survived the healthy shutdown fixed point"
                    + " (routed=" + ROUTED.size() + ", backlog=" + BACKLOG.size()
                    + ", backlogTotal=" + BACKLOG_TOTAL.get() + ")");
        }
    }
}

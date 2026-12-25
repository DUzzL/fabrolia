package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.regions.FunctionPartition;
import com.axalotl.fabrolia.common.regions.HandedOver;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionalPlayerEntityTicksV2;
import com.axalotl.fabrolia.common.regions.FailStops;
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
 * Advancement criteria are evaluated and awarded on the thread that owns the player,
 * at vanilla's position: inside {@code SimpleCriterionTrigger.trigger}, matcher and
 * {@code player:} condition of every listener first, then each matched award
 * synchronously (contract C1). Only work the owner may not do itself leaves it, into
 * ONE FIFO applied by physical Main (contract C2):
 * <ul>
 *   <li>a trigger fired off the player's owner (an attacker in a neighbouring cell
 *       while the player's own turn runs elsewhere, a lockstep worker, a pool
 *       thread): its matcher is resolved at fire time, the {@code player:}
 *       condition and the award at the drain;</li>
 *   <li>a trigger whose fire-time evaluation needs foreign state
 *       ({@link AdvancementCacheContext}): its condition (or, when the matcher
 *       needs it, the whole call) is evaluated at the drain;</li>
 *   <li>an award whose completion runs a reward the owner may not run
 *       ({@link AdvancementRewardRouting#completionNeedsFence}); its listener
 *       stays registered until the drain, so revoke-and-rerun counters see every
 *       fire;</li>
 *   <li>non-owner-local reward functions, loot grants and chat announcements
 *       ({@link AdvancementRewardRouting}).</li>
 * </ul>
 * The FIFO keeps each player's routed work in vanilla order: while a player has
 * routed work outstanding (a per-player backlog count), its later trigger calls
 * resolve their matcher at fire time and leave condition and award to the drain,
 * after that work.
 *
 * <p>Main applies the FIFO at the point of the tick where the work arises
 * ({@link #applyHere}): the island's coordinator parks for it, and a reward function
 * finds the mob that its player has just hit with its fresh {@code HurtTime}. The rewards
 * of a function line follow that line. The work of a {@link Repeating} trigger and of a
 * thread that cannot wait for Main stays until the next drain: the tick-head window before
 * the {@code #minecraft:tick} functions; each level's entity-batch end, which borrows an
 * already-held fence or runs when no island is live; {@code PlayerList.remove}, under the
 * removal fence, before the player's advancements are saved; and server stop. With nothing
 * routed no scope takes a fence.
 */
public final class AdvancementBuffer {

    private AdvancementBuffer() {}

    /** Routed work for the Main lane, FIFO across all producers. */
    private static final ConcurrentLinkedQueue<Queued> ROUTED = new ConcurrentLinkedQueue<>();

    /** Outstanding routed items per PlayerAdvancements (identity keys); absent means zero. */
    private static final ConcurrentHashMap<PlayerAdvancements, Integer> BACKLOG = new ConcurrentHashMap<>();

    /** Sum of {@link #BACKLOG}: the per-trigger probe is one volatile read while nothing is routed. */
    private static final AtomicInteger BACKLOG_TOTAL = new AtomicInteger();

    // ------------------------------------------------------------------ trigger

    /**
     * Triggers that a player fires tick after tick while something lasts. Datapacks build their loops from them:
     * Main applies their rewards once per tick, for all players under one fence.
     */
    private static final class Repeating {
        static final Set<CriterionTrigger<?>> TRIGGERS = Set.of(CriteriaTriggers.TICK, CriteriaTriggers.LOCATION,
                CriteriaTriggers.INVENTORY_CHANGED, CriteriaTriggers.ENTER_BLOCK, CriteriaTriggers.USING_ITEM,
                CriteriaTriggers.LEVITATION, CriteriaTriggers.HONEY_BLOCK_SLIDE,
                CriteriaTriggers.RIDE_ENTITY_IN_LAVA_TRIGGER);
    }

    /** {@code SimpleCriterionTrigger.trigger} body. */
    public static void trigger(ServerPlayer player, Predicate<?> matcher, CriterionTrigger<?> trigger) {
        PlayerAdvancements advancements = player.getAdvancements();
        if (AdvancementOwnership.quiescentOutsidePass()) {
            // A routed item's own cascade nests synchronously, as vanilla; any other
            // quiescent caller (a fenced command) keeps behind the player's routed work.
            if (hasBacklog(advancements) && !AdvancementBatchScope.rewardFunctionActive()) {
                routeTrigger(player, advancements, matcher, trigger);
            } else {
                triggerQuiescent(player, advancements, matcher, trigger);
            }
        } else if (AdvancementOwnership.ownsPlayer(player)) {
            if (hasBacklog(advancements)) {
                // Behind routed work of this player: its player conditions and awards
                // must observe that work first, exactly as the drain applies it.
                routeTrigger(player, advancements, matcher, trigger);
            } else {
                triggerOnOwner(player, advancements, matcher, trigger);
            }
        } else {
            routeTrigger(player, advancements, matcher, trigger);
        }
    }

    /** Vanilla's trigger body: nothing is routed. */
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

    /** Vanilla's trigger body on the owner, routing only what the owner may not run. */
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
     * Awards one trigger call's fire-time match list in vanilla order on the owner.
     * A completion whose reward the owner may not run is routed whole — its listener
     * stays registered, so a refire before the drain is seen — and as long as Main has
     * not applied it every later award of the list follows it through the FIFO.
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
     * Route one trigger call: snapshot the listeners under the advancements monitor
     * and keep those passing the per-trigger matcher (its arguments are only valid
     * now); the {@code player:} condition and the award run on Main against the
     * fire-time loot context. A matcher that itself needs foreign state routes the
     * whole call.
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

    // Vanilla SimpleCriterionTrigger.trigger gates each listener on BOTH the matcher
    // AND the SimpleInstance.player() condition (the advancement JSON's `player:` block).
    private static boolean matchesPlayerPredicate(Object instance, LootContext context) {
        if (instance instanceof SimpleCriterionTrigger.SimpleInstance simple) {
            Optional<Holder<LootItemCondition>> condition = simple.player();
            return condition.isEmpty() || condition.get().value().test(context);
        }
        return true;
    }

    // ------------------------------------------------------------------ routed work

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

    /** Main owns the player list; the broadcast needs no fence and changes no player state. */
    /**
     * A stat change from a thread that does not own the player (breeding love
     * cause, kill credit, raid victory on another island). Stats are owner-local
     * state ({@link com.axalotl.fabrolia.common.regions.PlayerTurnOwnership}); the
     * change keeps its place in the player's FIFO and applies on Main under the
     * fence, at most one tick later (audit D-12).
     */
    record RoutedStat(PlayerAdvancements advancements, ServerPlayer player,
                      net.minecraft.stats.Stat<?> stat, int count, boolean reset) implements Routed {
        public PlayerAdvancements backlogOwner() { return advancements; }

        public boolean needsFence() { return true; }

        public void apply() {
            ServerPlayer target = currentPlayer(player);
            if (reset) target.resetStat(stat);
            else target.awardStat(stat, count);
        }
    }

    /** Off-owner stat change: see {@link RoutedStat}. */
    public static void routeStat(ServerPlayer player, net.minecraft.stats.Stat<?> stat, int count, boolean reset) {
        publish(new RoutedStat(player.getAdvancements(), player, stat, count, reset));
    }

    record RoutedAnnouncement(PlayerList playerList, Component message, boolean overlay) implements Routed {
        public PlayerAdvancements backlogOwner() { return null; }

        public boolean needsFence() { return false; }

        public void apply() {
            playerList.broadcastSystemMessage(message, overlay);
        }
    }

    /**
     * The lifecycle object vanilla would reward now. Respawn replaces the
     * ServerPlayer but keeps its PlayerAdvancements; the player list maps the UUID
     * to the current object until {@code PlayerList.remove}, which drains first.
     */
    static ServerPlayer currentPlayer(ServerPlayer captured) {
        if (!captured.isRemoved()) return captured;
        MinecraftServer server = com.axalotl.fabrolia.common.ParallelProcessor.getServer();
        PlayerList players = server == null ? null : server.getPlayerList();
        ServerPlayer current = players == null ? null : players.getPlayer(captured.getUUID());
        return current != null ? current : captured;
    }

    static boolean hasBacklog(PlayerAdvancements advancements) {
        return advancements != null && BACKLOG_TOTAL.get() != 0 && BACKLOG.containsKey(advancements);
    }

    /** One place in the FIFO: the item and the island tick that left it to Main. */
    static final class Queued {
        final Routed item;
        final HandedOver from = HandedOver.here();

        private Queued(Routed item) {
            this.item = item;
        }
    }

    /** Publish one routed item; its backlog position is counted before it is visible. */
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
     * Has Main apply the FIFO at this point of the tick. In a line of a function pass it waits for the end of that
     * line: a reward can send away the entity that the line turns to next ({@link FunctionPartition#oweRewards}).
     * Where this thread cannot wait for Main it stays for the next drain.
     */
    public static void applyHere() {
        if (ROUTED.isEmpty()) return;
        FunctionPartition pass = IslandFunctionScope.current();
        if (pass != null) {
            pass.oweRewards();
        } else if (IslandMainCall.inIslandTick()) {
            IslandMainCall.runHere("an advancement reward", AdvancementBuffer::applyHere);
        } else if (AdvancementOwnership.onPhysicalMain() && !IslandCommands.globalFenceTransitionInProgress()) {
            if (AdvancementBatchScope.active()) drainRouted(false);
            else runInScope(() -> drainRouted(true));
        }
    }

    /**
     * Publishes an announcement of a function pass. It moves nobody, so Main sends it before the pass goes on: the
     * next command can be a {@code tellraw} to the same players. Behind other work it comes after the line.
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

    /** Main-only, inside the batch scope. Stops at a fence-requiring item it may not fence. */
    private static void drainRouted(boolean mayAcquireFence) {
        for (;;) {
            Queued head = ROUTED.peek();
            if (head == null) return;
            if (head.item.needsFence() && !AdvancementOwnership.quiescentContext()) {
                if (!mayAcquireFence) return;
                AdvancementBatchScope.ensureEvaluationFence();
            }
            // One admission per detached item: its detach and its vanilla body
            // cannot be split by a peer fatal.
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
        // A drain nested in a running command (a kick reaching PlayerList.remove)
        // applies the item as its own top-level execution, never queued behind
        // that command where it would run after the leaving player was saved.
        fabrolia$runRewardBody(() -> CommandContextIsolation.runTopLevel(item::apply));
        PlayerAdvancements owner = item.backlogOwner();
        if (owner != null) {
            BACKLOG.computeIfPresent(owner, (ignored, count) -> count > 1 ? count - 1 : null);
            BACKLOG_TOTAL.decrementAndGet();
        }
    }

    /**
     * Narrow capability around one serial vanilla advancement mutation which
     * may synchronously dispatch a reward function. The broad batch scope is
     * also active during fence acquisition and its chunk-callback pump; keeping
     * this separate prevents unrelated re-entrant Main work from borrowing the
     * clean unbounded function fence. Cleanup never contains the failure: the
     * exact body primary is rethrown after the depth token is retired.
     */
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

    /** Runs one drain inside a fresh exact batch scope; end() releases a fence it took. */
    private static void runInScope(Runnable drain) {
        Throwable failure = null;
        AdvancementBatchScope.begin();
        try {
            drain.run();
            RegionScheduler.throwWorkerFailureIfAny();
        } catch (Throwable thrown) {
            // A sticky scope may own the global fence. Select W while that
            // ownership is still closed; end() is mandatory cleanup.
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

    // ------------------------------------------------------------------ drain points

    /** MAIN: whether {@link #applyDeferred} would find routed work here. */
    public static boolean hasDeferred() {
        return !ROUTED.isEmpty()
                && !IslandCommands.globalFenceTransitionInProgress() && !AdvancementBatchScope.active();
    }

    /**
     * MAIN, level entity-batch end. Never acquires the fence: applies routed work
     * only while a held fence can be borrowed or no island is live (lockstep and
     * pool producers then apply at the nearest point after their entity phase),
     * plus fence-free announcements at the FIFO head.
     */
    public static void applyDeferred() {
        if (!hasDeferred()) return;
        runInScope(() -> drainRouted(false));
    }

    /** Whether routed work waits that {@code precedes} selects. */
    public static boolean hasPreceding(Predicate<HandedOver> precedes) {
        if (ROUTED.isEmpty()) return false;
        for (Queued queued : ROUTED) {
            if (precedes.test(queued.from)) return true;
        }
        return false;
    }

    /**
     * MAIN, under the fence, before the command of a command block: applies the routed work that vanilla did before
     * it. The rest stays, and with it all later work of the same player. Announcements stay in order as well.
     */
    public static void applyPreceding(Predicate<HandedOver> precedes) {
        // Inside a reward, the command belongs to that reward.
        if (AdvancementBatchScope.rewardFunctionActive() || !hasPreceding(precedes)) return;
        // A scope that waits for its fence has not taken an item yet.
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
     * MAIN, tick head, immediately before the {@code #minecraft:tick} functions. Applies
     * routed work under one sticky fence, taken only when a routed item needs it; with
     * tick functions queued the window takes that fence anyway so the functions share
     * it ({@code fenceWindowHeld} → inline) instead of quiescing once per function. A
     * {@code true} return MUST be paired with {@link #endTickHeadWindow}.
     *
     * @param tickFunctionsQueued whether {@code ServerFunctionManager} will execute at
     *                            least one tick-tag function on Main in this window
     * @return whether this call owns the window
     */
    public static boolean beginTickHeadWindow(boolean tickFunctionsQueued) {
        RegionScheduler.throwWorkerFailureIfAny();
        if (IslandCommands.globalFenceTransitionInProgress()
                || AdvancementBatchScope.active()) {
            // A nested Main pump owns this position (an acquiring fence's
            // callbacks, or a re-entered tick()). The next head applies.
            return false;
        }
        Throwable failure = null;
        AdvancementBatchScope.begin();
        try {
            if (tickFunctionsQueued) {
                // First the fence: what a late island still hands over meanwhile belongs to its last tick.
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
        // The window never opened for its caller: close it here, primary first.
        FailStops.<RuntimeException>rethrow(fabrolia$closeTickHeadWindow(failure));
        return false;
    }

    /**
     * Mandatory pair of a {@code true} {@link #beginTickHeadWindow}. Applies work the
     * tick functions routed while the window still holds its fence (never acquiring a
     * new one: islands' later publications wait for the next head), releases the sticky
     * fence, and returns {@code primary} merged with any cleanup failure.
     */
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

    /**
     * HEAD of vanilla {@code PlayerList.remove}, before it saves the player: apply
     * every routed item (FIFO order across players) so no award, reward or revoke of
     * the leaving player lands on an already-saved, detached PlayerAdvancements.
     * Fabrolia's removal wrapper holds the global fence whenever islands are live.
     */
    public static void drainBeforeRemoval(ServerPlayer player) {
        if (ROUTED.isEmpty()) return;
        if (!AdvancementOwnership.quiescentContext()) {
            throw new IllegalStateException("routed advancement work cannot be applied before "
                    + player.getScoreboardName() + " is saved: PlayerList.remove runs without"
                    + " quiescent Main ownership");
        }
        if (AdvancementBatchScope.active()) {
            // Removal reached from inside a drain (a routed reward kicked a player):
            // continue the same FIFO in the enclosing scope.
            drainRouted(false);
            return;
        }
        runInScope(() -> drainRouted(false));
    }

    /**
     * Physical-Main lifecycle progress. Normal drains remain the timing authority;
     * this closes work already retained when the server leaves its final tick (or
     * when region threading was disabled and has no stop-progress callback).
     *
     * <p>The emptiness probe is only an optimization. RegionWorkerPool's shutdown
     * protocol requires a second zero-ledger progress pass, so a publication which
     * becomes visible immediately after this probe is picked up by the next pass.
     */
    public static void drainShutdownPassIfPending() {
        MinecraftServer server = com.axalotl.fabrolia.common.ParallelProcessor.getServer();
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

    /**
     * Healthy server-generation retirement. Nothing here discards simulation work:
     * the FIFO must already be empty after the causal fixed point and the shared
     * executor join. A surviving item is a shutdown failure.
     */
    public static void verifyEmptyAfterShutdown() {
        MinecraftServer server = com.axalotl.fabrolia.common.ParallelProcessor.getServer();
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

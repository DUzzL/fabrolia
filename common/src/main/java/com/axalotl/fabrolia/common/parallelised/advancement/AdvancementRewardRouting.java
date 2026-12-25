package com.axalotl.fabrolia.common.parallelised.advancement;

import com.axalotl.fabrolia.common.regions.FunctionPartition;
import com.axalotl.fabrolia.common.regions.FunctionPlans;
import com.axalotl.fabrolia.common.regions.IslandFunctionScope;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.advancements.CriterionProgress;
import net.minecraft.commands.CacheableFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.players.PlayerList;

import java.util.Optional;

/**
 * Routes global side effects of an advancement award:
 * owner-local reward functions run inline; non-owner-local functions and loot grants route to the
 * fenced Main lane; chat announcements route to physical Main (no fence). While a player has routed
 * work queued, later grants and announcements follow it through the same FIFO.
 */
public final class AdvancementRewardRouting {

    private AdvancementRewardRouting() {}

    private record OwnerLocalCall(CommandFunction<?> function, CommandSourceStack source) {}

    private static final ScopedValue<OwnerLocalCall> OWNER_LOCAL_REWARD = ScopedValue.newInstance();

    /** True only during this router's inline owner-local execution of {@code function} with {@code source}. */
    public static boolean isOwnerLocalReward(CommandFunction<?> function, CommandSourceStack source) {
        if (!OWNER_LOCAL_REWARD.isBound()) return false;
        OwnerLocalCall call = OWNER_LOCAL_REWARD.get();
        return call.function() == function && call.source() == source;
    }

    public static void dispatchRewardFunction(CommandFunction<CommandSourceStack> function,
                                              CommandSourceStack source, Runnable execute) {
        if (AdvancementOwnership.quiescentOutsidePass()) {
            execute.run();
            return;
        }
        ServerPlayer player = source.getPlayer();
        PlayerAdvancements advancements = player == null ? null : player.getAdvancements();
        FunctionPartition ran = player != null && !AdvancementBuffer.hasBacklog(advancements)
                && FunctionPlans.ownerLocal(function.id())
                && AdvancementOwnership.ownsPlayer(player)
                ? IslandFunctionScope.runOwnerLocalReward(source.getServer(), player, function,
                        () -> ScopedValue.where(OWNER_LOCAL_REWARD, new OwnerLocalCall(function, source)).run(execute))
                : null;
        if (ran != null) {
            // Drain rewards queued inside the function unless an outer pass is responsible for them.
            if (ran != IslandFunctionScope.current() && ran.takeOwedRewards()) AdvancementBuffer.applyHere();
            return;
        }
        AdvancementBuffer.publish(new AdvancementBuffer.RoutedReward(advancements, function, source));
        AdvancementBuffer.applyHere();
    }

    static CommandSourceStack rewardSource(ServerPlayer player) {
        return player.createCommandSourceStack().withSuppressedOutput()
                .withPermission(LevelBasedPermissionSet.GAMEMASTER);
    }

    /** Returns true when the whole grant was routed and must not run now. */
    public static boolean routeGrant(AdvancementRewards rewards, ServerPlayer player) {
        if (grantsNothing(rewards) || AdvancementOwnership.quiescentOutsidePass()) return false;
        PlayerAdvancements advancements = player.getAdvancements();
        if (rewards.loot().size() == 0 && !AdvancementBuffer.hasBacklog(advancements)) return false;
        AdvancementBuffer.publish(new AdvancementBuffer.RoutedGrant(advancements, player, rewards));
        AdvancementBuffer.applyHere();
        return true;
    }

    /** Returns true when the announcement was routed to physical Main (always routed inside a function pass). */
    public static boolean routeAnnouncement(PlayerList playerList, Component message, boolean overlay,
                                            ServerPlayer player) {
        if (AdvancementOwnership.quiescentOutsidePass()) return false;
        FunctionPartition functionPass = IslandFunctionScope.current();
        if (functionPass == null && AdvancementOwnership.onPhysicalMain()
                && !AdvancementBuffer.hasBacklog(player.getAdvancements())) {
            return false;
        }
        var announcement = new AdvancementBuffer.RoutedAnnouncement(playerList, message, overlay);
        if (functionPass == null) AdvancementBuffer.publish(announcement);
        else AdvancementBuffer.announceInPass(announcement, functionPass);
        return true;
    }

    /**
     * True when awarding {@code criterion} completes {@code holder} and its rewards need the fenced
     * Main lane. Routing the award whole keeps its listener registered until drain for same-tick refires.
     */
    static boolean completionNeedsFence(PlayerAdvancements advancements, AdvancementHolder holder,
                                        String criterion) {
        Advancement advancement = holder.value();
        if (!rewardsNeedFence(advancement.rewards())) return false;
        AdvancementProgress progress = advancements.getOrStartProgress(holder);
        if (progress.isDone()) return false;
        CriterionProgress granted = progress.getCriterion(criterion);
        if (granted == null || granted.isDone()) return false;
        return advancement.requirements().test(name -> {
            if (name.equals(criterion)) return true;
            CriterionProgress other = progress.getCriterion(name);
            return other != null && other.isDone();
        });
    }

    private static boolean rewardsNeedFence(AdvancementRewards rewards) {
        if (rewards.loot().size() != 0) return true;
        Optional<CacheableFunction> function = rewards.function();
        return function.isPresent() && !FunctionPlans.ownerLocal(function.get().getId());
    }

    private static boolean grantsNothing(AdvancementRewards rewards) {
        return rewards.experience() == 0 && rewards.loot().size() == 0
                && rewards.recipes().isEmpty() && rewards.function().isEmpty();
    }
}

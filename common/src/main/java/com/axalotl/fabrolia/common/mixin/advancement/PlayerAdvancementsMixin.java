package com.axalotl.fabrolia.common.mixin.advancement;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementOwnership;
import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementRewardRouting;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementNode;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.CriterionProgress;
import net.minecraft.network.chat.Component;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ServerAdvancementManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * Contract C1: award, revoke and flushDirty run synchronously on the player's owner
 * thread with vanilla's return value; another mod's call from elsewhere on the server
 * goes through {@link AdvancementOwnership#mutateOnOwner}. The listener/progress monitors
 * keep an off-owner trigger's listener snapshot consistent against the owner's mutations.
 */
@Mixin(PlayerAdvancements.class)
public abstract class PlayerAdvancementsMixin {

    @Shadow private ServerPlayer player;
    @Shadow private boolean isFirstPacket;
    @Shadow @Final private Set<AdvancementHolder> progressChanged;
    @Shadow @Final private Set<AdvancementNode> rootsToUpdate;

    @Shadow public abstract AdvancementProgress getOrStartProgress(AdvancementHolder holder);

    @WrapMethod(method = "registerListeners(Lnet/minecraft/server/ServerAdvancementManager;)V")
    private void fabrolia$lockRegisterAll(ServerAdvancementManager manager, Operation<Void> original) {
        synchronized (this) {
            original.call(manager);
        }
    }

    @WrapMethod(method = "registerListeners(Lnet/minecraft/advancements/AdvancementHolder;)V")
    private void fabrolia$lockRegister(AdvancementHolder holder, Operation<Void> original) {
        synchronized (this) {
            original.call(holder);
        }
    }

    @WrapMethod(method = "unregisterListeners(Lnet/minecraft/advancements/AdvancementHolder;)V")
    private void fabrolia$lockUnregister(AdvancementHolder holder, Operation<Void> original) {
        synchronized (this) {
            original.call(holder);
        }
    }

    /**
     * {@code PlayerPredicate.advancements} reads through this insert-on-miss accessor,
     * also for another player's progress (a vehicle/passenger sub-predicate evaluated
     * by an off-owner producer); the monitor keeps that plain-map insert exclusive.
     */
    @WrapMethod(method = "getOrStartProgress(Lnet/minecraft/advancements/AdvancementHolder;)Lnet/minecraft/advancements/AdvancementProgress;")
    private net.minecraft.advancements.AdvancementProgress fabrolia$lockProgressStart(
            AdvancementHolder holder, Operation<net.minecraft.advancements.AdvancementProgress> original) {
        synchronized (this) {
            return original.call(holder);
        }
    }

    @WrapMethod(method = "clearTriggers()V")
    private void fabrolia$lockClear(Operation<Void> original) {
        synchronized (this) {
            original.call();
        }
    }

    /** Reload clears every listener and progress map: only a quiescent Main may do it. */
    @WrapMethod(method = "reload(Lnet/minecraft/server/ServerAdvancementManager;)V")
    private void fabrolia$quiescentReload(ServerAdvancementManager manager, Operation<Void> original) {
        AdvancementOwnership.runQuiescent("reload", () -> original.call(manager));
    }

    @WrapMethod(method = "flushDirty(Lnet/minecraft/server/level/ServerPlayer;Z)V")
    private void fabrolia$ownerFlush(ServerPlayer player, boolean force, Operation<Void> original) {
        if (!AdvancementOwnership.ownsPlayer(player)
                && !this.isFirstPacket && this.rootsToUpdate.isEmpty() && this.progressChanged.isEmpty()) {
            return; // Nothing to send; the owner's next tick sends what it changes meanwhile.
        }
        AdvancementOwnership.mutateOnOwner("flushDirty", player, force, () -> {
            original.call(player, force);
            return true;
        });
    }

    @WrapMethod(method = "award(Lnet/minecraft/advancements/AdvancementHolder;Ljava/lang/String;)Z")
    private boolean fabrolia$ownerAward(AdvancementHolder holder, String criterion, Operation<Boolean> original) {
        // Mods repeat the same award every tick; without a change it needs no owner.
        if (!AdvancementOwnership.ownsPlayer(this.player) && fabrolia$isCriterion(holder, criterion, true)) {
            return false;
        }
        return AdvancementOwnership.mutateOnOwner("award", this.player, holder.id(),
                () -> original.call(holder, criterion));
    }

    @WrapMethod(method = "revoke(Lnet/minecraft/advancements/AdvancementHolder;Ljava/lang/String;)Z")
    private boolean fabrolia$ownerRevoke(AdvancementHolder holder, String criterion, Operation<Boolean> original) {
        if (!AdvancementOwnership.ownsPlayer(this.player) && fabrolia$isCriterion(holder, criterion, false)) {
            return false;
        }
        return AdvancementOwnership.mutateOnOwner("revoke", this.player, holder.id(),
                () -> original.call(holder, criterion));
    }

    @Unique
    private boolean fabrolia$isCriterion(AdvancementHolder holder, String criterion, boolean done) {
        CriterionProgress progress = this.getOrStartProgress(holder).getCriterion(criterion);
        return progress == null || progress.isDone() == done;
    }

    /** The completion announcement in {@code award}: Main owns the player list. */
    @WrapOperation(
            method = "lambda$award$0(Lnet/minecraft/advancements/AdvancementHolder;Lnet/minecraft/advancements/DisplayInfo;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/players/PlayerList;broadcastSystemMessage(Lnet/minecraft/network/chat/Component;Z)V"),
            require = 1, allow = 1)
    private void fabrolia$routeAnnouncement(PlayerList playerList, Component message, boolean overlay,
                                            Operation<Void> original) {
        if (!AdvancementRewardRouting.routeAnnouncement(playerList, message, overlay, this.player)) {
            original.call(playerList, message, overlay);
        }
    }
}

package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.CommandState;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/**
 * Design 12: every access to a holder's score map takes the read side of {@link CommandState}, so
 * an inline command-state command (write side) never changes a map another thread is reading or
 * writing. This covers every caller, Fabrolia's and vanilla's alike: criteria writes of players,
 * owner-local function reads, loot score providers and conditions, score text components (signs,
 * books), the join scoreboard sync. Readers share; the per-holder maps they write are disjoint
 * (criteria writers write their own player's holder, which inline commands never name).
 *
 * <p>Exception: a single score read on the thread that owns an ordinary all-island fence
 * ({@link IslandCommands#exclusiveFenceHeld}) takes no lock. That fence already excludes every
 * writer, and a selector's score predicate makes this read once per candidate.
 */
@Mixin(Scoreboard.class)
public abstract class ScoreboardCommandStateMixin {

    @Shadow @Final
    private Reference2ObjectMap<ObjectiveCriteria, List<Objective>> objectivesByCriteria;

    @WrapMethod(method = "forAllObjectives")
    private void fabrolia$criteriaWriteReadsCommandState(ObjectiveCriteria criteria, ScoreHolder holder,
                                                          Consumer<ScoreAccess> consumer,
                                                          Operation<Void> original) {
        // Most criteria writes (stats every tick) have no objective: no lock for them.
        List<Objective> objectives = this.objectivesByCriteria.get(criteria);
        if (objectives == null || objectives.isEmpty()) {
            original.call(criteria, holder, consumer);
            return;
        }
        CommandState.read(() -> {
            original.call(criteria, holder, consumer);
        });
    }

    @WrapMethod(method = "getOrCreatePlayerScore(Lnet/minecraft/world/scores/ScoreHolder;"
            + "Lnet/minecraft/world/scores/Objective;Z)Lnet/minecraft/world/scores/ScoreAccess;")
    private ScoreAccess fabrolia$scoreAccessReadsCommandState(ScoreHolder holder, Objective objective,
                                                              boolean forceWritable,
                                                              Operation<ScoreAccess> original) {
        return CommandState.readValue(() -> original.call(holder, objective, forceWritable));
    }

    @WrapMethod(method = "getPlayerScoreInfo")
    private ReadOnlyScoreInfo fabrolia$scoreInfoReadsCommandState(ScoreHolder holder, Objective objective,
                                                                  Operation<ReadOnlyScoreInfo> original) {
        if (IslandCommands.exclusiveFenceHeld()) return original.call(holder, objective);
        return CommandState.readValue(() -> original.call(holder, objective));
    }

    @WrapMethod(method = "listPlayerScores(Lnet/minecraft/world/scores/Objective;)Ljava/util/Collection;")
    private Collection<PlayerScoreEntry> fabrolia$objectiveListReadsCommandState(
            Objective objective, Operation<Collection<PlayerScoreEntry>> original) {
        return CommandState.readValue(() -> original.call(objective));
    }

    @WrapMethod(method = "listPlayerScores(Lnet/minecraft/world/scores/ScoreHolder;)"
            + "Lit/unimi/dsi/fastutil/objects/Object2IntMap;")
    private Object2IntMap<Objective> fabrolia$holderListReadsCommandState(
            ScoreHolder holder, Operation<Object2IntMap<Objective>> original) {
        return CommandState.readValue(() -> original.call(holder));
    }

    @WrapMethod(method = "resetSinglePlayerScore")
    private void fabrolia$resetSingleReadsCommandState(ScoreHolder holder, Objective objective,
                                                       Operation<Void> original) {
        CommandState.read(() -> {
            original.call(holder, objective);
        });
    }

    @WrapMethod(method = "resetAllPlayerScores")
    private void fabrolia$resetAllReadsCommandState(ScoreHolder holder, Operation<Void> original) {
        CommandState.read(() -> {
            original.call(holder);
        });
    }
}

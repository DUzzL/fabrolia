package com.axalotl.fabrolia.common.mixin.crowd.passive;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ai.goal.LlamaFollowCaravanGoal;
import net.minecraft.world.entity.animal.equine.Llama;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import static com.axalotl.fabrolia.common.regions.crowd.CrowdPassive.CARAVAN_MEMBERSHIP;

@Mixin(LlamaFollowCaravanGoal.class)
abstract class CrowdLlamaCaravanMixin {
    // canUse links two live llamas before returning; canContinue traverses the live
    // chain. Take the link monitor only after quiescing this island's helpers.
    @WrapMethod(method = {"canUse", "canContinueToUse"})
    private boolean fabrolia$caravanCheck(Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> fabrolia$checkLinks(original))
                : fabrolia$checkLinks(original);
    }

    @Unique
    private static boolean fabrolia$checkLinks(Operation<Boolean> original) {
        synchronized (CARAVAN_MEMBERSHIP) {
            return original.call();
        }
    }

    @WrapMethod(method = {"stop", "tick"})
    private void fabrolia$caravanChange(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(original::call);
        else original.call();
    }
}

@Mixin(Llama.class)
abstract class CrowdLlamaCaravanStateMixin {
    @WrapMethod(method = {"inCaravan", "hasCaravanTail"})
    private boolean fabrolia$linked(Operation<Boolean> original) {
        synchronized (CARAVAN_MEMBERSHIP) {
            return original.call();
        }
    }

    @WrapMethod(method = "getCaravanHead")
    private Llama fabrolia$head(Operation<Llama> original) {
        synchronized (CARAVAN_MEMBERSHIP) {
            return original.call();
        }
    }

    @WrapMethod(method = "joinCaravan")
    private void fabrolia$join(Llama head, Operation<Void> original) {
        synchronized (CARAVAN_MEMBERSHIP) {
            original.call(head);
        }
    }

    @WrapMethod(method = "leaveCaravan")
    private void fabrolia$leave(Operation<Void> original) {
        synchronized (CARAVAN_MEMBERSHIP) {
            original.call();
        }
    }
}

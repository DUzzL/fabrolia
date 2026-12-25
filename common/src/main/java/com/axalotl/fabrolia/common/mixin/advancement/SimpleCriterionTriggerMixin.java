package com.axalotl.fabrolia.common.mixin.advancement;

import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementBuffer;
import com.axalotl.fabrolia.common.regions.FailStops;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Predicate;

/**
 * Routes {@code SimpleCriterionTrigger.trigger} through {@link AdvancementBuffer#trigger}.
 * Also inlines Vanish's skip-check via class-init {@link MethodHandle}s so Vanish's own
 * {@code @WrapMethod} mixin can be cancelled via {@code MixinCanceller}, avoiding a second
 * wrap layer on this hot path.
 */
@Mixin(SimpleCriterionTrigger.class)
public abstract class SimpleCriterionTriggerMixin {

    @Unique private static final MethodHandle fabrolia$VANISH_IS_VANISHED;
    @Unique private static final MethodHandle fabrolia$VANISH_CONFIG_ADV_FLAG;
    @Unique private static final MethodHandle fabrolia$VANISH_CONFIG_SPEC_FLAG;

    static {
        MethodHandle isVan = null, advFlag = null, specFlag = null;
        Class<?> api = null;
        try {
            api = Class.forName("me.drex.vanish.api.VanishAPI");
        } catch (ClassNotFoundException absent) {
            // Optional mod not installed.
        }
        if (api != null) {
            try {
                isVan = MethodHandles.lookup().findStatic(
                        api, "isVanished", MethodType.methodType(boolean.class, Entity.class));
                Class<?> mgr = Class.forName("me.drex.vanish.config.ConfigManager");
                Class<?> cfg = Class.forName("me.drex.vanish.config.VanishConfig");
                Class<?> inter = Class.forName("me.drex.vanish.config.VanishConfig$Interaction");
                MethodHandle vanishCall = MethodHandles.lookup().findStatic(mgr, "vanish", MethodType.methodType(cfg));
                MethodHandle interactionGetter = MethodHandles.lookup().findGetter(cfg, "interaction", inter);
                MethodHandle advGetter = MethodHandles.lookup().findGetter(inter, "advancementProgress", boolean.class);
                MethodHandle specGetter = MethodHandles.lookup().findGetter(inter, "spectatorAdvancementProgress", boolean.class);
                advFlag = MethodHandles.filterReturnValue(
                        MethodHandles.filterReturnValue(vanishCall, interactionGetter), advGetter);
                specFlag = MethodHandles.filterReturnValue(
                        MethodHandles.filterReturnValue(vanishCall, interactionGetter), specGetter);
            } catch (Throwable linkageFailure) {
                // Vanish's own mixin is cancelled; an incompatible API has no fallback.
                FailStops.<RuntimeException>rethrow(linkageFailure);
            }
        }
        fabrolia$VANISH_IS_VANISHED = isVan;
        fabrolia$VANISH_CONFIG_ADV_FLAG = advFlag;
        fabrolia$VANISH_CONFIG_SPEC_FLAG = specFlag;
    }

    @WrapMethod(method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Ljava/util/function/Predicate;)V")
    private void fabrolia$triggerOnOwner(ServerPlayer player, Predicate<?> predicate, Operation<Void> original) {
        if (fabrolia$VANISH_IS_VANISHED != null) {
            try {
                if ((boolean) fabrolia$VANISH_CONFIG_ADV_FLAG.invokeExact()
                        && (boolean) fabrolia$VANISH_IS_VANISHED.invokeExact((Entity) player)) {
                    return;
                }
                if ((boolean) fabrolia$VANISH_CONFIG_SPEC_FLAG.invokeExact() && player.isSpectator()) {
                    return;
                }
            } catch (Throwable failure) {
                // Never turn a failed Vanish check into an award.
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        CriterionTrigger<?> selfTrigger = (CriterionTrigger) (Object) this;
        AdvancementBuffer.trigger(player, predicate, selfTrigger);
    }
}

package com.axalotl.fabrolia.common.mixin.commands;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.crowd.EntityTypePages;
import com.axalotl.fabrolia.common.utils.SelectorAbsence;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.Predicate;

/** Skips or narrows the entity scan of a selector that cannot match ({@link SelectorAbsence}). */
@Mixin(EntitySelector.class)
public abstract class EntitySelectorScanMixin {

    @Shadow
    @Final
    private List<Predicate<Entity>> contextFreePredicates;

    @Shadow @Final private static EntityTypeTest<Entity, ?> ANY_TYPE;

    @Inject(method = "addEntities", at = @At("HEAD"), cancellable = true)
    private void fabrolia$skipImpossibleScan(List<Entity> result, ServerLevel level, AABB box,
                                             Predicate<Entity> predicate, CallbackInfo ci) {
        if (SelectorAbsence.matchesNothing(this.contextFreePredicates,
                box == null && IslandCommands.exclusiveFenceHeld() ? level.getServer().getScoreboard() : null)) {
            ci.cancel();
        }
    }

    @ModifyArg(method = "addEntities", require = 0, allow = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;getEntities("
                    + "Lnet/minecraft/world/level/entity/EntityTypeTest;Ljava/util/function/Predicate;"
                    + "Ljava/util/List;I)V"), index = 0)
    private EntityTypeTest<Entity, ?> fabrolia$narrowByTypeTag(EntityTypeTest<Entity, ?> test) {
        if (test != ANY_TYPE) return test;
        TagKey<EntityType<?>> tag = SelectorAbsence.requiredTypes(this.contextFreePredicates);
        return tag == null ? test : new EntityTypePages.TaggedTypes<>(test, tag);
    }
}

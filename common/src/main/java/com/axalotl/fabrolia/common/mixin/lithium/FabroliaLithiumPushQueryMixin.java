package com.axalotl.fabrolia.common.mixin.lithium;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.caffeinemc.mods.lithium.common.entity.pushable.EntityPushablePredicate;
import net.caffeinemc.mods.lithium.common.entity.pushable.PushableEntityClassGroup;
import net.caffeinemc.mods.lithium.common.world.WorldHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;

import java.util.List;

/**
 * Boats and minecarts ask Lithium for push candidates directly, which starts a masked list in the
 * section: a second member list with an order of its own. On a server they read the ordered
 * class-group snapshot instead, like living entities do through {@link LithiumServerLevel}.
 */
@Mixin(value = WorldHelper.class, remap = false)
public abstract class FabroliaLithiumPushQueryMixin {

    @WrapMethod(method = "getPushableEntities")
    private static List<Entity> fabrolia$orderedCandidates(
            Level level, EntitySectionStorage<Entity> sections, Entity pusher, AABB box,
            EntityPushablePredicate<? super Entity> pushable, Operation<List<Entity>> original) {
        if (!(level instanceof ServerLevel)) return original.call(level, sections, pusher, box, pushable);
        return WorldHelper.getEntitiesOfEntityGroupWithoutDragonPieces(
                sections, pusher, PushableEntityClassGroup.MAYBE_PUSHABLE, box, pushable);
    }
}

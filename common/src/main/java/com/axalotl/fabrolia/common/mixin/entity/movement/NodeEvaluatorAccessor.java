package com.axalotl.fabrolia.common.mixin.entity.movement;

import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(NodeEvaluator.class)
public interface NodeEvaluatorAccessor {
    @Accessor("mob") Mob fabrolia$mob();
    @Accessor("entityWidth") int fabrolia$width();
    @Accessor("entityHeight") int fabrolia$height();
    @Accessor("entityDepth") int fabrolia$depth();
    @Accessor("currentContext") PathfindingContext fabrolia$context();
    @Invoker("getNode") Node fabrolia$node(int x, int y, int z);
}

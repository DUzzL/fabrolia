package com.axalotl.fabrolia.common.mixin.collective;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.ArrayDeque;
import java.util.List;
import java.util.WeakHashMap;

/**
 * Collective's death-drop capture, per thread (production crash 2026-11-13 14:25:
 * {@code ArrayIndexOutOfBoundsException} in {@code ArrayList.add} from
 * {@code CollectiveFabricEvents.onEntityAddedToLevel}, reached from a piston drop on
 * an island worker).
 *
 * <p>Collective (Fabric) rebuilds the loader's living-drops event from two STATIC
 * collections: {@code dropAllDeathLoot} pushes the dying entity on
 * {@code livingEntitiesDroppingLoot} at HEAD and pops it at TAIL, and a RETURN hook on
 * {@code ServerLevel.addEntity} files every item entity added in between under the
 * entity on top of that stack in {@code capturedDeathDrops}. Neither collection is
 * thread-safe, and the stack is process-wide: while a mob died on one island, an item
 * added by any other island or by Main was appended to that mob's list from a second
 * thread (the crash), and was reported to Collective's listeners as that mob's loot.
 *
 * <p>Single-threaded Collective captures exactly the item entities added inside the
 * running {@code dropAllDeathLoot} call. That call and the adds it makes run on one
 * thread (Fabrolia adds entities inline on the thread that spawns them), so per-thread
 * collections keep that meaning. A lock would not: it would stop the crash and keep
 * the foreign drops in the list.
 *
 * <p>The three methods are the only readers of the two fields in Collective 8.86
 * ({@code CollectiveDeathDropCaptureMixinTest} checks that against the jar). The exact
 * counts make a Collective whose three methods read the fields a different number of
 * times fail when the class first loads (the first entity add), instead of running
 * half on the shared and half on the per-thread state. A read added in another method
 * is not redirected and not detected here: re-audit the class on a Collective update.
 */
@Pseudo
@Mixin(targets = "com.natamus.collective.fabric.events.CollectiveFabricEvents", remap = false)
public abstract class CollectiveDeathDropCaptureMixin {

    @Unique
    private static final ThreadLocal<ArrayDeque<LivingEntity>> fabrolia$droppingLoot =
            ThreadLocal.withInitial(ArrayDeque::new);

    @Unique
    private static final ThreadLocal<WeakHashMap<LivingEntity, List<ItemEntity>>> fabrolia$capturedDrops =
            ThreadLocal.withInitial(WeakHashMap::new);

    @Redirect(method = {
            "onLivingEntityStartsDroppingLoot(Lnet/minecraft/world/entity/LivingEntity;)V",
            "onLivingEntityStopsDroppingLoot(Lnet/minecraft/world/entity/LivingEntity;)Ljava/util/List;",
            "onEntityAddedToLevel(Lnet/minecraft/world/entity/Entity;)V"},
            at = @At(value = "FIELD",
                    target = "Lcom/natamus/collective/fabric/events/CollectiveFabricEvents;"
                            + "livingEntitiesDroppingLoot:Ljava/util/ArrayDeque;",
                    opcode = Opcodes.GETSTATIC, remap = false),
            require = 3, allow = 3, remap = false)
    private static ArrayDeque<LivingEntity> fabrolia$threadDroppingLoot() {
        return fabrolia$droppingLoot.get();
    }

    @Redirect(method = {
            "onLivingEntityStartsDroppingLoot(Lnet/minecraft/world/entity/LivingEntity;)V",
            "onLivingEntityStopsDroppingLoot(Lnet/minecraft/world/entity/LivingEntity;)Ljava/util/List;",
            "onEntityAddedToLevel(Lnet/minecraft/world/entity/Entity;)V"},
            at = @At(value = "FIELD",
                    target = "Lcom/natamus/collective/fabric/events/CollectiveFabricEvents;"
                            + "capturedDeathDrops:Ljava/util/WeakHashMap;",
                    opcode = Opcodes.GETSTATIC, remap = false),
            require = 3, allow = 3, remap = false)
    private static WeakHashMap<LivingEntity, List<ItemEntity>> fabrolia$threadCapturedDrops() {
        return fabrolia$capturedDrops.get();
    }
}

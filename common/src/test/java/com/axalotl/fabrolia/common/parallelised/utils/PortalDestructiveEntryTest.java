package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.utils.SyncItemPickup.PortalReservation;
import com.axalotl.fabrolia.common.mixin.entity.ArrowPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.ContainerVehiclePortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.HitPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.LeashPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.LivingDamageOverridePortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.LivingPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.MobConversionPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.ProjectileTargetPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.TntVehiclePortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.VehiclePortalReservationMixin;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.item.Item;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.method;

/** Invokes real mixin entry guards; no transformed world or vanilla drop engine is claimed. */
class PortalDestructiveEntryTest {
    private static final ThreadLocal<Object> resolver = new ThreadLocal<>();

    @Test
    void pendingVehicleCannotRepeatDamageOrDirectDropsBeforeExactResolution() throws Exception {
        Vehicle source = new Vehicle();
        AtomicInteger effects = new AtomicInteger();
        Method damage = method(VehiclePortalReservationMixin.class, "fabrolia$guardPortalDamage",
                ServerLevel.class, DamageSource.class, float.class, Operation.class);
        Method drops = method(VehiclePortalReservationMixin.class, "fabrolia$guardPortalDrop",
                ServerLevel.class, Item.class, Operation.class);
        Operation<Boolean> destructiveDamage = args -> { effects.incrementAndGet(); return true; };
        Operation<Void> destructiveDrop = args -> { effects.incrementAndGet(); return null; };

        assertTrue((boolean) damage.invoke(source, null, null, 100F, destructiveDamage));
        assertTrue((boolean) damage.invoke(source, null, null, 100F, destructiveDamage));
        drops.invoke(source, null, null, destructiveDrop);
        assertEquals(0, effects.get(), "removal-only suppression permits destructive body effects");

        resolver.set(new Object());
        try {
            drops.invoke(source, null, null, destructiveDrop);
            assertEquals(0, effects.get(), "a neighbouring resolver cannot borrow this source");
        } finally {
            resolver.remove();
        }
        resolver.set(source);
        try {
            drops.invoke(source, null, null, destructiveDrop);
            assertEquals(1, effects.get(), "the exact transfer body must remain authorized");
        } finally {
            resolver.remove();
        }
        drops.invoke(source, null, null, destructiveDrop);
        assertEquals(1, effects.get(), "resolver exit must revoke destructive authority");
    }

    @Test
    void containerOverrideCannotDropInventoryWhileTransferIsQueued() throws Exception {
        Container source = new Container();
        AtomicInteger inventoryDrops = new AtomicInteger();
        Method destroy = method(ContainerVehiclePortalReservationMixin.class,
                "fabrolia$guardPortalInventoryDrops", ServerLevel.class, DamageSource.class, Operation.class);
        Operation<Void> body = args -> { inventoryDrops.incrementAndGet(); return null; };
        destroy.invoke(source, null, null, body);
        destroy.invoke(source, null, null, body);
        assertEquals(0, inventoryDrops.get());

        source.pending = false;
        destroy.invoke(source, null, null, body);
        assertEquals(1, inventoryDrops.get(), "reservation release must restore normal gameplay");
    }

    @Test
    void tntPreSuperDamageAndDirectExplosionCannotEnterWhilePending() throws Exception {
        Tnt source = new Tnt();
        AtomicInteger explosions = new AtomicInteger();
        Method damage = method(TntVehiclePortalReservationMixin.class, "fabrolia$guardPortalDamage",
                ServerLevel.class, DamageSource.class, float.class, Operation.class);
        Method explode = method(TntVehiclePortalReservationMixin.class, "fabrolia$guardPortalExplosion",
                DamageSource.class, double.class, Operation.class);
        Operation<Boolean> burningArrow = args -> { explosions.incrementAndGet(); return true; };
        Operation<Void> explosion = args -> { explosions.incrementAndGet(); return null; };
        damage.invoke(source, null, null, 100F, burningArrow);
        explode.invoke(source, null, 100D, explosion);
        assertEquals(0, explosions.get(), "base VehicleEntity guards are too late for TNT effects");
        source.pending = false;
        explode.invoke(source, null, 100D, explosion);
        assertEquals(1, explosions.get());
    }

    /** Bucket, shears and lightning make a second mob of the source before they discard it. */
    @Test
    void aReplacementIsNeverMadeOfAPendingMob() throws Exception {
        Converting source = new Converting();
        AtomicInteger bodies = new AtomicInteger();
        Method convert = method(MobConversionPortalReservationMixin.class, "fabrolia$departedMobDoesNotConvert",
                EntityType.class, ConversionParams.class, EntitySpawnReason.class,
                ConversionParams.AfterConversion.class, Operation.class);
        Operation<Object> body = args -> { bodies.incrementAndGet(); return null; };
        assertNull(convert.invoke(source, null, null, null, null, body));
        assertEquals(0, bodies.get());
        source.pending = false;
        convert.invoke(source, null, null, null, null, body);
        assertEquals(1, bodies.get(), "a mob without a transfer converts");

        String clicks = TestSources.commonSource("mixin/entity/PlayerTargetPortalReservationMixin.java");
        for (String entry : List.of("@WrapMethod(method = \"interactOn\")", "@WrapMethod(method = \"attack\")",
                "@WrapMethod(method = \"touch\")")) {
            int at = clicks.indexOf(entry);
            int body0 = clicks.indexOf(") {", at);
            assertTrue(at >= 0 && clicks.startsWith(
                    "if (NetherPortalTransfers.isSourceMutationBlocked(entity)) return",
                    clicks.indexOf("if (", body0)), entry);
        }
        String mixins = TestSources.resourceOrThrow("fabrolia.common.mixins.json");
        assertTrue(mixins.contains("\"entity.PlayerTargetPortalReservationMixin\"")
                && mixins.contains("\"entity.MobConversionPortalReservationMixin\""));
    }

    /** A Loyalty trident that turned back inside the portal: the owner got a copy, and it still arrived over there. */
    @Test
    void aPendingTridentIsNotPickedUp() throws Exception {
        Trident source = new Trident();
        AtomicInteger pickups = new AtomicInteger();
        Method touch = method(ArrowPortalReservationMixin.class, "fabrolia$departedArrowIsGone",
                net.minecraft.world.entity.player.Player.class, Operation.class);
        Operation<Object> body = args -> { pickups.incrementAndGet(); return null; };
        touch.invoke(source, null, body);
        assertEquals(0, pickups.get());
        source.pending = false;
        touch.invoke(source, null, body);
        assertEquals(1, pickups.get());
        assertTrue(TestSources.resourceOrThrow("fabrolia.common.mixins.json")
                .contains("\"entity.ArrowPortalReservationMixin\""));

        // The trident's own method asks for the owner and leaves the rest to the one that is wrapped.
        var trident = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(
                "net/minecraft/world/entity/projectile/arrow/ThrownTrident");
        var own = trident.methods.stream().filter(m -> m.name.equals("playerTouch")).findFirst().orElseThrow();
        assertEquals(1L, java.util.stream.StreamSupport.stream(own.instructions.spliterator(), false)
                .filter(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && call.owner.equals("net/minecraft/world/entity/projectile/arrow/AbstractArrow")
                        && call.name.equals("playerTouch")).count());
        assertEquals(0L, java.util.stream.StreamSupport.stream(own.instructions.spliterator(), false)
                .filter(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && call.name.equals("tryPickup")).count());
    }

    /** An End crystal that was hit in the tick of its crossing exploded and still arrived over there. */
    @Test
    void aHitOnAPendingCrystalHasNoEffect() throws Exception {
        Crystal source = new Crystal();
        AtomicInteger blasts = new AtomicInteger();
        Method damage = method(HitPortalReservationMixin.class, "fabrolia$guardReservedDamage",
                ServerLevel.class, DamageSource.class, float.class, Operation.class);
        Operation<Boolean> body = args -> { blasts.incrementAndGet(); return true; };
        assertFalse((boolean) damage.invoke(source, null, null, 1F, body), "as if nothing was there to hit");
        assertEquals(0, blasts.get());
        source.pending = false;
        assertTrue((boolean) damage.invoke(source, null, null, 1F, body));
        assertEquals(1, blasts.get());
        assertTrue(TestSources.resourceOrThrow("fabrolia.common.mixins.json")
                .contains("\"entity.HitPortalReservationMixin\""));
    }

    /** An arrow bounced off a mob that had already gone, and never followed it through the portal. */
    @Test
    void aProjectileFliesPastAPendingEntity() throws Exception {
        Target source = new Target();
        Method aim = method(ProjectileTargetPortalReservationMixin.class, "fabrolia$departedEntityIsNoTarget",
                Operation.class);
        Operation<Boolean> body = args -> true;
        assertFalse((boolean) aim.invoke(source, body));
        source.pending = false;
        assertTrue((boolean) aim.invoke(source, body));
        Operation<Boolean> marker = args -> false;
        assertFalse((boolean) aim.invoke(source, marker), "vanilla's own no stays a no");
        assertTrue(TestSources.resourceOrThrow("fabrolia.common.mixins.json")
                .contains("\"entity.ProjectileTargetPortalReservationMixin\""));

        // Every projectile's own rule and the spear's ask the wrapped method.
        for (String[] caller : new String[][]{{"net/minecraft/world/entity/projectile/Projectile", "canHitEntity"},
                {"net/minecraft/world/item/component/PiercingWeapon", "canHitEntity"}}) {
            var rule = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(caller[0]).methods.stream()
                    .filter(m -> m.name.equals(caller[1])).findFirst().orElseThrow();
            assertEquals(1L, java.util.stream.StreamSupport.stream(rule.instructions.spliterator(), false)
                    .filter(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode call
                            && call.name.equals("canBeHitByProjectile")).count(), caller[0]);
        }
    }

    /** A click on a fence could tie a mob there that had already gone. */
    @Test
    @SuppressWarnings("unchecked")
    void aPendingMobIsNotFoundByItsLeash() throws Exception {
        Leashed source = new Leashed();
        Method search = method(LeashPortalReservationMixin.class, "fabrolia$departedMobIsNotFound",
                java.util.function.Predicate.class);
        var mine = (java.util.function.Predicate<Leashable>) search.invoke(null,
                (java.util.function.Predicate<Leashable>) mob -> true);
        assertFalse(mine.test(source));
        source.pending = false;
        assertTrue(mine.test(source));
        var other = (java.util.function.Predicate<Leashable>) search.invoke(null,
                (java.util.function.Predicate<Leashable>) mob -> false);
        assertFalse(other.test(source));
        assertTrue(TestSources.resourceOrThrow("fabrolia.common.mixins.json")
                .contains("\"entity.LeashPortalReservationMixin\""));

        // Fence, knot, shears and a sneaking click all come through the wrapped search.
        var leash = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass("net/minecraft/world/entity/Leashable");
        assertEquals(List.of("(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/phys/Vec3;"
                        + "Ljava/util/function/Predicate;)Ljava/util/List;"),
                leash.methods.stream().filter(m -> java.util.stream.StreamSupport
                        .stream(m.instructions.spliterator(), false)
                        .anyMatch(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode call
                                && call.name.equals("getEntitiesOfClass"))).map(m -> m.desc).toList());
    }

    /** The leash broke in the tick of the crossing; in vanilla it holds again when the player follows. */
    @Test
    void theTickOfTheCrossingLeavesTheLeashAlone() throws Exception {
        String entity = TestSources.commonSource("mixin/entity/EntityMixin.java");
        int hook = entity.indexOf("fabrolia$departedMobTakesItsLeashAlong(ServerLevel level, Entity mob)");
        assertTrue(hook > 0 && entity.startsWith("return !fabrolia$portalPending;", entity.indexOf("return ", hook)));
        assertTrue(entity.lastIndexOf("Lnet/minecraft/world/entity/Leashable;tickLeash(", hook) > 0);

        // Vanilla ticks a leash in one place, and it breaks one whose mob counts as removed.
        var base = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass("net/minecraft/world/entity/Entity");
        assertEquals(List.of("baseTick"), base.methods.stream().filter(m -> java.util.stream.StreamSupport
                .stream(m.instructions.spliterator(), false)
                .anyMatch(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && call.name.equals("tickLeash"))).map(m -> m.name).toList());
    }

    /** A new vanilla entity whose damage does something of its own needs a guard, or a reason here. */
    @Test
    void fireAndEffectsGoOnAtTheCopy() throws Exception {
        String entity = TestSources.commonSource("mixin/entity/EntityMixin.java");
        int hook = entity.indexOf("fabrolia$departedEntityTakesItsFireAlong(Entity self, int ticks)");
        assertTrue(hook > 0 && entity.startsWith("return !fabrolia$portalPending || self instanceof ServerPlayer;",
                entity.indexOf("return ", hook)));
        String living = TestSources.commonSource("mixin/entity/LivingEntityMixin.java");
        int effects = living.indexOf("private void tickStatusEffects(Operation<Void> original)");
        int skip = living.indexOf("mob.fabrolia$isPortalPending()", effects);
        assertTrue(effects > 0 && skip > effects && skip < living.indexOf("fabrolia$tickEffectsLocked(", effects));

        // Vanilla counts the fire down once per tick, right after the portal, and the effects at the end.
        var base = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass("net/minecraft/world/entity/Entity")
                .methods.stream().filter(m -> m.name.equals("baseTick")).findFirst().orElseThrow();
        List<String> calls = java.util.stream.StreamSupport.stream(base.instructions.spliterator(), false)
                .filter(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode)
                .map(i -> ((org.objectweb.asm.tree.MethodInsnNode) i).name)
                .filter(List.of("handlePortal", "setRemainingFireTicks")::contains).toList();
        assertEquals(List.of("handlePortal", "setRemainingFireTicks"), calls);
    }

    /** A potion that breaks later in the tick of the crossing: in vanilla nobody is there any more. */
    @Test
    void potionsWaterAndLavaMissWhoeverHasLeft() throws Exception {
        String mixins = TestSources.resourceOrThrow("fabrolia.common.mixins.json");
        for (String name : List.of("PotionTargetPortalReservationMixin", "ThrownPotionPortalReservationMixin")) {
            assertTrue(mixins.contains("\"entity." + name + "\""));
            assertTrue(TestSources.commonSource("mixin/entity/" + name + ".java")
                    .contains("!NetherPortalTransfers.isSourceMutationBlocked("), name);
        }
        String potions = "net/minecraft/world/entity/projectile/throwableitemprojectile/";
        assertTrue(calls(potions + "ThrownSplashPotion", "onHitAsPotion").contains("isAffectedByPotions"));
        assertTrue(calls("net/minecraft/world/entity/AreaEffectCloud", "serverTick").contains("isAffectedByPotions"));
        List<String> water = calls(potions + "AbstractThrownPotion", "affectEntitiesAround");
        assertEquals(2, water.stream().filter("getEntitiesOfClass"::equals).count(), "the hook filters both searches");
        assertTrue(water.contains("extinguishFire") && water.contains("rehydrate"));

        List<String> cart = calls("net/minecraft/world/entity/vehicle/minecart/AbstractMinecart", "tick");
        assertTrue(cart.indexOf("lavaIgnite") > cart.indexOf("handlePortal"));
        assertTrue(TestSources.commonSource("mixin/entity/AbstractMinecartPortalFreezeMixin.java")
                .contains("AbstractMinecart;lavaIgnite()V"));
    }

    private static List<String> calls(String type, String method) throws Exception {
        return calls(com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(type).methods.stream()
                .filter(m -> m.name.equals(method) && (m.access & org.objectweb.asm.Opcodes.ACC_BRIDGE) == 0)
                .findFirst().orElseThrow());
    }

    @Test
    void airLifeAndSpawnerDelayGoOnAtTheCopy() throws Exception {
        String entity = TestSources.commonSource("mixin/entity/EntityMixin.java");
        int air = entity.indexOf("fabrolia$departedEntityTakesItsAirAlong(int supply");
        int kept = entity.indexOf("NetherPortalTransfers.hasDepartedThisTick(this)) return;", air);
        assertTrue(air > 0 && kept > air && kept < entity.indexOf("original.call(supply)", air));

        // Whoever dries out on land gets the full air back while it does not count as alive.
        for (String type : List.of("animal/fish/WaterAnimal", "animal/AgeableWaterCreature", "animal/axolotl/Axolotl",
                "animal/nautilus/Nautilus")) {
            var refill = com.axalotl.fabrolia.common.testsupport.TestAsm.readClass("net/minecraft/world/entity/" + type)
                    .methods.stream().filter(m -> m.name.equals("handleAirSupply")).findFirst().orElseThrow();
            List<String> calls = calls(refill);
            assertTrue(calls.contains("isAlive") && calls.contains("setAirSupply"), type);
        }

        String mixins = TestSources.resourceOrThrow("fabrolia.common.mixins.json");
        for (String name : List.of("VexPortalReservationMixin", "MinecartSpawnerPortalReservationMixin")) {
            assertTrue(mixins.contains("\"entity." + name + "\""));
            assertTrue(TestSources.commonSource("mixin/entity/" + name + ".java")
                    .contains("!NetherPortalTransfers.hasDepartedThisTick(this)"));
        }
        var cart = com.axalotl.fabrolia.common.testsupport.TestAsm
                .readClass("net/minecraft/world/entity/vehicle/minecart/MinecartSpawner")
                .methods.stream().filter(m -> m.name.equals("tick")).findFirst().orElseThrow();
        assertEquals(List.of("tick", "run"), calls(cart));
    }

    private static List<String> calls(org.objectweb.asm.tree.MethodNode method) {
        return java.util.stream.StreamSupport.stream(method.instructions.spliterator(), false)
                .filter(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode)
                .map(i -> ((org.objectweb.asm.tree.MethodInsnNode) i).name).toList();
    }

    @Test
    void everyVanillaDamageMethodIsGuardedOrHarmless() throws Exception {
        java.util.Set<String> guarded = new java.util.TreeSet<>();
        for (Class<?> mixin : List.of(HitPortalReservationMixin.class, LivingPortalReservationMixin.class,
                LivingDamageOverridePortalReservationMixin.class, VehiclePortalReservationMixin.class,
                TntVehiclePortalReservationMixin.class, com.axalotl.fabrolia.common.mixin.entity.ItemEntityMixin.class,
                com.axalotl.fabrolia.common.mixin.server.ServerPlayerMixin.class)) {
            for (var annotation : com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(mixin).invisibleAnnotations) {
                if (!annotation.desc.endsWith("/Mixin;")) continue;
                for (Object target : (List<?>) annotation.values.get(annotation.values.indexOf("value") + 1)) {
                    guarded.add(((org.objectweb.asm.Type) target).getInternalName());
                }
            }
        }
        java.util.Set<String> open = new java.util.TreeSet<>();
        var jar = java.nio.file.Path.of(net.minecraft.world.entity.Entity.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        try (var classes = new java.util.jar.JarFile(jar.toFile())) {
            for (var entry : java.util.Collections.list(classes.entries())) {
                String name = entry.getName();
                if (!name.startsWith("net/minecraft/") || !name.endsWith(".class")) continue;
                name = name.substring(0, name.length() - ".class".length());
                if (guarded.contains(name) || !(name.contains("/entity/") || name.contains("/level/"))) continue;
                for (var body : com.axalotl.fabrolia.common.testsupport.TestAsm.readClass(name).methods) {
                    if (body.name.equals("hurtServer") && body.instructions.size() > 0) {
                        open.add(name.substring(name.lastIndexOf('/') + 1));
                    }
                }
            }
        }
        assertEquals(new java.util.TreeSet<>(List.of(
                // They say no to every hit, or only mark themselves for the next motion packet.
                "AbstractHurtingProjectile", "AreaEffectCloud", "Display", "EvokerFangs", "EyeOfEnder",
                "FallingBlockEntity", "Interaction", "LightningBolt", "Marker", "OminousItemSpawner", "PrimedTnt",
                "Projectile",
                // Their tick never looks at the blocks they stand in, so they enter no portal.
                "BlockAttachedEntity", "Cushion", "ItemFrame",
                // The dragon uses no portal.
                "EnderDragon", "EnderDragonPart")), open);
    }

    private static final class Leashed implements Leashable, PortalReservation {
        boolean pending = true;
        @Override public LeashData getLeashData() { return null; }
        @Override public void setLeashData(LeashData data) { }
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public boolean fabrolia$isPortalResolutionOwner() { return resolver.get() == this; }
    }

    private static final class Target extends ProjectileTargetPortalReservationMixin implements PortalReservation {
        boolean pending = true;
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public boolean fabrolia$isPortalResolutionOwner() { return resolver.get() == this; }
    }

    private static final class Crystal extends HitPortalReservationMixin implements PortalReservation {
        boolean pending = true;
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public boolean fabrolia$isPortalResolutionOwner() { return resolver.get() == this; }
    }

    private static final class Trident extends ArrowPortalReservationMixin implements PortalReservation {
        boolean pending = true;
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public boolean fabrolia$isPortalResolutionOwner() { return resolver.get() == this; }
    }
    private static final class Converting extends MobConversionPortalReservationMixin implements PortalReservation {
        boolean pending = true;
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public boolean fabrolia$isPortalResolutionOwner() {
            return resolver.get() == this;
        }
    }
    private static final class Vehicle extends VehiclePortalReservationMixin implements PortalReservation {
        @Override public boolean fabrolia$isPortalPending() { return true; }
        @Override public boolean fabrolia$isPortalResolutionOwner() {
            return resolver.get() == this;
        }
    }
    private static final class Container extends ContainerVehiclePortalReservationMixin implements PortalReservation {
        boolean pending = true;
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public boolean fabrolia$isPortalResolutionOwner() {
            return resolver.get() == this;
        }
    }
    private static final class Tnt extends TntVehiclePortalReservationMixin implements PortalReservation {
        boolean pending = true;
        @Override public boolean fabrolia$isPortalPending() { return pending; }
        @Override public boolean fabrolia$isPortalResolutionOwner() {
            return resolver.get() == this;
        }
    }
}

package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.api.utils.SyncItemPickup.PortalReservation;
import com.axalotl.fabrolia.common.mixin.entity.ArrowPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.ContainerVehiclePortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.MobConversionPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.TntVehiclePortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.VehiclePortalReservationMixin;
import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

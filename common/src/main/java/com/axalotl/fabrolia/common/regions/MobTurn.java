package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.VehicleEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/** A vehicle and its riders share one live view. Other turns see their published values until the first gate. */
public final class MobTurn {
    public interface Participant {
        State fabrolia$mobState();
        void fabrolia$mobState(State state);
    }

    public interface Publication {
        void fabrolia$publishMind();
        void fabrolia$clearMind();
    }

    @FunctionalInterface
    public interface Activation {
        boolean check(Entity actor, int tick);
    }

    private static volatile Activation activation;

    public static void activation(Activation check) { activation = check; }

    public static Boolean activationFor(Entity actor) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker) || worker.mobTurn == null) return null;
        State state = ((Participant) actor).fabrolia$mobState();
        return state != null && state.turn == worker.mobTurn ? state.activated : null;
    }

    public interface LivingView {
        boolean fabrolia$readPushable();
        void fabrolia$readEquipment(ItemStack[] items);
    }

    public interface Synced {
        Object[] fabrolia$publishValues(Object[] reuse);
    }

    /** Reused only by this entity, written before dispatch and cleared after the last reader has left. */
    public static final class State {
        private MobTurn turn;
        private Object wave;
        private Vec3 position, velocity;
        private AABB box;
        private BlockPos block;
        private ChunkPos chunk;
        private boolean alive, pushable, onGround, inWater, inLava, onFire, panicking, activated, noPhysics;
        private float pitch, yaw, health, eyeHeight, width, height, head;
        private int age, love, hurtAt, attackedAt;
        private LivingEntity target, hurtBy, attacked;
        private Player player;
        private static final EquipmentSlot[] SLOTS = EquipmentSlot.values();
        private final ItemStack[] equipment = new ItemStack[SLOTS.length];
        private Map<Holder<MobEffect>, MobEffectInstance> effects;
        private Object[] values;

        public Vec3 position() { return position; }
        public Vec3 velocity() { return velocity; }
        public AABB box() { return box; }
        public BlockPos block() { return block; }
        public ChunkPos chunk() { return chunk; }
        public boolean alive() { return alive; }
        public boolean pushable() { return pushable; }
        public boolean onGround() { return onGround; }
        public boolean inWater() { return inWater; }
        public boolean inLava() { return inLava; }
        public boolean onFire() { return onFire; }
        public boolean noPhysics() { return noPhysics; }
        public boolean panicking() { return panicking; }
        public float width() { return width; }
        public float height() { return height; }
        public float head() { return head; }
        public LivingEntity hurtBy() { return hurtBy; }
        public Player player() { return player; }
        public LivingEntity attacked() { return attacked; }
        public int hurtAt() { return hurtAt; }
        public int attackedAt() { return attackedAt; }
        public ItemStack equipment(EquipmentSlot slot) { return equipment[slot.ordinal()]; }
        public MobEffectInstance effect(Holder<MobEffect> type) { return effects == null ? null : effects.get(type); }
        public float pitch() { return pitch; }
        public float yaw() { return yaw; }
        public float health() { return health; }
        public float eyeHeight() { return eyeHeight; }
        public int age() { return age; }
        public boolean inLove() { return love > 0; }
        public int loveTicks() { return love; }
        public LivingEntity target() { return target; }
        public Object value(int id) { return values[id]; }

        private void publish(Entity member, MobTurn turn, int tick) {
            Activation check = activation;
            activated = check == null || check.check(member, tick);
            position = member.position();
            velocity = member.getDeltaMovement();
            box = member.getBoundingBox();
            block = member.blockPosition();
            chunk = member.chunkPosition();
            pitch = member.getXRot();
            yaw = member.getYRot();
            eyeHeight = member.getEyeHeight();
            onGround = member.onGround();
            alive = member.isAlive();
            inWater = member.isInWater();
            inLava = member.isInLava();
            onFire = member.isOnFire();
            noPhysics = member.noPhysics;
            width = member.getBbWidth();
            height = member.getBbHeight();
            head = member.getYHeadRot();
            pushable = member instanceof LivingView view ? view.fabrolia$readPushable() : member.isPushable();
            if (member instanceof LivingEntity living) {
                health = living.getHealth();
                hurtBy = living.getLastHurtByMob();
                player = living.getLastHurtByPlayer();
                attacked = living.getLastHurtMob();
                hurtAt = living.getLastHurtByMobTimestamp();
                attackedAt = living.getLastHurtMobTimestamp();
                ((LivingView) living).fabrolia$readEquipment(equipment);
                if (!living.getActiveEffectsMap().isEmpty()) {
                    if (effects == null) effects = new HashMap<>();
                    living.getActiveEffectsMap().forEach((type, value) -> effects.put(type, new MobEffectInstance(value)));
                }
            }
            if (member instanceof AgeableMob ageable) age = ageable.getAge();
            if (member instanceof Animal animal) {
                love = animal.getInLoveTime();
                // Only mate selection and continuation inspect another actor's panic goals.
                panicking = love > 0 && animal.isPanicking();
            }
            if (member instanceof Mob mob) target = mob.getTarget();
            values = ((Synced) member.getEntityData()).fabrolia$publishValues(values);
            if (member instanceof Publication mind) mind.fabrolia$publishMind();
            this.turn = turn;
            wave = turn.wave;
        }

        private void clear(Entity member) {
            wave = null;
            turn = null;
            position = velocity = null;
            box = null;
            block = null;
            chunk = null;
            target = attacked = hurtBy = null;
            player = null;
            Arrays.fill(equipment, null);
            if (effects != null) effects.clear();
            if (member instanceof Publication mind) mind.fabrolia$clearMind();
        }
    }

    private static final LongAdder PARALLEL = new LongAdder(), STOPPED = new LongAdder(), ORDERED = new LongAdder();
    private static final LongAdder HELPERS = new LongAdder(), VIOLATIONS = new LongAdder();
    private static final ConcurrentHashMap<String, LongAdder> REASONS = new ConcurrentHashMap<>();

    static void ordered(String reason) {
        ORDERED.increment();
        REASONS.computeIfAbsent(reason, key -> new LongAdder()).increment();
    }

    public static double sharedPercent() {
        long shared = PARALLEL.sum();
        long count = shared + ORDERED.sum();
        return count == 0 ? 0.0 : shared * 100.0 / count;
    }

    public static String statistics() {
        var text = new StringBuilder(" shared=").append(PARALLEL.sum()).append(" helpers=").append(HELPERS.sum())
                .append(" stopped=").append(STOPPED.sum()).append(" ordered=").append(ORDERED.sum())
                .append(" violations=").append(VIOLATIONS.sum());
        REASONS.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
                .limit(5).forEach(e -> text.append(' ').append(e.getKey()).append('=').append(e.getValue().sum()));
        return text.toString();
    }

    private final ArrayList<Entity> members = new ArrayList<>(1);
    private final ArrayList<Runnable> effects = new ArrayList<>();
    final MobContacts.Contact contact = new MobContacts.Contact();
    Object wave;
    /** The fastest vehicle of the wave. One cart can pass its whole speed on to the next. */
    double rush;
    private boolean bodyEntered;
    private Consumer<String> stop;
    private Throwable abort;
    private IslandEntityPhaseScope borrowed;
    private RegionWorkerThread owner;
    long draws;

    boolean publish(Entity root, int tick) {
        // A stale tick-list entry is not permission to read the feet block or run activation hooks.
        if (!hasFullTree(root)) return false;
        capture(root, tick);
        return true;
    }

    /** Leaves this tree and its later contacts to the owner. Until then nobody changes it, so all read it live. */
    void hold(Entity root) {
        root.getSelfAndPassengers().forEach(member ->
                cover(member, member.getBoundingBox(), member.getDeltaMovement()));
        contact.hold();
    }

    private static boolean hasFullTree(Entity actor) {
        if (actor.isRemoved() || !RegionizedServer.fabrolia$ownChunkFull(
                ((ServerLevel) actor.level()).getChunkSource(), actor.chunkPosition().pack())) return false;
        if (actor instanceof ParallelProcessor.TickGuard guard
                && (guard.fabrolia$tickLease().isArrivalPending() || guard.fabrolia$isPortalPending())) return false;
        for (Entity passenger : actor.getPassengers()) if (!hasFullTree(passenger)) return false;
        return true;
    }

    private void capture(Entity member, int tick) {
        members.add(member);
        Participant participant = (Participant) member;
        State state = participant.fabrolia$mobState();
        if (state == null) participant.fabrolia$mobState(state = new State());
        state.publish(member, this, tick);
        cover(member, state.box, state.velocity);
        var riders = member.getPassengers();
        for (int i = 0; i < riders.size(); i++) capture(riders.get(i), tick);
        if (member instanceof EnderDragon dragon) {
            for (var part : dragon.getSubEntities()) capture(part, tick);
        }
    }

    private void cover(Entity member, AABB box, Vec3 velocity) {
        // Vehicles look a little beyond their box.
        double speed = 0, reach = member instanceof VehicleEntity ? .2 + rush : 0;
        if (member instanceof Mob mob) {
            speed = mob.getSpeed();
            // Melee reach or a leap. A mob can find its target and hit it in the same turn.
            if (mob.getAttributes().hasAttribute(Attributes.ATTACK_DAMAGE)) reach = 1;
            // Only a recent hit starts a panic, up to 2.2 times as fast. A modded mob may lack the attribute.
            if (mob.getAttributes().hasAttribute(Attributes.MOVEMENT_SPEED)) {
                speed = Math.max(speed, mob.getAttributeValue(Attributes.MOVEMENT_SPEED)
                        * (mob.getLastDamageSource() == null ? 1.5 : 2.5));
            }
        }
        contact.include(box, velocity, speed, reach);
    }

    /** A command of a later turn moved it to another island, which may publish it before this wave ends. */
    static void forget(Entity member) {
        if (!(member instanceof Participant actor && actor.fabrolia$mobState() instanceof State state) || state.turn == null) return;
        state.turn.members.remove(member);
        state.clear(member);
        if (member instanceof EnderDragon dragon) for (var part : dragon.getSubEntities()) forget(part);
    }

    void clear() {
        // Use the original tree: an ordered turn may have changed or removed it.
        for (int i = 0; i < members.size(); i++) {
            Entity member = members.get(i);
            ((Participant) member).fabrolia$mobState().clear(member);
        }
        members.clear();
        effects.clear();
        contact.clear();
        stop = null;
        abort = null;
        wave = null;
        bodyEntered = false;
        draws = 0;
    }

    void enter(RegionWorkerThread worker, RegionWorkerThread owner, Consumer<String> stop) {
        if (worker == owner || worker.mobTurn != null) {
            VIOLATIONS.increment();
            throw new IllegalStateException("Cannot suspend a coordinator or nested turn");
        }
        this.owner = owner;
        this.stop = stop;
        worker.mobTurn = this;
    }

    void leave(RegionWorkerThread worker) {
        worker.mobTurn = null;
        if (borrowed != null) {
            try {
                borrowed.close();
            } finally {
                handOff(worker, worker, owner);
                borrowed = null;
            }
        }
        owner = null;
    }

    /** No claim is released. Main must see the same holder for a routed call and all its copper claims. */
    private static void handOff(RegionWorkerThread worker, RegionWorkerThread from, RegionWorkerThread to) {
        worker.currentRegion.handOffMobClaim(from, to);
        var source = worker.currentDomain.owner;
        for (var island : worker.unitRuntime.islandRegistry.identitySnapshot()) {
            if (island.containerClaimSource == source) island.claimHolder = to;
        }
        source.claimHolder = to;
    }

    RegionWorkerThread orderedProducer(RegionWorkerThread worker) {
        return borrowed == null ? worker : owner;
    }

    /** Section lists change only when the effects are applied. Until then a search can miss this turn's members. */
    boolean changedSection() {
        for (int i = 0; i < members.size(); i++) {
            Entity member = members.get(i);
            if (SectionPos.asLong(member.blockPosition())
                    != SectionPos.asLong(((Participant) member).fabrolia$mobState().block)) return true;
        }
        return false;
    }

    boolean hasEffects() {
        return !effects.isEmpty();
    }

    void apply(Entity source) {
        if (effects.isEmpty()) return;
        RegionScheduler.runSuccessBodyIfHealthy(() -> ParallelProcessor.applyMobEffects(source, () -> applyEffects(source)));
    }

    private void applyEffects(Entity source) {
        long previous = source instanceof OrderIds.EntityAccess access ? OrderIds.enterSource(access.fabrolia$entityTickOrder()) : 0;
        try {
            for (int i = 0; i < effects.size(); i++) effects.get(i).run();
        } finally {
            if (source instanceof OrderIds.EntityAccess) OrderIds.leaveSource(previous);
        }
    }

    private static MobTurn current() {
        return Thread.currentThread() instanceof RegionWorkerThread worker && worker.islandDispatchInFlight
                ? worker.mobTurn : null;
    }

    public static boolean active() { return current() != null; }

    /** Counts a turn from its first body. A mob mounted by a later cart gets a second one, as in vanilla. */
    public static void enterBody() {
        MobTurn turn = current();
        if (turn == null || turn.bodyEntered) return;
        turn.bodyEntered = true;
        PARALLEL.increment();
        if (((RegionWorkerThread) Thread.currentThread()).isPoolWorker()) HELPERS.increment();
    }

    public static boolean owns(Entity entity) {
        MobTurn turn = current();
        if (turn == null || entity == null) return false;
        State state = ((Participant) entity).fabrolia$mobState();
        return state != null && state.turn == turn;
    }

    public static State published(Entity entity) {
        MobTurn turn = current();
        if (turn == null || entity == null) return null;
        State state = ((Participant) entity).fabrolia$mobState();
        // A reference to another island (e.g. a distant leash holder) can outlive that island's wave.
        if (state == null || state.wave == null || state.wave != turn.wave || state.turn == turn) return null;
        // An earlier contact has finished its turn.
        return turn.contact.follows(state.turn.contact) ? null : state;
    }

    public static boolean deferPush(Entity target, double x, double y, double z) {
        MobTurn turn = current();
        if (turn == null) return false;
        State state = ((Participant) target).fabrolia$mobState();
        if (state != null && state.turn == turn) return false;
        var impulse = new Impulse(target, x, y, z);
        turn.effects.add(impulse);
        if (state != null && state.wave == turn.wave) {
            state.turn.contact.receive(turn.contact, impulse);
        }
        return true;
    }

    // A later turn consumes the impulse before moving. If a gate held it back, the owner instead
    // applies the impulse at the source rank, before any intervening gate can change the velocity.
    private static final class Impulse implements Runnable {
        private Entity target;
        private final double x, y, z;

        Impulse(Entity target, double x, double y, double z) {
            this.target = target;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override public void run() {
            if (target == null) return;
            target.push(x, y, z);
            target = null;
        }
    }

    /** True replaces the original call. Capture values, not a second lookup on the owner. */
    public static boolean record(Runnable effect) {
        MobTurn turn = current();
        if (turn == null) return false;
        turn.effects.add(effect);
        return true;
    }

    /** Returns on the same stack with live, exclusive access. Call before taking a lock or checking a claim. */
    public static boolean gate(String reason) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker) || worker.mobTurn == null) return false;
        MobTurn turn = worker.mobTurn;
        if (turn.abort != null) FailStops.<RuntimeException>rethrow(turn.abort);
        if (!worker.islandDispatchInFlight) return false;
        if (turn.bodyEntered) {
            STOPPED.increment();
            REASONS.computeIfAbsent(reason, key -> new LongAdder()).increment();
        }
        try {
            turn.stop.accept(reason);
        } catch (Throwable failure) {
            // An erroring-entity hook can try to gate removal while unwinding this same frame.
            turn.abort = failure;
            worker.islandDispatchInFlight = false;
            throw failure;
        }
        RegionScheduler.throwWorkerFailureIfAny();
        worker.islandDispatchInFlight = false;
        var island = worker.currentDomain.owner;
        handOff(worker, turn.owner, worker);
        try {
            turn.borrowed = IslandEntityPhaseScope.enter(worker.unitRuntime, island);
            turn.borrowed.selectRegion(worker.currentRegion);
        } catch (Throwable failure) {
            handOff(worker, worker, turn.owner);
            throw failure;
        }
        return true;
    }
}

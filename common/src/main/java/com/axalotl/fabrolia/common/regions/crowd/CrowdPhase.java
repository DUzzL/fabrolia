package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.timer.VillagerTimerAccessor;
import com.axalotl.fabrolia.common.regions.EnchantmentFunctionRouting;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** One island's reusable contact plan and packet journal. A node is the sole live writer of its output slot. */
public final class CrowdPhase {
    public static final int MIN_BODIES = 64;
    public static final boolean VERIFY = Boolean.getBoolean("fabrolia.crowd.verify");
    private static final double ENVELOPE = 1.0;
    private static final double MAX_SPEED_SQUARED = 0.64;
    private static final LongAdder WINDOWS = new LongAdder();
    private static final LongAdder BODIES = new LongAdder();
    private static final LongAdder HELPERS = new LongAdder();
    private static final LongAdder STOPS = new LongAdder();
    private static final LongAdder MASK_PAGES = new LongAdder();
    private static final LongAdder INVALIDATIONS = new LongAdder();
    private static final LongAdder STOP_NANOS = new LongAdder();
    private static final LongAdder ORDERED_PAIRS = new LongAdder();

    /** Mixin discovery can run before Minecraft's entity classes are initialized. */
    public static final class PairRules {
        // The classes a close tick runs beyond a distant one, up to its last inventory check.
        // A running trade has already loaded all of them, so their mixins have been seen.
        private static final Set<String> CLOSE_TRADE = Set.of(
                "net.minecraft.world.entity.Entity",
                "net.minecraft.world.entity.LivingEntity",
                "net.minecraft.world.entity.Mob",
                "net.minecraft.world.entity.ai.memory.NearestVisibleLivingEntities",
                "net.minecraft.world.entity.npc.InventoryCarrier",
                "net.minecraft.world.entity.npc.villager.Villager",
                "net.minecraft.world.entity.npc.villager.AbstractVillager",
                "net.minecraft.world.entity.npc.villager.VillagerData",
                "net.minecraft.world.entity.ai.Brain",
                "net.minecraft.world.entity.ai.memory.MemorySlot",
                "net.minecraft.world.entity.ai.memory.WalkTarget",
                "net.minecraft.world.entity.ai.behavior.EntityTracker",
                "net.minecraft.world.Container",
                "net.minecraft.world.SimpleContainer",
                "net.minecraft.world.item.ItemStack");
        // Fabric API hooks pickup, setItem, item use, durability and tooltips here. A close tick calls none of them.
        private static final Set<String> UNRELATED = Set.of(
                "net.fabricmc.fabric.mixin.content.registry.VillagerMixin",
                "net.fabricmc.fabric.mixin.transfer.SimpleContainerMixin",
                "net.fabricmc.fabric.mixin.transfer.ItemStackAccessor",
                "net.fabricmc.fabric.mixin.item.ItemStackMixin",
                "net.fabricmc.fabric.mixin.item.client.ItemStackMixin",
                "net.fabricmc.fabric.mixin.event.interaction.ItemStackMixin");
        private static volatile boolean nativeTrade = true;
        private static volatile boolean nativeCloseTrade = true;

        private PairRules() {}

        public static void observeTargets(java.util.List<String> targets, String mixin) {
            if (mixin.startsWith("com.axalotl.fabrolia.common.mixin.")) return;
            if (targets.contains("net.minecraft.world.entity.ai.behavior.TradeWithVillager")
                    || targets.contains("net.minecraft.world.entity.ai.behavior.Behavior")
                    || targets.contains("net.minecraft.world.entity.ai.behavior.BehaviorUtils")) {
                nativeTrade = false;
            }
            if (UNRELATED.contains(mixin)) return;
            for (String target : targets) {
                if (CLOSE_TRADE.contains(target)) nativeCloseTrade = false;
            }
        }
    }

    // A subclass such as GrassBlock can still inherit the empty step callback.
    private static final ClassValue<Boolean> CUSTOM_STEP = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("stepOn", Level.class, BlockPos.class, BlockState.class, Entity.class)
                        .getDeclaringClass() != Block.class;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    };

    public static boolean needsStepStop(Block block) {
        return active() && !inExclusive() && CUSTOM_STEP.get(block.getClass());
    }

    /** Supplied only by the optional entity-order mixin. */
    public interface Ordered {
        void fabrolia$withTickSource(Runnable action);
    }

    public enum Refusal {
        CLASS, SYNCHRONIZED, REMOVED, MOUNT, LEASH, PORTAL, SLEEP, TRADE, FIRE, EFFECT, SPEED, BOX,
        FROZEN, REGION, DEBUG, OWNER, FUNCTION, SHORT_RUN, ORDERED;

        private final LongAdder count = new LongAdder();

        public void count() {
            count.increment();
        }

        public void count(int bodies) {
            count.add(bodies);
        }
    }

    public static String statistics() {
        StringJoiner reasons = new StringJoiner(", ");
        for (Refusal refusal : Refusal.values()) {
            long count = refusal.count.sum();
            if (count != 0) reasons.add(refusal.name().toLowerCase(java.util.Locale.ROOT) + "=" + count);
        }
        return "windows=" + WINDOWS.sum() + ", bodies=" + BODIES.sum() + ", helper bodies=" + HELPERS.sum()
                + ", exclusive stops=" + STOPS.sum() + ", stop time=" + STOP_NANOS.sum() / 1_000_000 + " ms"
                + ", masked sections=" + MASK_PAGES.sum() + ", serial handoffs=" + INVALIDATIONS.sum()
                + ", local pair ticks=" + ORDERED_PAIRS.sum() + "; refused: "
                + (reasons.length() == 0 ? "none" : reasons.toString());
    }

    public static Refusal refusal(Entity entity) {
        if (!(entity instanceof Mob mob) || !VanillaMobTypes.matches(mob)) return Refusal.CLASS;
        if (FabroliaConfig.isEntitySynchronized(EntityType.getKey(entity.getType()))) return Refusal.SYNCHRONIZED;
        if (entity.isRemoved() || !entity.isAlive()) return Refusal.REMOVED;
        if (entity.isPassenger() || entity.isVehicle()) return Refusal.MOUNT;
        if (mob.getLeashData() != null) return Refusal.LEASH;
        if (mob instanceof CopperGolem || ParallelProcessor.requiresMainThread(mob)) return Refusal.OWNER;
        if (entity.portalProcess != null || entity.isOnPortalCooldown()
                || ((ParallelProcessor.TickGuard) entity).fabrolia$isPortalPending()
                || ((ParallelProcessor.TickGuard) entity).fabrolia$tickLease().isArrivalPending()) return Refusal.PORTAL;
        if (mob.isSleeping()) return Refusal.SLEEP;
        if (mob instanceof Villager villager) {
            if (sleepPending(villager)) return Refusal.SLEEP;
            if (villager.isTrading()) return Refusal.TRADE;
        }
        if (entity.isOnFire()) return Refusal.FIRE;
        if (!mob.getActiveEffects().isEmpty()) return Refusal.EFFECT;
        if (!(entity.getDeltaMovement().lengthSqr() <= MAX_SPEED_SQUARED)) return Refusal.SPEED;
        var box = entity.getBoundingBox();
        if (!(box.getXsize() <= 1.5 && box.getZsize() <= 1.5 && box.getYsize() <= 3.0)) {
            // Natural large bodies need the wider plan; custom scale and outsize NBT stay serial.
            double width = Math.min(4.0, entity.getType().getWidth()) + 1.0e-7;
            if (!(box.getXsize() <= width && box.getZsize() <= width
                    && box.getYsize() <= entity.getType().getHeight() + 1.0e-7)) return Refusal.BOX;
        }
        if (CrowdCombat.requiresOwner(mob) || CrowdPassive.requiresOwner(mob)) return Refusal.OWNER;
        for (int i = 0; i < EquipmentSlot.VALUES.size(); i++) {
            if (EnchantmentFunctionRouting.mayRunFunction(mob.getItemBySlot(EquipmentSlot.VALUES.get(i)))) {
                return Refusal.FUNCTION;
            }
        }
        return null;
    }

    private static boolean sleepPending(Villager villager) {
        if (!villager.getBrain().isActive(Activity.REST)) return false;
        var home = villager.getBrain().getMemory(MemoryModuleType.HOME).orElse(null);
        return home != null && home.dimension() == villager.level().dimension()
                && home.pos().closerToCenterThan(villager.position(), 4.0);
    }

    public static boolean debugActive(ServerLevel level) {
        return level.debugSynchronizers() instanceof DebugAccess access && access.fabrolia$crowdDebugActive();
    }

    public interface DebugAccess {
        boolean fabrolia$crowdDebugActive();
    }

    /** If every consecutive pair touches, the DAG is a single chain. Use the native visit,
     * without snapshotting, borrowing workers or changing the timing of output. */
    public static boolean isSerialChain(Entity[] cut, int start, int end) {
        for (int i = start + 1; i < end; i++) {
            Entity a = cut[i - 1], b = cut[i];
            if (Math.abs(a.getX() - b.getX()) > 4 || Math.abs(a.getZ() - b.getZ()) > 4) return false;
        }
        return true;
    }

    /** Returns the first full barrier, not the last admissible node. */
    public static int runEnd(int from, int limit, IntFunction<Refusal> refusal) {
        int end = from;
        while (end < limit && refusal.apply(end) == null) end++;
        return end;
    }

    @FunctionalInterface
    public interface Scope {
        void run(Body body, Runnable action);
    }

    @FunctionalInterface
    public interface Execution {
        void run(CrowdWindow window, long generation, int count);
    }

    private final ContactPlan plan;
    private double reach;
    private final CrowdWindow window = new CrowdWindow();
    private final CrowdSpatial spatial = new CrowdSpatial();
    private final IdentityHashMap<Entity, Body> members = new IdentityHashMap<>();
    private Body[] bodies = new Body[0];
    private Scope scope;
    private IdentityHashMap<Entity, Body> velocityWriters;

    public CrowdPhase() {
        this(ContactPlan.RETAINED_NODES);
    }

    /** Larger retention is reserved for a bounded, shared workspace, never per worker. */
    public CrowdPhase(int retainedNodes) {
        plan = new ContactPlan(2, retainedNodes);
    }

    private void declarePartners(int count) {
        for (int i = 0; i < count; i++) {
            Body source = bodies[i];
            if (!(source.entity instanceof Villager villager)) continue;
            var target = villager.getBrain().getMemory(MemoryModuleType.INTERACTION_TARGET).orElse(null);
            if (!(target instanceof Villager)) continue;
            Body partner = members.get(target);
            if (partner == null || partner == source || source.local(partner)) continue;
            plan.partner(i, partner.index);
            source.partner = partner;
        }
    }

    public void run(Entity[] cut, int base, int count, Scope scope, Consumer<Body> tick, Execution execution) {
        this.scope = scope;
        try {
            if (bodies.length < count) bodies = Arrays.copyOf(bodies, count);
            if (VERIFY && velocityWriters == null) velocityWriters = new IdentityHashMap<>();
            plan.reset(count);
            // Scale both axes by an exact power of two. A four-block-wide body can
            // approach another by two more blocks within their movement envelopes.
            reach = 4.0;
            for (int i = base; count > 1 && i < base + count; i++) {
                if (cut[i].getType().getWidth() > 1.5F) {
                    reach = 8.0;
                    break;
                }
            }
            double scale = 4.0 / reach;
            for (int i = 0; i < count; i++) {
                Entity entity = cut[base + i];
                Body body = bodies[i];
                if (body == null) bodies[i] = body = new Body(this, i);
                body.reset(entity);
                if (members.put(entity, body) != null) throw violation("duplicate entity in cut", body, body);
                plan.nodeAt(i, body.x * scale, body.z * scale);
            }
            if (count >= MIN_BODIES && PairRules.nativeTrade) declarePartners(count);
            plan.seal();
            if (reach == 4.0) spatial.open(cut, base, count);
            long generation = window.open(plan, i -> {
                Body body = bodies[i];
                if (VERIFY) verifyStart(body);
                scope.run(body, () -> tick.accept(body));
                if (VERIFY) verifyEnd(body);
            });
            try {
                execution.run(window, generation, count);
            } catch (Throwable thrown) {
                window.fail(thrown);
            } finally {
                window.close();
            }
            for (int i = 0; i < count; i++) bodies[i].deliver();
            WINDOWS.increment();
            if (window.contactPlanInvalidated()) INVALIDATIONS.increment();
            BODIES.add(count);
            HELPERS.add(window.helperBodies());
            MASK_PAGES.add(spatial.maskedSections());
            STOPS.add(window.exclusiveStops());
            STOP_NANOS.add(window.nanosStopped());
        } finally {
            spatial.close();
            this.scope = null;
            members.clear();
            for (int i = 0, limit = Math.min(count, bodies.length); i < limit; i++) {
                Body body = bodies[i];
                if (body != null) {
                    body.entity = null;
                    body.partner = null;
                    if (body.output != null) body.output.clear();
                }
            }
            plan.reset(0);
        }
    }

    public static Body current() {
        return Thread.currentThread() instanceof RegionWorkerThread worker ? worker.crowdBody : null;
    }

    public static boolean active() {
        return current() != null;
    }

    public static CrowdSpatial spatialForQueries() {
        Body body = current();
        return body != null && !inExclusive() && !body.phase.window.contactPlanInvalidated()
                ? body.phase.spatial : null;
    }

    public static boolean isTicking(Entity entity) {
        Body body = current();
        return body != null && body.entity == entity;
    }

    public static boolean inExclusive() {
        return Thread.currentThread() instanceof RegionWorkerThread worker
                && worker.crowdBody != null && worker.crowdExclusiveBody == worker.crowdBody;
    }

    public static void exclusive(Runnable action) {
        Body body = current();
        if (body == null) action.run();
        else body.phase.window.exclusive(body.index, () -> body.runExclusive(action));
    }

    public static <T> T exclusiveValue(Supplier<T> action) {
        Body body = current();
        if (body == null) return action.get();
        Result<T> result = new Result<>();
        body.phase.window.exclusive(body.index, () -> body.runExclusive(() -> result.value = action.get()));
        return result.value;
    }

    public static void runOnCoordinator(Runnable action) {
        Body body = current();
        if (body == null) action.run();
        else body.phase.window.runOnCoordinator(body.index, () -> body.phase.scope.run(body, () -> body.runExclusive(action)));
    }

    public static <T> T callOnCoordinator(Supplier<T> action) {
        Body body = current();
        if (body == null) return action.get();
        Result<T> result = new Result<>();
        body.phase.window.runOnCoordinator(body.index,
                () -> body.phase.scope.run(body, () -> body.runExclusive(() -> result.value = action.get())));
        return result.value;
    }

    public static void runInvalidatingContactPlan(Runnable action) {
        Body body = current();
        if (body == null) action.run();
        else body.phase.window.invalidateOnCoordinator(body.index,
                () -> body.phase.scope.run(body, () -> body.runExclusive(action)));
    }

    public static <T> T callInvalidatingContactPlan(Supplier<T> action) {
        if (!active()) return action.get();
        Result<T> result = new Result<>();
        runInvalidatingContactPlan(() -> result.value = action.get());
        return result.value;
    }

    /** Capture the actual packet envelope (including any packets emitted inside a stop). */
    public static boolean journal(Runnable action) {
        if (!(Thread.currentThread() instanceof RegionWorkerThread worker) || worker.crowdDeliveringOutput) return false;
        Body body = worker.crowdBody;
        if (body == null) return false;
        if (body.output == null) body.output = new ArrayList<>(2);
        body.output.add(action);
        return true;
    }

    /** A Main turn has no journal context; publish this node's earlier sends before lending. */
    public static void flushBeforeExternalEffect() {
        Body body = current();
        if (body == null) return;
        var worker = (RegionWorkerThread) Thread.currentThread();
        if (worker.principal() != worker || !inExclusive()) {
            throw violation("external effect outside coordinator stop", body, body);
        }
        CrowdPhase phase = body.phase;
        // Main can move arbitrary members while it borrows the claim. Its thread has
        // no crowd frame, so invalidate before handing over, not in a movement hook.
        phase.window.invalidateOnCoordinator(body.index, () -> {
            worker.crowdDeliveringOutput = true;
            try {
                for (int i = 0; i <= body.index; i++) phase.bodies[i].deliver();
            } finally {
                worker.crowdDeliveringOutput = false;
            }
        });
    }

    public static boolean contactIsOrdered(Entity source, Entity target) {
        Body body = current();
        if (body == null) return true;
        if (source != body.entity) return false;
        Body other = body.phase.members.get(target);
        // Any two sources writing the same target must also be ordered with each other.
        return other != null && body.local(other)
                && body.inside(source.getX(), source.getZ()) && other.inside(target.getX(), target.getZ());
    }

    private static boolean declaredPartner(Entity source, Entity target) {
        Body body = current();
        return body != null && !body.phase.window.contactPlanInvalidated() && partnerIsOrdered(body, source, target);
    }

    private static boolean partnerIsOrdered(Body body, Entity source, Entity target) {
        if (source != body.entity || body.partner == null || body.partner.entity != target) return false;
        // Only after matching the opening identities and their ordered write sets
        // is it safe to read the live target from this carrier.
        return body.inside(source.getX(), source.getZ()) && body.partner.inside(target.getX(), target.getZ())
                && !target.isRemoved() && target.level() == source.level()
                && !target.isPassenger() && !target.isVehicle();
    }

    public static boolean pushIsOrdered(Entity source, Entity target) {
        return contactIsOrdered(source, target) || declaredPartner(source, target);
    }

    /** Keep permission for a no-op gossip call local to this continuation,
     * not to the whole body or to the lifetime of a remembered partner. */
    public static void runTradeTick(Villager source, Villager target, long time, Runnable action) {
        Body body = current();
        if (body == null || inExclusive() || contactIsOrdered(source, target)) {
            action.run();
        } else if (body.trading || !tradeTickIsOrdered(source, target, time)) {
            runOnCoordinator(action);
        } else {
            body.trading = true;
            body.tradeTime = time;
            try {
                action.run();
            } finally {
                body.trading = false;
            }
        }
    }

    public static boolean tradeTickIsOrdered(Villager source, Villager target, long time) {
        // TradeWithVillager.tick returns above this distance. Closer, it still only
        // replaces both look and walk memories if gossip returns early and there
        // is nothing to throw. Run the actual validation, timeout and stop callbacks;
        // do not extend this proof to tryStart (RNG), breeding, gossip that spreads,
        // food sharing or golem spawning.
        if (!PairRules.nativeTrade || !declaredPartner(source, target)) return false;
        if (!(source.distanceToSqr(target) > 5.0) && !(PairRules.nativeCloseTrade
                && gossipIsCooling(source, target, time) && source.getInventory().isEmpty())) return false;
        ORDERED_PAIRS.increment();
        return true;
    }

    /** Whether Villager.gossip would return without changing anything. */
    public static boolean gossipReturnsEarly(Villager source, Villager target, long time) {
        Body body = current();
        // A peer may request invalidation in the middle of an admitted trade tick. Its effect
        // waits for this body, and afterwards entered bodies run alone, so these reads stay
        // ordered. Stopping here would let that effect run between the gaze and the food check.
        return body != null && body.trading && body.tradeTime == time
                && PairRules.nativeTrade && PairRules.nativeCloseTrade
                && partnerIsOrdered(body, source, target) && gossipIsCooling(source, target, time);
    }

    private static boolean gossipIsCooling(Villager source, Villager target, long time) {
        return gossipIsCooling(source, time) || gossipIsCooling(target, time);
    }

    // As in Villager.gossip, including a clock behind the last gossip and a sum that overflows.
    private static boolean gossipIsCooling(Villager villager, long time) {
        long last = ((VillagerTimerAccessor) villager).fabrolia$lastGossipTime();
        return time >= last && time < last + 1200L;
    }

    public static boolean movementNeedsStop(Entity entity) {
        Body body = current();
        return body != null && body.entity != entity;
    }

    public static boolean movementInvalidatesPlan(Entity entity, MoverType type, Vec3 movement) {
        Body body = current();
        if (body == null) return false;
        if (entity != body.entity) return body.phase.members.containsKey(entity);
        return type == MoverType.PISTON
                || !body.inside(entity.getX() + movement.x(), entity.getZ() + movement.z());
    }

    public static boolean positionInvalidatesPlan(Entity entity, double x, double z) {
        Body body = current();
        if (body == null) return false;
        Body target = entity == body.entity ? body : body.phase.members.get(entity);
        return target != null && !target.inside(x, z);
    }

    /** The setter is allowed to nest (e.g. a push calls setDeltaMovement). */
    public static void writeVelocity(Entity target, Runnable action) {
        Body body = VERIFY ? current() : null;
        if (body == null) {
            action.run();
            return;
        }
        var writers = body.phase.velocityWriters;
        Body previous;
        synchronized (writers) {
            previous = writers.get(target);
            if (previous != null && previous != body) throw violation("concurrent velocity write to " + name(target), body, previous);
            writers.put(target, body);
        }
        try {
            action.run();
        } finally {
            if (previous == null) {
                synchronized (writers) {
                    writers.remove(target);
                }
            }
        }
    }

    private synchronized void verifyStart(Body body) {
        if (body.state != 0) throw violation("node admitted twice", body, body);
        for (int i = 0; i < plan.size(); i++) {
            Body peer = bodies[i];
            if (!body.near(peer) && !body.sharesPartner(peer)) continue;
            if (peer.state == 1) throw violation("concurrent contact bodies", body, peer);
            if (i < body.index && peer.state != 2) throw violation("body started before its predecessor", body, peer);
        }
        body.state = 1;
    }

    private synchronized void verifyEnd(Body body) {
        if (!window.contactPlanInvalidated() && !body.inside(body.entity.getX(), body.entity.getZ())) {
            throw violation("entity left its contact envelope", body, body);
        }
        body.state = 2;
    }

    private static IllegalStateException violation(String message, Body a, Body b) {
        return new IllegalStateException("Crowd " + message + ": " + name(a.entity) + " and " + name(b.entity));
    }

    private static String name(Entity entity) {
        return entity.getType() + " #" + entity.getId();
    }

    private static final class Result<T> {
        T value;
    }

    public static final class Body {
        private final CrowdPhase phase;
        private final int index;
        private Entity entity;
        private Body partner;
        private boolean trading;
        private long tradeTime;
        private double x;
        private double z;
        private int state;
        private ArrayList<Runnable> output;

        Body(CrowdPhase phase, int index) {
            this.phase = phase;
            this.index = index;
        }

        private void reset(Entity entity) {
            state = 0;
            this.entity = entity;
            x = entity.getX();
            z = entity.getZ();
        }

        public int index() { return index; }

        public void runWithSource(Runnable action) {
            if (entity instanceof Ordered ordered) ordered.fabrolia$withTickSource(action);
            else action.run();
        }

        private void runExclusive(Runnable action) {
            if (VERIFY && !phase.window.inExclusive(index)) {
                throw violation("exclusive action has active peers", this, this);
            }
            var worker = (RegionWorkerThread) Thread.currentThread();
            Body previous = worker.crowdExclusiveBody;
            worker.crowdExclusiveBody = this;
            try {
                action.run();
            } finally {
                worker.crowdExclusiveBody = previous;
            }
        }

        private void deliver() {
            if (output != null) {
                for (Runnable action : output) RegionScheduler.runSuccessBodyIfHealthy(action);
                output.clear();
            }
        }

        private boolean inside(double atX, double atZ) {
            return Math.abs(atX - x) <= ENVELOPE && Math.abs(atZ - z) <= ENVELOPE;
        }

        private boolean local(Body other) {
            return Math.abs(x - other.x) <= phase.reach * 0.5 && Math.abs(z - other.z) <= phase.reach * 0.5;
        }

        private boolean sharesPartner(Body other) {
            return partner != null && (partner == other.partner || partner.local(other))
                    || other.partner != null && other.partner.local(this);
        }

        private boolean near(Body other) {
            return Math.abs(x - other.x) <= phase.reach && Math.abs(z - other.z) <= phase.reach;
        }
    }
}

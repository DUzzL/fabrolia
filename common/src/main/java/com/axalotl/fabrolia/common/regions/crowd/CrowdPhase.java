package com.axalotl.fabrolia.common.regions.crowd;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.regions.EnchantmentFunctionRouting;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.AbstractCow;
import net.minecraft.world.entity.animal.golem.CopperGolem;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** One island's reusable contact plan and packet journal. A node is the sole live writer of its output slot. */
public final class CrowdPhase {
    public static final int MIN_BODIES = 64;
    public static final boolean VERIFY = Boolean.getBoolean("fabrolia.crowd.verify");
    /** How far a body may get from where it started, per axis, before the plan stops describing it. */
    private static final double ENVELOPE = 1.0;
    /**
     * Two bodies that push each other start within their width plus both movements, so pairs up to
     * {@code width + SLACK} apart run in list order. The rare longer step pushes behind a stop.
     * Two bodies that push a third one between them need no order of their own: see {@link Pushed}.
     */
    private static final double SLACK = 0.7;
    private static final double MIN_REACH = 1.3;
    /** Attackers of one target start further apart than bodies that only push. */
    private static final double COMBAT_REACH = 4.0;
    /** Each farmer stands within one block of the crop it changes, after its own movement. */
    private static final double FARM_REACH = 2.0 + SLACK;
    /** With a larger share of such bodies the whole plan uses their reach. */
    private static final int MAX_HUB_SHARE = 16;
    private static final int MAX_LOOT = 256;
    private static final double[] NO_PUSHES = new double[0];
    private static final Body[] NO_BODIES = new Body[0];
    private static final VarHandle MEMBER = MethodHandles.arrayElementVarHandle(Body[].class);
    private static final double MAX_SPEED_SQUARED = 0.64;
    private static final LongAdder WINDOWS = new LongAdder();
    private static final LongAdder BODIES = new LongAdder();
    private static final LongAdder HELPERS = new LongAdder();
    private static final LongAdder STOPS = new LongAdder();
    private static final LongAdder MASK_PAGES = new LongAdder();
    private static final LongAdder INVALIDATIONS = new LongAdder();
    private static final LongAdder STOP_NANOS = new LongAdder();
    private static final LongAdder PAIRS = new LongAdder();

    /** Mixin discovery can run before Minecraft's entity classes are initialized. */
    public static final class PairRules {
        private static volatile boolean nativeTrade = true;
        private static volatile boolean nativeBreeding = true;

        private PairRules() {}

        public static void observeTargets(java.util.List<String> targets, String mixin) {
            if (mixin.startsWith("com.axalotl.fabrolia.common.mixin.")
                    // Remembers the answer of hasRequiredMemories until the body's own brain changes.
                    || mixin.equals("net.caffeinemc.mods.lithium.mixin.ai.task.memory_changes.BehaviorMixin")) return;
            if (targets.contains("net.minecraft.world.entity.ai.behavior.Behavior")
                    || targets.contains("net.minecraft.world.entity.ai.behavior.BehaviorUtils")) {
                nativeTrade = nativeBreeding = false;
            }
            if (targets.contains("net.minecraft.world.entity.ai.behavior.TradeWithVillager")) nativeTrade = false;
            if (targets.contains("net.minecraft.world.entity.ai.behavior.VillagerMakeLove")) nativeBreeding = false;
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

    /**
     * Implemented by Entity: the body holding pushes this entity has not applied yet, or null.
     * Neighbours that run at the same time leave their pushes there, and the velocity receives
     * them in list order before the entity ticks, before a stop reads it and when the window ends.
     */
    public interface Pushed {
        void fabrolia$pushes(@Nullable Body holder);
    }

    /** Supplied only by the optional entity-order mixin. */
    public interface Ordered {
        void fabrolia$withTickSource(Runnable action);
    }

    public enum Refusal {
        CLASS, SYNCHRONIZED, REMOVED(true), MOUNT, LEASH, PORTAL, SLEEP(true), TRADE(true), FIRE(true), EFFECT(true),
        SPEED, BOX, FROZEN, REGION(true), DEBUG, OWNER, FUNCTION, SHORT_RUN, ORDERED;

        /** An ordinary mob in an unusual state: a few of them tick behind a stop without splitting the crowd. */
        public final boolean single;
        private final LongAdder count = new LongAdder();

        Refusal() {
            this(false);
        }

        Refusal(boolean single) {
            this.single = single;
        }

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
                + ", local pair ticks=" + PAIRS.sum() + "; refused: "
                + (reasons.length() == 0 ? "none" : reasons.toString());
    }

    /** Anything that can change what the plan assumes comes before the states that only need their own stop. */
    public static Refusal refusal(Entity entity) {
        if (!(entity instanceof Mob mob) || !VanillaMobTypes.matches(mob)) return Refusal.CLASS;
        if (FabroliaConfig.isEntitySynchronized(EntityType.getKey(entity.getType()))) return Refusal.SYNCHRONIZED;
        if (entity.isPassenger() || entity.isVehicle()) return Refusal.MOUNT;
        if (mob.getLeashData() != null) return Refusal.LEASH;
        if (mob instanceof CopperGolem || ParallelProcessor.requiresMainThread(mob)) return Refusal.OWNER;
        if (entity.portalProcess != null || entity.isOnPortalCooldown()
                || ((ParallelProcessor.TickGuard) entity).fabrolia$isPortalPending()
                || ((ParallelProcessor.TickGuard) entity).fabrolia$tickLease().isArrivalPending()) return Refusal.PORTAL;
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
        if (entity.isRemoved() || !entity.isAlive()) return Refusal.REMOVED;
        if (mob.isSleeping()) return Refusal.SLEEP;
        if (mob instanceof Villager villager) {
            if (sleepPending(villager)) return Refusal.SLEEP;
            if (villager.isTrading()) return Refusal.TRADE;
        }
        if (entity.isOnFire()) return Refusal.FIRE;
        return mob.getActiveEffects().isEmpty() ? null : Refusal.EFFECT;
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
            if (Math.abs(a.getX() - b.getX()) > MIN_REACH || Math.abs(a.getZ() - b.getZ()) > MIN_REACH) return false;
        }
        return true;
    }

    /**
     * Returns the first full barrier, not the last admissible node. Looks ahead in growing steps:
     * the serial visit of a barrier can change what follows, so whatever lies behind it is asked again.
     * Single refusals join the run as long as they are few; in numbers each is a barrier.
     */
    public static int runEnd(int from, int limit, IntFunction<Refusal> refusal, Ranges ranges) {
        for (int step = 128; from < limit; step *= 8) {
            int start = from, count = Math.min(step, limit - from);
            var barrier = new AtomicInteger(count);
            var firstSingle = new AtomicInteger(count);
            var singles = new AtomicInteger();
            int allowed = 4 + count / 512;
            ranges.run(count, (first, end) -> {
                for (int at = first; at < end && at < barrier.get(); at++) {
                    Refusal found = refusal.apply(start + at);
                    if (found == null) continue;
                    if (!found.single) {
                        barrier.accumulateAndGet(at, Math::min);
                        return;
                    }
                    firstSingle.accumulateAndGet(at, Math::min);
                    // A sleeping or burning crowd must not be scanned again from each of its members.
                    if (singles.incrementAndGet() > allowed) barrier.accumulateAndGet(firstSingle.get(), Math::min);
                }
            });
            if (singles.get() > allowed) barrier.accumulateAndGet(firstSingle.get(), Math::min);
            from += barrier.get();
            if (barrier.get() < count) return from;
        }
        return from;
    }

    /** Runs independent work over {@code [0, count)}, every index once, on idle workers if there are any. */
    @FunctionalInterface
    public interface Ranges {
        Ranges SERIAL = (count, task) -> task.run(0, count);

        void run(int count, RegionScheduler.IntRangeTask task);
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
    private Body[] bodies = NO_BODIES;
    /** Open addressing by identity. Filled before the window opens, read-only while it is open. */
    private Body[] members = NO_BODIES;
    private int memberMask;
    /** Entities that do not tick in this window but are pushed or addressed by its bodies. */
    private final ConcurrentHashMap<Entity, Body> guests = new ConcurrentHashMap<>();
    /** Nodes with captured output, one byte each. */
    private byte[] sent = new byte[0];
    private Scope scope;
    private IdentityHashMap<Entity, Body> velocityWriters;

    public CrowdPhase() {
        this(ContactPlan.RETAINED_NODES);
    }

    /** Larger retention is reserved for a bounded, shared workspace, never per worker. */
    public CrowdPhase(int retainedNodes) {
        plan = new ContactPlan(2, retainedNodes);
    }

    private Body guest(Entity entity) {
        Body guest = new Body(this, -1);
        guest.entity = entity;
        return guest;
    }

    /** The opened body of an entity, or null. */
    private Body member(Entity entity) {
        for (int at = memberSlot(entity); ; at = at + 1 & memberMask) {
            Body body = members[at];
            if (body == null || body.entity == entity) return body;
        }
    }

    private int memberSlot(Entity entity) {
        int hash = System.identityHashCode(entity) * 0x9e3779b9;
        return (hash ^ hash >>> 16) & memberMask;
    }

    private void addMember(Body body) {
        for (int at = memberSlot(body.entity); ; at = at + 1 & memberMask) {
            Body other = (Body) MEMBER.compareAndExchange(members, at, (Body) null, body);
            if (other == null) return;
            if (other.entity == body.entity) throw violation("duplicate entity in cut", body, other);
        }
    }

    /** The body this one addresses, or null. */
    private Body addressed(Body source, MemoryModuleType<? extends LivingEntity> memory) {
        LivingEntity target = ((Villager) source.entity).getBrain().getMemory(memory).orElse(null);
        Body other = target instanceof Villager ? member(target) : null;
        return other == source ? null : other;
    }

    /** Two farmers can work on one crop from opposite sides. */
    private static boolean farms(Entity entity) {
        return entity instanceof Villager villager && villager.getBrain().hasMemoryValue(MemoryModuleType.SECONDARY_JOB_SITE)
                && villager.getVillagerData().profession().is(VillagerProfession.FARMER);
    }

    /** Panicking villagers call for a golem on the same tick. The first one in the list places it. */
    private void declareGolemCallers(int count, long time) {
        Body previous = null;
        for (int i = 0; i < count; i++) {
            Body body = bodies[i];
            if (!(body.entity instanceof Villager villager) || !villager.getBrain().isActive(Activity.PANIC)
                    || !villager.wantsToSpawnGolem(time)) continue;
            if (previous != null) plan.link(previous.index, body.index);
            previous = body;
        }
    }

    /** Bodies whose only contested contacts are pushes, shared food and their declared partner. */
    private static boolean isCalm(Entity entity) {
        return entity instanceof AbstractVillager || entity instanceof AbstractCow || entity instanceof Sheep
                || entity instanceof Pig || entity instanceof Chicken;
    }

    /** What the plan needs to know about all bodies. One per range, then merged. */
    private static final class Extent {
        double width, calmWidth;
        double minX = Double.POSITIVE_INFINITY, minY = minX, minZ = minX, maxX = -minX, maxY = maxX, maxZ = maxX;
        int wide, farmers;

        void add(Body body) {
            Entity entity = body.entity;
            // A baby can grow up, and a scaled mob can be wider than its type.
            var box = entity.getBoundingBox();
            double own = Math.max(entity.getType().getWidth(), Math.max(box.getXsize(), box.getZsize()));
            width = Math.max(width, own);
            if (isCalm(entity)) {
                calmWidth = Math.max(calmWidth, own);
            } else {
                body.wide = true;
                wide++;
            }
            if (body.farmer = farms(entity)) farmers++;
            minX = Math.min(minX, body.x);
            maxX = Math.max(maxX, body.x);
            minZ = Math.min(minZ, body.z);
            maxZ = Math.max(maxZ, body.z);
            minY = Math.min(minY, box.minY);
            maxY = Math.max(maxY, box.maxY);
        }

        synchronized void add(Extent range) {
            width = Math.max(width, range.width);
            calmWidth = Math.max(calmWidth, range.calmWidth);
            minX = Math.min(minX, range.minX);
            maxX = Math.max(maxX, range.maxX);
            minZ = Math.min(minZ, range.minZ);
            maxZ = Math.max(maxZ, range.maxZ);
            minY = Math.min(minY, range.minY);
            maxY = Math.max(maxY, range.maxY);
            wide += range.wide;
            farmers += range.farmers;
        }
    }

    private void buildPlan(Entity[] cut, int base, int count, Ranges ranges) {
        boolean extras = count >= MIN_BODIES;
        int slots = Math.max(2, Integer.highestOneBit(Math.max(1, count - 1)) * 4);
        if (members.length < slots) members = new Body[slots];
        memberMask = slots - 1;
        var crowd = new Extent();
        ranges.run(count, (from, to) -> {
            var range = new Extent();
            for (int i = from; i < to; i++) {
                Body body = bodies[i];
                if (body == null) bodies[i] = body = new Body(this, i);
                Entity entity = cut[base + i];
                body.reset(entity);
                addMember(body);
                if (extras) range.add(body);
            }
            crowd.add(range);
        });
        if (extras) {
            ranges.run(count, (from, to) -> {
                for (int i = from; i < to; i++) {
                    Body body = bodies[i];
                    if (!(body.entity instanceof Villager)) continue;
                    if (PairRules.nativeTrade) body.partner = addressed(body, MemoryModuleType.INTERACTION_TARGET);
                    if (PairRules.nativeBreeding) body.mate = addressed(body, MemoryModuleType.BREED_TARGET);
                }
            });
        }
        double width = crowd.width;
        double full = Math.max(COMBAT_REACH, width + SLACK) + 0x1.0p-10;
        int hubs = extras ? count / MAX_HUB_SHARE : -1;
        reach = crowd.wide <= hubs ? Math.max(MIN_REACH, crowd.calmWidth + SLACK) + 0x1.0p-10 : full;
        if (crowd.farmers > hubs) reach = Math.max(reach, FARM_REACH);
        // Mobs pick up items one block beyond their box. Order those that can reach the same item.
        double pickup = 1.0 + 0.125 + width / 2 + ENVELOPE;
        List<ItemEntity> loot = List.of();
        if (extras && cut[base].level() instanceof ServerLevel level) {
            loot = level.getEntitiesOfClass(ItemEntity.class, new AABB(crowd.minX - pickup, crowd.minY - 4, crowd.minZ - pickup,
                    crowd.maxX + pickup, crowd.maxY + 4, crowd.maxZ + pickup));
            if (loot.size() > MAX_LOOT) {
                loot = List.of();
                reach = Math.max(full, 2 * pickup);
            }
        }
        if (Math.max(full, pickup) * 2.0 * ContactPlan.CELL_BLOCKS / reach > ContactPlan.MAX_RADIUS) reach = full;
        double scale = 2.0 * ContactPlan.CELL_BLOCKS / reach;
        plan.reset(count);
        for (int i = 0; i < count; i++) plan.nodeAt(i, bodies[i].x * scale, bodies[i].z * scale);
        for (ItemEntity item : loot) plan.resource(item.getX() * scale, item.getZ() * scale, pickup * scale);
        if (reach < full) {
            for (int i = 0, wide = crowd.wide; wide > 0; i++) {
                if (!bodies[i].wide) continue;
                plan.hub(i, full * scale);
                wide--;
            }
            for (int i = 0, farmers = reach < FARM_REACH ? crowd.farmers : 0; farmers > 0; i++) {
                if (!bodies[i].farmer) continue;
                plan.hub(i, FARM_REACH * scale);
                farmers--;
            }
        }
        if (extras) {
            for (int i = 0; i < count; i++) {
                Body body = bodies[i];
                if (body.partner != null) plan.partner(i, body.partner.index);
                if (body.mate != null) plan.link(i, body.mate.index);
            }
            if (cut[base].level() instanceof ServerLevel level && level.getGameTime() % 100L == 0L) {
                declareGolemCallers(count, level.getGameTime());
            }
        }
        plan.seal();
        if (width <= 1.5) spatial.open(cut, base, count);
    }

    public void run(Entity[] cut, int base, int count, Scope scope, Consumer<Body> tick, Execution execution) {
        run(cut, base, count, scope, tick, execution, Ranges.SERIAL);
    }

    public void run(Entity[] cut, int base, int count, Scope scope, Consumer<Body> tick, Execution execution, Ranges ranges) {
        this.scope = scope;
        boolean finished = false;
        try {
            if (bodies.length < count) {
                bodies = Arrays.copyOf(bodies, count);
                sent = new byte[count];
            }
            if (VERIFY && velocityWriters == null) velocityWriters = new IdentityHashMap<>();
            buildPlan(cut, base, count, ranges);
            long generation = window.open(plan, i -> {
                Body body = bodies[i];
                if (VERIFY) verifyStart(body);
                scope.run(body, () -> {
                    body.applyPushes(i);
                    tick.accept(body);
                });
                if (VERIFY) verifyEnd(body);
            });
            try {
                execution.run(window, generation, count);
            } catch (Throwable thrown) {
                window.fail(thrown);
            } finally {
                window.close();
            }
            ranges.run(count, (from, to) -> {
                for (int i = from; i < to; i++) bodies[i].finish();
            });
            if (!guests.isEmpty()) {
                for (Body guest : guests.values()) guest.finish();
                guests.clear();
            }
            for (int i = 0; i < count; i++) {
                if (sent[i] != 0) bodies[i].deliver();
            }
            finished = true;
            WINDOWS.increment();
            if (window.contactPlanInvalidated()) INVALIDATIONS.increment();
            BODIES.add(count);
            HELPERS.add(window.helperBodies());
            MASK_PAGES.add(spatial.maskedSections());
            STOPS.add(window.exclusiveStops());
            STOP_NANOS.add(window.nanosStopped());
        } finally {
            CrowdSectionMoves.finishWindow();
            spatial.close();
            this.scope = null;
            Arrays.fill(members, 0, Math.min(members.length, memberMask + 1), null);
            for (int i = 0; !finished && i < Math.min(count, bodies.length); i++) {
                if (bodies[i] != null) bodies[i].abandon();
            }
            if (!guests.isEmpty()) {
                for (Body guest : guests.values()) guest.releasePushes();
                guests.clear();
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
        body.phase.sent[body.index] = 1;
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
                for (int i = 0; i < phase.plan.size(); i++) phase.bodies[i].applyPushes(body.index + 1);
                for (Body guest : phase.guests.values()) guest.applyPushes(body.index + 1);
                for (int i = 0; i <= body.index; i++) phase.bodies[i].deliver();
            } finally {
                worker.crowdDeliveringOutput = false;
            }
        });
    }

    /** Whether the ticking source may push the target right now, because nobody else moves it meanwhile. */
    public static boolean pushIsOrdered(Entity source, Entity target) {
        Body body = current();
        if (body == null) return true;
        if (source != body.entity) return false;
        Body other = body.phase.member(target);
        // Outside the window nothing ticks. Boats, carts and the like push back by rules of their own.
        if (other == null) return target instanceof LivingEntity;
        return body.near(other) && body.inside(source.getX(), source.getZ()) && other.inside(target.getX(), target.getZ());
    }

    /**
     * Leaves a push with its receiver. Returns false when the caller has to apply it: outside a
     * window, behind a stop and for the ticking body itself.
     */
    public static boolean deferPush(Entity target, double x, double y, double z) {
        Body source = current();
        if (source == null || source.entity == target || inExclusive()) return false;
        Body receiver = source.phase.member(target);
        if (receiver == null) receiver = source.phase.guests.computeIfAbsent(target, source.phase::guest);
        receiver.addPush(source.index, x, y, z);
        return true;
    }

    /** Applies the pushes made up to this point of the list, its own included. Returns whether there were any. */
    public static boolean applyPushes(Body receiver) {
        Body reader = current();
        // A bystander has no order with the pushing bodies, and must not write here.
        if (reader == null || reader.entity != receiver.entity && !inExclusive()) return false;
        return receiver.applyPushes(reader.index + 1);
    }

    /**
     * Lets the ticking body change another villager as well: until {@link #endPair} that one neither
     * ticks nor belongs to a third body. Returns false if the caller has to use a stop instead.
     * Effects outside the pair (a thrown item, a golem) still need their own stop.
     */
    public static boolean beginPair(Villager source, Villager target, boolean breeding) {
        Body body = current();
        if (body == null || inExclusive() || source != body.entity || body.pair != null
                || !(breeding ? PairRules.nativeBreeding : PairRules.nativeTrade)) return false;
        Body other = body.phase.member(target);
        if (other == null) other = body.phase.guests.computeIfAbsent(target, body.phase::guest);
        if (other == body || !other.claim()) return false;
        body.pair = other;
        // Only the claim makes it safe to read the live target.
        if (target.isRemoved() || target.level() != source.level() || target.isPassenger() || target.isVehicle()) {
            endPair();
            return false;
        }
        PAIRS.increment();
        return true;
    }

    public static void endPair() {
        Body body = current();
        Body other = body.pair;
        body.pair = null;
        other.release();
    }

    /** Whether this carrier may change the target: outside a window, behind a stop and within a pair. */
    public static boolean ownsPair(Villager target) {
        Body body = current();
        return body == null || body.pair != null && body.pair.entity == target || inExclusive();
    }

    public static boolean movementNeedsStop(Entity entity) {
        Body body = current();
        return body != null && body.entity != entity;
    }

    public static boolean movementInvalidatesPlan(Entity entity, MoverType type, Vec3 movement) {
        Body body = current();
        if (body == null) return false;
        if (entity != body.entity) return body.phase.member(entity) != null;
        return type == MoverType.PISTON
                || !body.inside(entity.getX() + movement.x(), entity.getZ() + movement.z());
    }

    public static boolean positionInvalidatesPlan(Entity entity, double x, double z) {
        Body body = current();
        if (body == null) return false;
        Body target = entity == body.entity ? body : body.phase.member(entity);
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
        private Body mate;
        private Body pair;
        private boolean wide;
        private boolean farmer;
        private double x;
        private double z;
        private int state;
        private ArrayList<Runnable> output;
        /** Source index and push of each entry, in arrival order. */
        private double[] pushes = NO_PUSHES;
        private int pushed;
        private final AtomicBoolean guestClaim;

        Body(CrowdPhase phase, int index) {
            this.phase = phase;
            this.index = index;
            guestClaim = index < 0 ? new AtomicBoolean() : null;
        }

        private void reset(Entity entity) {
            state = 0;
            wide = false;
            farmer = false;
            partner = null;
            mate = null;
            pair = null;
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

        /** Sources of one receiver can run at the same time. The receiver itself cannot: it is ordered with each. */
        private synchronized void addPush(int source, double px, double py, double pz) {
            int end = pushed;
            if (end == pushes.length) pushes = Arrays.copyOf(pushes, Math.max(16, 2 * end));
            // Keep list order. Entries mostly arrive in it.
            int at = end;
            for (; at > 0 && pushes[at - 4] > source; at -= 4) System.arraycopy(pushes, at - 4, pushes, at, 4);
            pushes[at] = source;
            pushes[at + 1] = px;
            pushes[at + 2] = py;
            pushes[at + 3] = pz;
            pushed = end + 4;
            if (end == 0 && entity instanceof Pushed target) target.fabrolia$pushes(this);
        }

        /** Applies the pushes of all bodies before {@code limit} in the list. No source may be running. */
        private boolean applyPushes(int limit) {
            if (pushed == 0) return false;
            double[] entries = pushes;
            int end = pushed, taken = 0;
            while (taken < end && entries[taken] < limit) taken += 4;
            if (taken == 0) return false;
            // push() reads and writes the velocity, which asks for pending pushes again.
            pushed = 0;
            if (entity instanceof Pushed target) target.fabrolia$pushes(null);
            for (int i = 0; i < taken; i += 4) entity.push(entries[i + 1], entries[i + 2], entries[i + 3]);
            if (taken != end) {
                System.arraycopy(entries, taken, entries, 0, end - taken);
                pushed = end - taken;
                if (entity instanceof Pushed target) target.fabrolia$pushes(this);
            }
            return true;
        }

        /** After the window: any worker, one body each. Leaves only the captured output. */
        private void finish() {
            applyPushes(Integer.MAX_VALUE);
            entity = null;
            partner = null;
            mate = null;
        }

        private void releasePushes() {
            if (pushed != 0 && entity instanceof Pushed holder) holder.fabrolia$pushes(null);
            pushed = 0;
        }

        /** After a failure, whatever stage it reached. */
        private void abandon() {
            releasePushes();
            entity = null;
            partner = null;
            mate = null;
            if (output != null) output.clear();
            phase.sent[index] = 0;
        }

        private boolean claim() {
            return index >= 0 ? phase.window.claim(index) : guestClaim.compareAndSet(false, true);
        }

        private void release() {
            if (index >= 0) phase.window.release(index);
            else guestClaim.set(false);
        }

        private void deliver() {
            if (phase.sent[index] == 0) return;
            for (Runnable action : output) RegionScheduler.runSuccessBodyIfHealthy(action);
            output.clear();
            phase.sent[index] = 0;
        }

        private boolean inside(double atX, double atZ) {
            return Math.abs(atX - x) <= ENVELOPE && Math.abs(atZ - z) <= ENVELOPE;
        }

        /** The plan compares scaled coordinates. Never claim a pair that its rounding could miss. */
        private boolean within(Body other, double blocks) {
            double limit = blocks - 0x1.0p-20;
            return Math.abs(x - other.x) <= limit && Math.abs(z - other.z) <= limit;
        }

        private boolean sharesPartner(Body other) {
            return partner != null && (partner == other || partner == other.partner) || other.partner == this
                    || mate == other || other.mate == this;
        }

        private boolean near(Body other) {
            return within(other, phase.reach);
        }
    }
}

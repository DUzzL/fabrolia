package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.timers.FunctionCallback;
import net.minecraft.world.level.timers.FunctionTagCallback;
import net.minecraft.world.level.timers.TimerCallback;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Lands Main's writes on a common grid boundary across all paced islands (order IDs only).
 *
 * <p>A write lands at boundary {@code B} when every island has finished all units before {@code B}
 * and none has started at or after {@code B}. Main publishes a ceiling at {@code B} to hold units
 * at/after {@code B} and optionally pull units below {@code B} forward.
 *
 * <p>Bounded waits (on timeout, falls back to plain fence semantics):
 * <ul>
 *   <li>W1 (head hold): holds islands at a tick boundary while a due Main-resident scheduled
 *       function or {@code #tick} function root has not finished for that tick.</li>
 *   <li>W2 (landing sync): Main waits up to {@link #SYNC_NANOS} for islands below the boundary
 *       (skipped for overloaded islands via {@link #cannotCatchUp} and for {@code #tick} roots).</li>
 *   <li>W3 (active landing hold): holds islands at/past the boundary while Main lands.</li>
 *   <li>W4 (detector sample hold): holds detector islands at world-time % 20 boundaries until their
 *       level publishes that tick's sample.</li>
 * </ul>
 * W1 and W4 share a per-island hold budget of {@link #HOLD_CAP_NANOS} refilling at 1/10 real time
 * (all-island fence time excluded); W3 has an independent per-landing cap of {@link #HOLD_CAP_NANOS}.
 * Single-island claims, Main-lane packets, autosave, topology, routed command blocks, and player
 * lifecycle fences do not land here.
 */
public final class LandingGate {
    public static final boolean ENABLED = OrderIds.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.landing", "true"));
    static final long HOLD_CAP_NANOS = 100_000_000L;
    static final long SYNC_NANOS = 150_000_000L;
    static final long HOLD_RETRY_NANOS = 250_000L;
    static final long DETECTOR_RECENT_NANOS = 2_000_000_000L;
    static final boolean DETECTORS = ENABLED && OrderIds.slotDetectors();
    static final long OPEN = Long.MAX_VALUE;
    static final long NO_TICK = Long.MAX_VALUE;
    /** Sentinel for an island on its own pace (classified by deadline rather than Main tick). */
    static final long OWN_PACE = Long.MIN_VALUE;
    /** {@link #admit} return value when a unit is neither due nor pulled. */
    static final long NOT_DUE = Long.MIN_VALUE;

    public enum Kind { NONE, TAIL, HEAD }

    static final int W1 = 0;
    static final int W3 = 1;
    static final int W4 = 2;
    private static final String[] REASONS = {"W1", "W3", "W4"};

    static final int COMPLETE = 0;
    static final int INCOMPLETE = 1;
    static final int PASSED = 2;
    static final int BLOCKED = 3;

    /** Published hold/pull state: units at/after {@code boundary} wait; units before {@code pull} start early. */
    record Ceiling(long tick, long boundary, long pull, boolean landing) {
        static final Ceiling NONE = new Ceiling(NO_TICK, OPEN, 0L, false);
    }

    private static boolean reaches(long unit, long deadline, long tick, long boundary) {
        return unit == OWN_PACE ? deadline >= boundary : unit >= tick;
    }

    /** W4: detector islands at/after {@code boundary} wait for {@code tick}. */
    record DetectorHold(long boundary, long tick) {
        static final DetectorHold NONE = new DetectorHold(OPEN, NO_TICK);
    }

    /** Accumulated all-island fence time; {@code openSince != 0} while a fence or landed window is active. */
    record FenceClock(long closedNanos, long openSince) {
        static final FenceClock ZERO = new FenceClock(0L, 0L);

        long at(long now) {
            return openSince == 0L ? closedNanos : closedNanos + Math.max(0L, now - openSince);
        }
    }

    /** Per-island gate state. Plain fields are confined to the pacer daemon. */
    public static final class Island {
        long budget = HOLD_CAP_NANOS;
        long budgetStamp;
        long holdStamp;
        long fenceStamp;
        long holdDeadline;
        long holdSince;
        long holdFence0;
        long holdCharged;
        int holdReason;
        long lastStartUnfenced = Long.MIN_VALUE;
        volatile long passDeadline;
        volatile long heldDeadline;
        volatile long pulledDeadline;
        /** Deadline currently being admitted by the pacer, or 0. */
        volatile long admitting;
        /** Highest deadline admitted by the gate. */
        volatile long started;
        /** Deadline of the last unit that ticked a daylight detector, or 0. */
        volatile long detectorSeen;

        boolean keepsPhase(long deadline) {
            return deadline != 0 && (heldDeadline == deadline || pulledDeadline == deadline);
        }
    }

    /** Classification totals from one scan of all paced islands against a boundary. */
    static final class Scan {
        int incomplete;
        int hopeless;
        int passed;
        int blocked;

        void reset() {
            incomplete = 0;
            hopeless = 0;
            passed = 0;
            blocked = 0;
        }

        void add(int state) {
            switch (state) {
                case INCOMPLETE -> incomplete++;
                case PASSED -> passed++;
                case BLOCKED -> blocked++;
                default -> { }
            }
        }
    }

    /** Server dependencies injected for unit testing. */
    interface Env {
        long nanoTime();
        long boundaryAfter(long instant);
        long boundaryAtOrBefore(long instant);
        void scan(long tick, long boundary, boolean fenced, Scan out);
        void waitStep(long limitNanos);
        void wakePacer();
        boolean fenceWindowHeld();
        boolean inScheduledFunctionCallback();
        long nextMainResidentTrigger();
    }

    /** Implemented on the server timer queue by the landing mixin. */
    public interface TimerAccess {
        long fabrolia$nextMainResidentTrigger(MinecraftServer server);
    }

    private static volatile LandingGate active;

    static LandingGate active() { return active; }
    static void install(LandingGate gate) { active = gate; }
    static void uninstall(LandingGate gate) { if (active == gate) active = null; }

    private final Env env;
    private final long installedAt;

    // Published to pacer daemon and scans.
    private volatile Ceiling ceiling = Ceiling.NONE;
    private volatile DetectorHold detector = DetectorHold.NONE;
    private volatile FenceClock fence = FenceClock.ZERO;
    private volatile Thread timerThread;

    // Physical Main only.
    private Thread main;
    private Kind marked = Kind.NONE;
    private boolean landing;
    private boolean drainingRouted;
    private int fenceDepth;
    private boolean windowClock;
    private long landingBoundary;
    private long timeoutsAtArm;
    private boolean passedSinceArm;
    private long ceilingTick = NO_TICK;
    private long mainTick;
    private long frameStart;
    private long nextWorldTick;
    private volatile long tickNanos = OrderSlotClock.SLOT_NANOS;
    private boolean normal;
    private long headTick = NO_TICK;
    private boolean functionTick;
    private boolean tickRootsDue;
    private boolean headStale = true;
    private boolean rearmPending;
    private final Scan scan = new Scan();

    // Counters, Main.
    private long tailLandings;
    private long headLandings;
    private long heldLandings;
    private long landingWaitNanos;
    private long landingWaitMaxNanos;
    private long landingBehind;
    private long syncTimeouts;
    private long hopelessWaits;
    private long exactLandings;
    private long inexactLandings;
    private long passedIslands;
    private long blockedIslands;
    private long headArms;
    private long detectorArms;
    private long abandonedLandings;
    private long windowLandings;
    private long windowInexact;
    private long landRoutedDrains;
    private long landRoutedCmds;
    private long landRoutedNanos;
    private long tickRootLandings;
    private long tickRootBehind;
    private long tickRootReleases;

    // Counters, pacer daemon (single writer), indexed by W1, W3, W4.
    private final AtomicLongArray holds = new AtomicLongArray(3);
    private final AtomicLongArray holdTimeouts = new AtomicLongArray(3);
    private final AtomicLongArray holdWallNanos = new AtomicLongArray(3);
    private final AtomicLongArray holdFencedNanos = new AtomicLongArray(3);
    private final AtomicLongArray holdChargedNanos = new AtomicLongArray(3);
    private final AtomicLongArray holdWallMaxNanos = new AtomicLongArray(3);
    private final AtomicLongArray holdWallMaxFenced = new AtomicLongArray(3);
    private final AtomicLongArray holdWallMaxAt = new AtomicLongArray(3);
    private final AtomicLongArray holdChargedMaxNanos = new AtomicLongArray(3);
    private final LongAdder pulledUnits = new LongAdder();
    private final LongAdder pulledNanos = new LongAdder();

    LandingGate(Env env) {
        this.env = env;
        this.installedAt = env.nanoTime();
    }

    long pullBoundary() { return ceiling.pull; }

    /**
     * Pacer admission check for one island unit: returns a hold delay (&gt; 0), {@link #NOT_DUE},
     * or {@code -earlyNanos} (&lt;= 0) to start immediately.
     */
    long admit(Island g, long unit, long deadline, long now, long levelDetectorTick) {
        if (deadline == 0) {
            endHoldIfAny(g, now);
            return 0L;
        }
        // Store admitting before reading ceiling (pairs with Main writing ceiling before scanning admitting).
        g.admitting = deadline;
        Ceiling c = ceiling;
        boolean due = deadline <= now;
        if (due && g.passDeadline != deadline) {
            int reason = -1;
            if (reaches(unit, deadline, c.tick, c.boundary)) {
                reason = c.landing ? W3 : W1;
            } else {
                DetectorHold d = detector;
                if (reaches(unit, deadline, d.tick, d.boundary) && levelDetectorTick < d.tick
                        && g.detectorSeen != 0 && deadline - g.detectorSeen <= DETECTOR_RECENT_NANOS) {
                    reason = W4;
                }
            }
            if (reason >= 0) {
                long hold = hold(g, deadline, now, reason);
                if (hold > 0) {
                    g.admitting = 0;
                    return hold;
                }
            }
        }
        endHoldIfAny(g, now);
        long early = 0L;
        if (!due) {
            long pull = c.pull;
            if (pull == 0 || deadline >= pull) {
                g.admitting = 0;
                return NOT_DUE;
            }
            early = deadline - now;
        }
        if (deadline > g.started) g.started = deadline;
        g.lastStartUnfenced = now - fence.at(now);
        g.admitting = 0;
        if (early > 0) {
            g.pulledDeadline = deadline;
            pulledUnits.increment();
            pulledNanos.add(early);
        }
        return -early;
    }

    private long hold(Island g, long deadline, long now, int reason) {
        long fenced = fence.at(now);
        if (g.holdDeadline != deadline || g.holdReason != reason) {
            if (g.holdDeadline != 0) endHold(g, now, fenced);
            if (reason != W3) {
                if (g.budgetStamp != 0) {
                    g.budget = Math.min(HOLD_CAP_NANOS, g.budget + Math.max(0L, now - g.budgetStamp) / 10);
                }
                g.budgetStamp = now;
            }
            g.holdDeadline = deadline;
            g.holdSince = now;
            g.holdFence0 = fenced;
            g.holdCharged = 0;
            g.holdReason = reason;
            holds.incrementAndGet(reason);
        } else {
            charge(g, now, fenced, reason);
        }
        g.holdStamp = now;
        g.fenceStamp = fenced;
        long paceWait = 0L;
        if (reason == W1 && g.lastStartUnfenced != Long.MIN_VALUE) {
            long paceFloor = g.lastStartUnfenced + tickNanos;
            long currU = now - fenced;
            if (paceFloor > currU) paceWait = paceFloor - currU;
        }
        long capLeft = reason == W3 ? HOLD_CAP_NANOS - g.holdCharged
                : Math.min(g.budget, HOLD_CAP_NANOS - g.holdCharged);
        long left = paceWait > 0 ? paceWait + Math.max(0L, capLeft) : capLeft;
        if (left <= 0) {
            holdTimeouts.incrementAndGet(g.holdReason);
            g.passDeadline = deadline;
            endHold(g, now, fenced);
            return 0L;
        }
        return Math.max(1_000L, Math.min(HOLD_RETRY_NANOS, left));
    }

    /** Charges elapsed hold time minus fence time and W1 catch-up cadence wait. */
    private void charge(Island g, long now, long fenced, int reason) {
        long prevU = g.holdStamp - g.fenceStamp;
        long currU = now - fenced;
        long unfenced = Math.max(0L, currU - prevU);
        long charged = unfenced;
        if (reason == W1 && g.lastStartUnfenced != Long.MIN_VALUE) {
            long paceFloor = g.lastStartUnfenced + tickNanos;
            if (paceFloor > prevU) charged = Math.max(0L, currU - Math.max(prevU, paceFloor));
        }
        long nonCharged = Math.max(0L, (now - g.holdStamp) - charged);
        if (reason != W3) {
            // W3 uses its own per-landing cap so one stall cannot starve later landings' W1/W4 budget.
            if (nonCharged > 0) g.budget = Math.min(HOLD_CAP_NANOS, g.budget + nonCharged / 10);
            if (charged > 0) g.budget -= charged;
            g.budgetStamp = now;
        }
        if (charged > 0) g.holdCharged += charged;
    }

    private void endHoldIfAny(Island g, long now) {
        if (g.holdDeadline != 0) endHold(g, now, fence.at(now));
    }

    private void endHold(Island g, long now, long fenced) {
        charge(g, now, fenced, g.holdReason);
        g.holdStamp = now;
        g.fenceStamp = fenced;
        int r = g.holdReason;
        long wall = now - g.holdSince;
        long fenceTime = fenced - g.holdFence0;
        holdWallNanos.addAndGet(r, wall);
        holdFencedNanos.addAndGet(r, fenceTime);
        holdChargedNanos.addAndGet(r, g.holdCharged);
        if (wall > holdWallMaxNanos.get(r)) {
            holdWallMaxNanos.set(r, wall);
            holdWallMaxFenced.set(r, fenceTime);
            holdWallMaxAt.set(r, now - installedAt);
        }
        if (g.holdCharged > holdChargedMaxNanos.get(r)) holdChargedMaxNanos.set(r, g.holdCharged);
        g.heldDeadline = g.holdDeadline;
        g.holdDeadline = 0;
    }

    /** Classifies one island against {@code boundary}; reads {@code admitting} before {@code started}. */
    static int classify(Island g, long next, boolean running, boolean blocked, long boundary) {
        long admitting = g.admitting;
        long started = g.started;
        if (started >= boundary) return PASSED;
        if (admitting != 0) return INCOMPLETE;
        boolean incomplete = running || (next != 0 && next < boundary);
        if (!incomplete) return COMPLETE;
        return blocked ? BLOCKED : INCOMPLETE;
    }

    /** Classifies one Main-clock island that completed {@code completed} against the start of {@code tick}. */
    static int classify(long completed, boolean running, boolean blocked, long tick) {
        if (completed >= tick) return PASSED;
        if (!running && completed == tick - 1) return COMPLETE;
        return blocked ? BLOCKED : INCOMPLETE;
    }

    /** True when an overloaded island is too far behind {@code tick} to catch up within {@link #SYNC_NANOS}. */
    static boolean cannotCatchUp(long completed, long tick, long unitNanos, long tickNanos) {
        long missing = tick - 1 - completed;
        return missing >= MainClock.OVERLOAD_LAG && unitNanos > tickNanos && missing * unitNanos > SYNC_NANOS;
    }

    private boolean onMain() { return main == Thread.currentThread(); }

    /** Physical Main, at the head of a frame, after runServer advanced the next tick time. */
    void beginMainFrame(boolean normalRate, long nanosPerTick, long overworldWallTime, long nextTickTime) {
        main = Thread.currentThread();
        normal = normalRate && nanosPerTick > 0;
        long period = nanosPerTick > 0 ? nanosPerTick : OrderSlotClock.SLOT_NANOS;
        if (period != tickNanos) {
            tickNanos = period;
            if (!landing) clearCeiling();
            detector = DetectorHold.NONE;
        }
        mainTick = overworldWallTime + 1;
        nextWorldTick = mainTick;
        frameStart = nextTickTime - tickNanos;
        timerThread = null;
        rearmPending = false;
        marked = Kind.NONE;
        if (!env.fenceWindowHeld()) {
            if (landing) {
                landing = false;
                abandonedLandings++;
                clearCeiling();
            }
            fenceDepth = 0;
            windowClock = false;
            FenceClock f = fence;
            if (f.openSince != 0) fence = new FenceClock(f.at(env.nanoTime()), 0L);
        }
        if (!landing && ceiling.boundary != OPEN && (!normal || ceilingTick < mainTick)) clearCeiling();
        DetectorHold d = detector;
        if (d.tick != NO_TICK && (!normal || d.tick < mainTick)) detector = DetectorHold.NONE;
    }

    void mark(Kind kind) { if (onMain()) marked = kind; }

    void beginTimerTick() { if (onMain()) timerThread = Thread.currentThread(); }

    void endTimerTick(long currentTick) {
        if (!onMain()) return;
        timerThread = null;
        mainTick = currentTick;
        nextWorldTick = currentTick + 1;
        if (headStale || headTick <= currentTick) {
            headTick = env.nextMainResidentTrigger();
            headStale = false;
        }
        rearmPending = true;
    }

    void afterWorldClock() {
        if (!onMain() || !rearmPending) return;
        rearmPending = false;
        if (!landing) rearm();
    }

    void scheduled(long trigger) {
        if (!onMain()) return;
        if (trigger < headTick) headTick = trigger;
        if (!landing && timerThread == null) rearm();
    }

    void timerRemoved() {
        if (!onMain()) return;
        if (timerThread != null) {
            headStale = true;
            return;
        }
        headTick = env.nextMainResidentTrigger();
        headStale = false;
        if (!landing) rearm();
    }

    Kind takeKind() {
        Kind kind = marked;
        marked = Kind.NONE;
        if (kind == Kind.NONE && (headTimeBase() || (functionTick && !drainingRouted))) kind = Kind.HEAD;
        return kind;
    }

    void beginFunctionTick(boolean residentRoots) {
        if (!onMain()) return;
        tickRootsDue = ENABLED && residentRoots;
        functionTick = tickRootsDue;
    }

    /** Advances the ceiling after {@code #tick} roots unless a Main-resident scheduled function is due this tick. */
    void endFunctionTick() {
        if (!onMain() || !functionTick) return;
        functionTick = false;
        if (landing || !normal || headStale || headTick <= mainTick) return;
        long now = env.nanoTime();
        long own = env.boundaryAtOrBefore(frameStart);
        Ceiling current = ceiling;
        boolean exact = own != 0 && current.boundary == own && ceilingTick == mainTick && !broken();
        long next = exact ? own + tickNanos : env.boundaryAtOrBefore(frameStart + tickNanos);
        if (next != 0 && (exact || next > now)) {
            if (!exact) {
                timeoutsAtArm = mainTimeouts();
                passedSinceArm = false;
            }
            ceilingTick = mainTick + 1;
            ceiling = new Ceiling(ceilingTick, next, 0L, false);
            headArms++;
        } else {
            clearCeiling();
        }
        tickRootReleases++;
        env.wakePacer();
    }

    private boolean headDue(long tick) { return headTick == tick || tickRootsDue; }

    /** True when this thread runs a scheduled function of the server timer queue. */
    boolean headTimeBase() {
        return !drainingRouted
                && (timerThread == Thread.currentThread() || (onMain() && env.inScheduledFunctionCallback()));
    }

    private boolean broken() { return mainTimeouts() != timeoutsAtArm || passedSinceArm; }

    private long mainTimeouts() { return holdTimeouts.get(W1) + holdTimeouts.get(W3); }

    private void clearCeiling() { if (ceiling != Ceiling.NONE) ceiling = Ceiling.NONE; }

    private void armDetector(long tick, long boundary) {
        if (!DETECTORS || Math.floorMod(tick, 20L) != 0 || detector.tick == tick) return;
        detector = new DetectorHold(boundary, tick);
        detectorArms++;
    }

    /**
     * Re-evaluates ceiling and detector hold after a landing, timer tick, or schedule change.
     * Consecutive Main ticks advance an exact boundary by one tick; otherwise arms the next
     * scheduled tick's boundary if it lies ahead.
     */
    private void rearm() {
        if (!normal) {
            clearCeiling();
            detector = DetectorHold.NONE;
            return;
        }
        long now = env.nanoTime();
        Ceiling current = ceiling;
        if (current.boundary != OPEN && !broken()) {
            if (ceilingTick >= nextWorldTick) {
                armDetector(ceilingTick, current.boundary);
                if (current.landing) ceiling = new Ceiling(ceilingTick, current.boundary, 0L, false);
                return;
            }
            long chained = current.boundary + tickNanos;
            long tick = ceilingTick + 1;
            armDetector(tick, chained);
            if (headDue(tick)) {
                ceilingTick = tick;
                ceiling = new Ceiling(tick, chained, 0L, false);
                headArms++;
                return;
            }
            clearCeiling();
            return;
        }
        long nominal = frameStart + (nextWorldTick - mainTick) * tickNanos;
        long boundary = env.boundaryAtOrBefore(nominal);
        boolean ahead = boundary != 0 && boundary > now;
        if (ahead) armDetector(nextWorldTick, boundary);
        if (ahead && headDue(nextWorldTick)) {
            timeoutsAtArm = mainTimeouts();
            passedSinceArm = false;
            ceilingTick = nextWorldTick;
            ceiling = new Ceiling(ceilingTick, boundary, 0L, false);
            headArms++;
            return;
        }
        clearCeiling();
    }

    boolean fenceClockOpen() { return fence.openSince != 0; }

    private void openFenceClock() {
        if (fenceDepth++ == 0) {
            FenceClock f = fence;
            if (f.openSince == 0) fence = new FenceClock(f.closedNanos, Math.max(1L, env.nanoTime()));
        }
    }

    private void closeFenceClock() {
        if (fenceDepth > 0 && --fenceDepth == 0) {
            FenceClock f = fence;
            if (f.openSince != 0) fence = new FenceClock(f.at(env.nanoTime()), 0L);
        }
    }

    void beginLevelQuiesce() { if (onMain()) openFenceClock(); }
    void endLevelQuiesce() { if (onMain()) closeFenceClock(); }

    void beforeGlobalFence() {
        if (!onMain()) return;
        if (!drainingRouted) {
            Kind kind = takeKind();
            if (kind != Kind.NONE) land(kind);
        }
        openFenceClock();
    }

    void fenceHeld() {
        if (!onMain() || !landing || drainingRouted) return;
        recordLandingScan(true);
    }

    void afterGlobalFence() {
        if (!onMain()) return;
        closeFenceClock();
        if (!landing || drainingRouted) return;
        finishLanding();
    }

    /** Starts a command-state window landing; returns true if this call started a landing. */
    boolean windowBegins() {
        if (!onMain() || landing || drainingRouted) return false;
        Kind kind = takeKind();
        if (kind == Kind.NONE) return false;
        land(kind);
        if (landing) {
            windowLandings++;
            // Exclude window hold time from island budgets; closed by windowEnded or the completing fence.
            openFenceClock();
            windowClock = true;
        }
        return landing;
    }

    void windowHeld() {
        if (!onMain() || !landing) return;
        recordLandingScan(false);
    }

    void windowEnded() {
        if (!onMain() || !landing) return;
        finishLanding();
    }

    private void recordLandingScan(boolean fenced) {
        scan.reset();
        env.scan(ceilingTick, landingBoundary, fenced, scan);
        if (scan.incomplete == 0 && scan.passed == 0) {
            exactLandings++;
        } else {
            inexactLandings++;
            if (!fenced) windowInexact++;
            passedIslands += scan.passed;
            if (scan.passed > 0) passedSinceArm = true;
        }
    }

    private void finishLanding() {
        if (windowClock) {
            windowClock = false;
            closeFenceClock();
        }
        landing = false;
        if (!rearmPending) {
            rearm();
        } else {
            Ceiling c = ceiling;
            if (c.landing) ceiling = new Ceiling(c.tick, c.boundary, 0L, false);
        }
        env.wakePacer();
    }

    /** Lands a write of {@code kind} on a common boundary across all paced islands. */
    void land(Kind kind) {
        if (kind == Kind.NONE || landing || !normal) return;
        long now = env.nanoTime();
        long tick = kind == Kind.HEAD ? mainTick : nextWorldTick;
        Ceiling held = ceiling;
        boolean atHeld = held.boundary != OPEN && ceilingTick == tick && !broken();
        long boundary;
        if (atHeld) {
            boundary = held.boundary;
        } else {
            long onMain = MainClock.boundaryOf(tick);
            boundary = onMain != 0 ? onMain : env.boundaryAfter(now);
            if (boundary == 0) return;
            timeoutsAtArm = mainTimeouts();
            passedSinceArm = false;
            ceilingTick = tick;
        }
        landing = true;
        landingBoundary = boundary;
        boolean pulling = boundary > now;
        boolean done = false;
        try {
            ceiling = new Ceiling(tick, boundary, pulling ? boundary : 0L, true);
            if (pulling) env.wakePacer();
            int behind = -1;
            long limit = now + SYNC_NANOS;
            while (true) {
                scan.reset();
                env.scan(tick, boundary, false, scan);
                if (behind < 0) behind = scan.incomplete + scan.passed;
                if (scan.incomplete == 0) break;
                if (functionTick) {
                    tickRootBehind++;
                    break;
                }
                if (scan.hopeless == scan.incomplete) {
                    hopelessWaits++;
                    break;
                }
                if (env.nanoTime() - limit > 0) {
                    syncTimeouts++;
                    break;
                }
                env.waitStep(limit);
            }
            if (pulling) ceiling = new Ceiling(tick, boundary, 0L, true);
            long waited = env.nanoTime() - now;
            if (kind == Kind.HEAD) headLandings++; else tailLandings++;
            if (functionTick) tickRootLandings++;
            if (atHeld) heldLandings++;
            if (scan.passed > 0) passedSinceArm = true;
            blockedIslands += scan.blocked;
            landingBehind += behind;
            landingWaitNanos += waited;
            if (waited > landingWaitMaxNanos) landingWaitMaxNanos = waited;
            done = true;
        } finally {
            if (!done) {
                landing = false;
                clearCeiling();
            }
        }
    }

    String describe() {
        StringBuilder b = new StringBuilder(512);
        b.append(" landing=1 landTail=").append(tailLandings).append(" landHead=").append(headLandings)
                .append(" landAtHeld=").append(heldLandings).append(" landExact=").append(exactLandings)
                .append(" landInexact=").append(inexactLandings).append(" landPassed=").append(passedIslands)
                .append(" landBlocked=").append(blockedIslands).append(" landAbandoned=").append(abandonedLandings)
                .append(" landWaitMicros=").append(landingWaitNanos / 1000)
                .append(" landWaitMaxMicros=").append(landingWaitMaxNanos / 1000)
                .append(" landBehind=").append(landingBehind).append(" landSyncTimeouts=").append(syncTimeouts)
                .append(" landHopeless=").append(hopelessWaits)
                .append(" landHeadArms=").append(headArms).append(" landDetArms=").append(detectorArms)
                .append(" landPulled=").append(pulledUnits.sum())
                .append(" landPulledMicros=").append(pulledNanos.sum() / 1000)
                .append(" landWindow=").append(windowLandings)
                .append(" landWindowInexact=").append(windowInexact)
                .append(" landRoutedDrains=").append(landRoutedDrains)
                .append(" landRoutedCmds=").append(landRoutedCmds)
                .append(" landRoutedMicros=").append(landRoutedNanos / 1000)
                .append(" landTickRoots=").append(tickRootLandings)
                .append(" landTickRootBehind=").append(tickRootBehind)
                .append(" landTickRootReleases=").append(tickRootReleases);
        for (int r = 0; r < 3; r++) {
            String p = " hold" + REASONS[r];
            b.append(p).append("=").append(holds.get(r))
                    .append(p).append("Timeouts=").append(holdTimeouts.get(r))
                    .append(p).append("WallMicros=").append(holdWallNanos.get(r) / 1000)
                    .append(p).append("FencedMicros=").append(holdFencedNanos.get(r) / 1000)
                    .append(p).append("ChargedMicros=").append(holdChargedNanos.get(r) / 1000)
                    .append(p).append("WallMaxMicros=").append(holdWallMaxNanos.get(r) / 1000)
                    .append(p).append("WallMaxFencedMicros=").append(holdWallMaxFenced.get(r) / 1000)
                    .append(p).append("WallMaxAtMs=").append(holdWallMaxAt.get(r) / 1_000_000)
                    .append(p).append("ChargedMaxMicros=").append(holdChargedMaxNanos.get(r) / 1000);
        }
        return b.toString();
    }

    public static String diagnostics() {
        LandingGate gate = active;
        return gate == null ? " landing=0" : gate.describe();
    }

    public static void beginFrame(MinecraftServer server, long nanosPerTick) {
        LandingGate gate = active;
        if (gate == null) return;
        var rate = server.tickRateManager();
        var overworld = server.overworld();
        gate.beginMainFrame(rate.runsNormally() && !rate.isSprinting(), nanosPerTick,
                overworld == null ? gate.mainTick - 1 : IslandClock.wallTime(overworld),
                server.getNextTickTime());
    }

    public static void functionTickBegins(boolean residentRoots) {
        LandingGate gate = active;
        if (gate != null) gate.beginFunctionTick(residentRoots);
    }

    public static void functionTickEnds() {
        LandingGate gate = active;
        if (gate != null) gate.endFunctionTick();
    }

    public static void markTail() {
        LandingGate gate = active;
        if (gate != null) gate.mark(Kind.TAIL);
    }

    public static void clearMark() {
        LandingGate gate = active;
        if (gate != null) gate.mark(Kind.NONE);
    }

    public static void timerTickBegins() {
        LandingGate gate = active;
        if (gate != null) gate.beginTimerTick();
    }

    public static void timerTickEnds(MinecraftServer server) {
        LandingGate gate = active;
        if (gate == null) return;
        var overworld = server.overworld();
        if (overworld != null) gate.endTimerTick(IslandClock.wallTime(overworld));
    }

    public static void levelPublished(ServerLevel level) {
        LandingGate gate = active;
        if (gate == null) return;
        long time = IslandClock.wallTime(level);
        OrderIds.levelPublishedTick(level, time);
        gate.afterWorldClock();
        // Mark arrivals before publish so the first unit of a player's island orders after observer commands.
        PlayerTickOrder.markArrivals(level.getServer(), time);
        MainClock.publish(level.getServer(), time);
    }

    public static void timerScheduled(Object queue, long time, TimerCallback<?> callback) {
        LandingGate gate = active;
        if (gate == null) return;
        MinecraftServer server = RegionScheduler.getServer();
        if (server == null || server.getScheduledEvents() != queue || !mainResident(server, callback)) return;
        gate.scheduled(time);
    }

    public static void timerRemoved(Object queue) {
        LandingGate gate = active;
        if (gate == null) return;
        MinecraftServer server = RegionScheduler.getServer();
        if (server != null && server.getScheduledEvents() == queue) gate.timerRemoved();
    }

    /** True for function callbacks running on Main (island loops run on islands). */
    public static boolean mainResident(MinecraftServer server, TimerCallback<?> callback) {
        return callback instanceof FunctionTagCallback
                || (callback instanceof FunctionCallback fc && !IslandFunctionHead.islandLoop(server, fc.functionId()));
    }

    public static void globalFenceBegins() {
        LandingGate gate = active;
        if (gate != null) gate.beforeGlobalFence();
    }

    public static void globalFenceHeld() {
        LandingGate gate = active;
        if (gate != null) gate.fenceHeld();
    }

    public static boolean commandStateLandingBegins() {
        LandingGate gate = active;
        return gate != null && gate.windowBegins();
    }

    public static void commandStateLandingHeld() {
        LandingGate gate = active;
        if (gate != null) gate.windowHeld();
    }

    public static void commandStateLandingEnds() {
        LandingGate gate = active;
        if (gate != null) gate.windowEnded();
    }

    public static void globalFenceReleased() {
        LandingGate gate = active;
        if (gate != null) gate.afterGlobalFence();
    }

    public static void levelQuiesceBegins() {
        LandingGate gate = active;
        if (gate != null) gate.beginLevelQuiesce();
    }

    public static void levelQuiesceEnds() {
        LandingGate gate = active;
        if (gate != null) gate.endLevelQuiesce();
    }

    /** Delay base for a write into an island's scheduled ticks; head-of-tick writes count from the next unit. */
    public static long delayBase(long tagNow) {
        LandingGate gate = active;
        return gate != null && gate.headTimeBase() ? tagNow + 1 : tagNow;
    }

    /** Preserves deadline phase after a held or pulled unit without skipping past an active ceiling. */
    public static long keepPhase(Island g, long completedDeadline, long next, long end, long tickNanos,
                                 boolean chain) {
        LandingGate gate = active;
        if (chain || gate == null || completedDeadline == 0) return next;
        long boundary = gate.ceiling.boundary;
        long kept = completedDeadline + tickNanos;
        if (!g.keepsPhase(completedDeadline)) {
            if (boundary == OPEN || kept >= boundary + tickNanos || next < boundary + tickNanos) return next;
        }
        if (end - kept >= tickNanos && IslandTickUnit.wallCatchUp(end - kept, tickNanos)) return kept;
        if (end - kept >= tickNanos) {
            long limit = boundary != OPEN ? Math.min(end, boundary) : end;
            if (limit - kept >= tickNanos) kept += ((limit - kept) / tickNanos) * tickNanos;
        }
        return kept;
    }

    /** Production server environment. */
    static final class ServerEnv implements Env {
        private final OrderSlotClock clock;

        ServerEnv(OrderSlotClock clock) { this.clock = clock; }

        @Override
        public long nanoTime() { return System.nanoTime(); }

        @Override
        public long boundaryAfter(long instant) {
            var frame = clock.frame();
            if (frame == null || frame.sprinting()) return 0;
            long slotNanos = frame.slotNanos();
            return frame.originNanos() + (Math.floorDiv(instant - frame.originNanos(), slotNanos) + 1) * slotNanos;
        }

        @Override
        public long boundaryAtOrBefore(long instant) {
            var frame = clock.frame();
            if (frame == null || frame.sprinting()) return 0;
            long slotNanos = frame.slotNanos();
            return frame.originNanos() + Math.floorDiv(instant - frame.originNanos(), slotNanos) * slotNanos;
        }

        @Override
        public void scan(long tick, long boundary, boolean fenced, Scan out) {
            for (RegionizedServer rs : RegionScheduler.publishedLevels()) {
                if (!rs.asyncActive) continue;
                for (IslandRegistry.PIsland island : rs.islandRegistry.identitySnapshot()) {
                    if (island.retired || !TemporalControl.pacedNormally(rs, island)) continue;
                    long next = island.nextDeadlineNanos;
                    // An island waiting on Main's tick cannot start before Main publishes: complete here.
                    if (!fenced && MainClock.holds(island) && !island.unitInFlight()) {
                        out.add(COMPLETE);
                        continue;
                    }
                    boolean onMainsClock = MainClock.paces(rs, island);
                    if (fenced) {
                        int cls = onMainsClock ? classify(island.logicalTick, false, false, tick)
                                : classify(OrderIds.landing(island), next, false, false, boundary);
                        if (cls != COMPLETE && ClockTrace.ENABLED) {
                            ClockTrace.landingScan(island, cls, boundary, next, OrderIds.landing(island).started);
                        }
                        out.add(cls);
                        continue;
                    }
                    boolean running = island.unitInFlight();
                    boolean blocked = IslandCommands.mainHolds(island)
                            || (!running && (island.mainInterest() || MainClock.heldForRebuild(rs, island)));
                    int state = onMainsClock ? classify(island.logicalTick, running, blocked, tick)
                            : classify(OrderIds.landing(island), next, running, blocked, boundary);
                    out.add(state);
                    if (state == INCOMPLETE && onMainsClock && cannotCatchUp(island.logicalTick, tick,
                            island.emaUnitNanos, MainClock.period(Long.MAX_VALUE))) {
                        out.hopeless++;
                    }
                }
            }
        }

        @Override
        public void waitStep(long limitNanos) {
            IslandCommands.drainMainChunkServices();
            if (IslandCommands.hasRoutedPending()) {
                LandingGate gate = active;
                if (gate != null) gate.drainingRouted = true;
                long cmds0 = IslandCommands.BATCH_EXECUTED.sum();
                long t0 = System.nanoTime();
                long ran;
                try {
                    IslandCommands.drainRoutedBatchUntil(limitNanos);
                } finally {
                    ran = IslandCommands.BATCH_EXECUTED.sum() - cmds0;
                    if (gate != null) {
                        gate.drainingRouted = false;
                        gate.landRoutedDrains++;
                        gate.landRoutedCmds += ran;
                        gate.landRoutedNanos += System.nanoTime() - t0;
                    }
                }
                RegionScheduler.throwWorkerFailureIfAny();
                if (ran > 0) return;
            } else {
                RegionScheduler.throwWorkerFailureIfAny();
            }
            LockSupport.parkNanos(20_000L);
        }

        @Override
        public void wakePacer() { TemporalControl.PACER.wake(); }

        @Override
        public boolean fenceWindowHeld() { return IslandCommands.fenceWindowHeld(); }

        @Override
        public boolean inScheduledFunctionCallback() { return IslandCommands.inMainScheduledFunctionCallback(); }

        @Override
        public long nextMainResidentTrigger() {
            MinecraftServer server = RegionScheduler.getServer();
            if (server == null || !(server.getScheduledEvents() instanceof TimerAccess access)) return NO_TICK;
            return access.fabrolia$nextMainResidentTrigger(server);
        }
    }
}

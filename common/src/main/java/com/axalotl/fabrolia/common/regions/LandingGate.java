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
 * Write landing (order IDs only): Main's writes land on a common grid boundary of all islands.
 *
 * <p>A write lands at boundary {@code B} when every island has completed all units with a deadline
 * before {@code B} and no island has started a unit with a deadline at or after it. Main sets the
 * ceiling to {@code B}: due units at or beyond the ceiling do not start, units below it are pulled
 * forward. A tick without a write has no ceiling, so no island waits in it.
 *
 * <p>The waits this adds to requirement (c), each bounded, counted, and on timeout the FIX8
 * behaviour (the write lands for that island as before):
 * <ul>
 *   <li>W1, head hold: a Main-resident scheduled function is due in Main's next tick; islands whose
 *       deadline is at or after that tick's boundary wait until its timer queue has run.</li>
 *   <li>W2, landing sync: Main waits at most {@link #SYNC_NANOS} until every island completed its
 *       units below the boundary, then takes the plain fence. An overloaded island that cannot get
 *       there in this time is not waited for ({@link #cannotCatchUp}).</li>
 *   <li>W3, hold during a landing: an island whose deadline passed the boundary while Main lands.</li>
 *   <li>W4, detector sample hold: an island that ticks a daylight detector waits at the boundary of
 *       Main's tick with world time divisible by 20 until its own level published that tick's
 *       sample.</li>
 *   <li>P, pulled start: during a landing whose boundary lies ahead, a unit below it starts at once
 *       and keeps its deadline.</li>
 * </ul>
 * W1, W3 and W4 are paid from one per-island budget: at most {@link #HOLD_CAP_NANOS} at a stretch,
 * refilled at a tenth of real time. Time in which an all-island fence holds the island is not
 * charged; the fence holds it anyway. A unit whose budget runs out starts; its write then lands as
 * in FIX8 and the next landing takes a fresh boundary.
 *
 * <p>FIX11 c2 (B): the Main-resident {@code #tick} function roots are head writes too. Vanilla runs
 * {@code ServerFunctionManager.tick} before any level ticks, so in tick T every {@code #tick}
 * function runs before every block tick of T. While such roots exist, the look-ahead ceiling of
 * the next tick is armed every tick (W1), their fence or command-state window lands at the
 * boundary of the tick Main executes, and the ceiling moves on as soon as the function tick ended
 * (or after the timer queue, when a Main-resident scheduled function is due in the same tick).
 * Main does not sync-wait for islands in these landings (no W2): an island still running its unit
 * below the boundary is waited for by the fence's or window's claims, and an island that lags
 * runs on its own timeline.
 *
 * <p>Ticks, not times, say where an island on Main's clock stands. When Main moves its schedule (a late
 * server skips ticks, a paused game goes on), the deadlines given out after it lie far beyond a ceiling
 * raised before it, although nothing ran in between: such an island seemed complete, so Main's writes
 * landed ticks early in it, and it waited out W1 for writes it had long received.
 *
 * <p>Not landed (plain fences as before): single-island Main claims, Main-lane packets, autosave,
 * topology, routed command blocks and player lifecycle fences.
 */
public final class LandingGate {
    public static final boolean ENABLED = OrderIds.ENABLED
            && Boolean.parseBoolean(System.getProperty("fabrolia.landing", "true"));
    /** Longest hold of an island at a stretch (fence time excluded), and the size of its budget. */
    static final long HOLD_CAP_NANOS = 100_000_000L;
    /** Longest time Main waits for islands to complete below a boundary. */
    static final long SYNC_NANOS = 150_000_000L;
    static final long HOLD_RETRY_NANOS = 250_000L;
    /** An island counts as holding a daylight detector this long after one ticked in it. */
    static final long DETECTOR_RECENT_NANOS = 2_000_000_000L;
    /**
     * Daylight detectors sample in the island unit of Main's tick with world time divisible by 20,
     * with the inputs of that tick: detector islands wait for them (W4).
     */
    static final boolean DETECTORS = ENABLED && OrderIds.slotDetectors();
    static final long OPEN = Long.MAX_VALUE;
    static final long NO_TICK = Long.MAX_VALUE;
    /** For {@link #admit}: the unit of an island with a pace of its own, which only its deadline places. */
    static final long OWN_PACE = Long.MIN_VALUE;
    /** {@link #admit}: the unit is neither due nor pulled. */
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

    /**
     * What holds and what pulls, published as one object. Due units at or after {@code boundary},
     * the start of {@code tick}, do not start; units with a deadline before {@code pull} (0 = no
     * pull) start now. {@code landing}: Main is landing a write at this boundary right now.
     */
    record Ceiling(long tick, long boundary, long pull, boolean landing) {
        static final Ceiling NONE = new Ceiling(NO_TICK, OPEN, 0L, false);
    }

    /** Whether a unit lies at or after the start of a tick. */
    private static boolean reaches(long unit, long deadline, long tick, long boundary) {
        return unit == OWN_PACE ? deadline >= boundary : unit >= tick;
    }

    /** W4: detector islands with a deadline at or after {@code boundary} wait for {@code tick}. */
    record DetectorHold(long boundary, long tick) {
        static final DetectorHold NONE = new DetectorHold(OPEN, NO_TICK);
    }

    /** Accumulated time of all-island fences; {@code openSince} != 0 while one is in force. */
    record FenceClock(long closedNanos, long openSince) {
        static final FenceClock ZERO = new FenceClock(0L, 0L);

        long at(long now) {
            return openSince == 0L ? closedNanos : closedNanos + Math.max(0L, now - openSince);
        }
    }

    /** Per-island gate state. The plain fields are confined to the pacer daemon. */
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
        /** Unfenced timestamp of the last unit admitted for this island, or {@link Long#MIN_VALUE}. */
        long lastStartUnfenced = Long.MIN_VALUE;
        /** Deadline of the unit that passes after its budget ran out (FIX8 behaviour for it). */
        volatile long passDeadline;
        /** Deadline of the unit the gate held; its completion keeps the deadline phase. */
        volatile long heldDeadline;
        /** Deadline of the unit a landing pulled forward; its completion keeps the deadline phase. */
        volatile long pulledDeadline;
        /** Deadline of the unit the pacer is admitting right now, 0 otherwise. */
        volatile long admitting;
        /** Highest deadline of a unit the gate let start. */
        volatile long started;
        /** Deadline of the last unit in which a daylight detector ticked, 0 = never. */
        volatile long detectorSeen;

        boolean keepsPhase(long deadline) {
            return deadline != 0 && (heldDeadline == deadline || pulledDeadline == deadline);
        }
    }

    /** Result of one scan of every paced island against a boundary. */
    static final class Scan {
        int incomplete;
        /** Those of the incomplete islands that no wait can complete. */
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

    /** What the gate needs from the server; replaced by a fake in unit tests. */
    interface Env {
        long nanoTime();

        /** The first grid boundary after {@code instant}, or 0 without a wall grid. */
        long boundaryAfter(long instant);

        /** The grid boundary at or before {@code instant}, or 0 without a wall grid. */
        long boundaryAtOrBefore(long instant);

        /**
         * Classify every paced island against {@code boundary}, the start of {@code tick};
         * {@code fenced}: under the fence.
         */
        void scan(long tick, long boundary, boolean fenced, Scan out);

        /**
         * One step of Main's landing wait: service Main, surface worker failures, park briefly. A
         * routed body starts only before {@code limitNanos} (the end of the sync wait), so the wait
         * ends at most one routed body past its bound (FIX11 26.4, item 5).
         */
        void waitStep(long limitNanos);

        void wakePacer();

        boolean fenceWindowHeld();

        boolean inScheduledFunctionCallback();

        /** Earliest trigger of a queued Main-resident function, or {@link #NO_TICK}. */
        long nextMainResidentTrigger();
    }

    /** Implemented on the server timer queue by the landing mixin. */
    public interface TimerAccess {
        long fabrolia$nextMainResidentTrigger(MinecraftServer server);
    }

    private static volatile LandingGate active;

    static LandingGate active() {
        return active;
    }

    static void install(LandingGate gate) {
        active = gate;
    }

    static void uninstall(LandingGate gate) {
        if (active == gate) active = null;
    }

    private final Env env;
    private final long installedAt;

    // ---- published to the pacer daemon and the scans
    private volatile Ceiling ceiling = Ceiling.NONE;
    private volatile DetectorHold detector = DetectorHold.NONE;
    private volatile FenceClock fence = FenceClock.ZERO;
    // The thread that ticks the server timer queue right now (physical Main), else null.
    private volatile Thread timerThread;

    // ---- physical Main only
    private Thread main;
    private Kind marked = Kind.NONE;
    private boolean landing;
    private boolean drainingRouted;
    private int fenceDepth;
    // FIX11 c2 (review I1): a landed command-state window opened the fence clock; the window's end,
    // or the fence that completes its landing, closes it.
    private boolean windowClock;
    private long landingBoundary;
    // Main-ceiling hold timeouts when the ceiling in force was armed, and whether an island was
    // seen past it since: either one means the ceiling is no longer an exact boundary.
    private long timeoutsAtArm;
    private boolean passedSinceArm;
    // The Main tick whose world phases follow the ceiling: every Main write before them lands there.
    private long ceilingTick = NO_TICK;
    // Game time and scheduled start of the frame Main executes.
    private long mainTick;
    private long frameStart;
    // The next Main tick whose world phases have not begun (its timer queue has not run).
    private long nextWorldTick;
    private volatile long tickNanos = OrderSlotClock.SLOT_NANOS;
    private boolean normal;
    // Earliest game tick with a due Main-resident scheduled function.
    private long headTick = NO_TICK;
    // FIX11 c2 (B): Main runs Main-resident #tick roots in the function tick in progress, and ran
    // them in the last one (the look-ahead prediction for the next tick).
    private boolean functionTick;
    private boolean tickRootsDue;
    private boolean headStale = true;
    // The timer queue of the frame's tick ran; the ceiling moves once the overworld published.
    private boolean rearmPending;
    private final Scan scan = new Scan();

    // ---- counters, Main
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
    // FIX11 c2 (D): routed batches drained inside a landing's wait (IMPULSE waitStep), their
    // routed bodies and their wall time.
    private long landRoutedDrains;
    private long landRoutedCmds;
    private long landRoutedNanos;
    // FIX11 c2 (B): function-tick landings, those that found islands below the boundary (not
    // waited for), and ceilings moved on right after the function tick.
    private long tickRootLandings;
    private long tickRootBehind;
    private long tickRootReleases;

    // ---- counters, pacer daemon (single writer), per reason W1, W3, W4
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

    // ------------------------------------------------------------------ island side (pacer daemon)

    /** The boundary below which a landing pulls units now, or 0. */
    long pullBoundary() {
        return ceiling.pull;
    }

    /**
     * Pacer daemon, for the next unit of an island with {@code deadline}: a hold delay (&gt; 0),
     * {@link #NOT_DUE}, or minus the nanos by which a unit that starts now starts early.
     * {@code unit} is its tick on Main's clock, or {@link #OWN_PACE}. {@code levelDetectorTick} is the
     * last tick whose detector sample the island's level published ({@link Long#MAX_VALUE} for a level
     * without detector slots).
     */
    long admit(Island g, long unit, long deadline, long now, long levelDetectorTick) {
        if (deadline == 0) {
            endHoldIfAny(g, now);
            return 0L;
        }
        // Published before the ceiling is read: Main writes the ceiling before it reads this, so
        // either Main sees this admission or this admission sees Main's ceiling.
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

    /** Charges the hold time since the last visit, minus fence time and catch-up cadence wait. */
    private void charge(Island g, long now, long fenced, int reason) {
        long prevU = g.holdStamp - g.fenceStamp;
        long currU = now - fenced;
        long unfenced = Math.max(0L, currU - prevU);
        long charged = unfenced;
        if (reason == W1 && g.lastStartUnfenced != Long.MIN_VALUE) {
            long paceFloor = g.lastStartUnfenced + tickNanos;
            if (paceFloor > prevU) {
                charged = Math.max(0L, currU - Math.max(prevU, paceFloor));
            }
        }
        long nonCharged = Math.max(0L, (now - g.holdStamp) - charged);
        if (reason != W3) {
            // Active landings (W3) are bounded per landing by HOLD_CAP_NANOS and SYNC_NANOS;
            // keep their hold cap independent of the W1/W4 refill budget so one stall cannot
            // starve every subsequent landing for a full second. Time under an all-island fence
            // and W1 catch-up waits within one tick of the island's last unit start are excluded
            // from the W1/W4 charge and count toward real-time budget refill.
            if (nonCharged > 0) g.budget = Math.min(HOLD_CAP_NANOS, g.budget + nonCharged / 10);
            if (charged > 0) g.budget -= charged;
            g.budgetStamp = now;
        }
        if (charged > 0) {
            g.holdCharged += charged;
        }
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

    /**
     * One island against {@code boundary}. Reads {@code admitting} before {@code started}: the
     * pacer writes {@code started} before it clears {@code admitting}.
     */
    static int classify(Island g, long next, boolean running, boolean blocked, long boundary) {
        long admitting = g.admitting;
        long started = g.started;
        if (started >= boundary) return PASSED;
        if (admitting != 0) return INCOMPLETE;
        boolean incomplete = running || (next != 0 && next < boundary);
        if (!incomplete) return COMPLETE;
        return blocked ? BLOCKED : INCOMPLETE;
    }

    /** One island on Main's clock that ran its unit of tick {@code completed}, against the start of {@code tick}. */
    static int classify(long completed, boolean running, boolean blocked, long tick) {
        if (completed >= tick) return PASSED;
        if (!running && completed == tick - 1) return COMPLETE;
        return blocked ? BLOCKED : INCOMPLETE;
    }

    /**
     * Whether an island that has completed the tick {@code completed} is overloaded (its ticks take longer than
     * the server's) and too far behind to reach the start of {@code tick} within a landing's wait. Main waited the
     * full time for it before every command, 150 ms each, and then landed as without the wait. An island that
     * keeps up again is worth the wait: it catches up in it.
     */
    static boolean cannotCatchUp(long completed, long tick, long unitNanos, long tickNanos) {
        long missing = tick - 1 - completed;
        return missing >= MainClock.OVERLOAD_LAG && unitNanos > tickNanos && missing * unitNanos > SYNC_NANOS;
    }

    // ------------------------------------------------------------------ Main side

    private boolean onMain() {
        return main == Thread.currentThread();
    }

    /** Physical Main, at the head of a frame, after runServer advanced the next tick time. */
    void beginMainFrame(boolean normalRate, long nanosPerTick, long overworldWallTime, long nextTickTime) {
        main = Thread.currentThread();
        normal = normalRate && nanosPerTick > 0;
        long period = nanosPerTick > 0 ? nanosPerTick : OrderSlotClock.SLOT_NANOS;
        if (period != tickNanos) {
            // A tick rate change starts a new grid: no ceiling of the old grid survives it.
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
                // A landing whose fence ended without its release hook must not hold islands.
                landing = false;
                abandonedLandings++;
                clearCeiling();
            }
            fenceDepth = 0;
            windowClock = false;
            FenceClock f = fence;
            if (f.openSince != 0) fence = new FenceClock(f.at(env.nanoTime()), 0L);
        }
        // No ceiling outlives its tick, and none exists while the game sprints or is frozen.
        if (!landing && ceiling.boundary != OPEN && (!normal || ceilingTick < mainTick)) clearCeiling();
        DetectorHold d = detector;
        if (d.tick != NO_TICK && (!normal || d.tick < mainTick)) detector = DetectorHold.NONE;
    }

    /** Physical Main: the next all-island fence is the fence of a write of this kind. */
    void mark(Kind kind) {
        if (onMain()) marked = kind;
    }

    /** Physical Main: the server timer queue starts its tick. Its fences are head writes. */
    void beginTimerTick() {
        if (onMain()) timerThread = Thread.currentThread();
    }

    /** Physical Main, after the timer queue of game tick {@code currentTick} ran. */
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

    /**
     * Physical Main, after a level published the detector inputs of its tick. The first call
     * after the timer queue is the overworld's: the head of the tick is complete.
     */
    void afterWorldClock() {
        if (!onMain() || !rearmPending) return;
        rearmPending = false;
        if (!landing) rearm();
    }

    /** Physical Main: a Main-resident function was scheduled for game tick {@code trigger}. */
    void scheduled(long trigger) {
        if (!onMain()) return;
        if (trigger < headTick) headTick = trigger;
        if (!landing && timerThread == null) rearm();
    }

    /** Physical Main: an event was removed from the server timer queue. */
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

    /** Physical Main, at the start of an all-island fence: the kind of write it fences. */
    Kind takeKind() {
        Kind kind = marked;
        marked = Kind.NONE;
        if (kind == Kind.NONE && (headTimeBase() || (functionTick && !drainingRouted))) kind = Kind.HEAD;
        return kind;
    }

    /**
     * FIX11 c2 (B): physical Main, before the {@code #tick} roots of the frame run.
     * {@code residentRoots}: at least one root runs on Main (under a fence or in a command-state
     * window); its writes are head writes of this tick.
     */
    void beginFunctionTick(boolean residentRoots) {
        if (!onMain()) return;
        tickRootsDue = ENABLED && residentRoots;
        functionTick = tickRootsDue;
    }

    /**
     * FIX11 c2 (B): physical Main, after the {@code #tick} roots ran. The islands of this tick
     * waited only for them: unless a Main-resident scheduled function is due in this tick (its
     * ceiling stays until the timer queue ran), the ceiling moves to the next tick now.
     */
    void endFunctionTick() {
        if (!onMain() || !functionTick) return;
        functionTick = false;
        if (landing || !normal || headStale || headTick <= mainTick) return;
        long now = env.nanoTime();
        long own = env.boundaryAtOrBefore(frameStart);
        Ceiling current = ceiling;
        boolean exact = own != 0 && current.boundary == own && ceilingTick == mainTick && !broken();
        // After an exact landing the boundary advances by one tick (as in rearm); otherwise the
        // next tick's boundary is Main's scheduled start of it, armed only while it lies ahead.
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

    /** Whether the look-ahead ceiling of {@code tick} must be armed: a head write is due in it. */
    private boolean headDue(long tick) {
        return headTick == tick || tickRootsDue;
    }

    /**
     * Whether this thread runs a scheduled function of the server timer queue: a head-of-tick
     * write, whose delays count from the tick it runs in.
     */
    boolean headTimeBase() {
        return !drainingRouted
                && (timerThread == Thread.currentThread() || (onMain() && env.inScheduledFunctionCallback()));
    }

    private boolean broken() {
        return mainTimeouts() != timeoutsAtArm || passedSinceArm;
    }

    private long mainTimeouts() {
        return holdTimeouts.get(W1) + holdTimeouts.get(W3);
    }

    private void clearCeiling() {
        if (ceiling != Ceiling.NONE) ceiling = Ceiling.NONE;
    }

    private void armDetector(long tick, long boundary) {
        if (!DETECTORS || Math.floorMod(tick, 20L) != 0 || detector.tick == tick) return;
        detector = new DetectorHold(boundary, tick);
        detectorArms++;
    }

    /**
     * Physical Main, after a landing ended, the timer queue ran or a function was scheduled.
     *
     * <p>A ceiling belongs to one Main tick: every write Main makes before the world phases of
     * that tick lands at it, so it stays in force until the timer queue of that tick has run.
     * Then the head write of the next tick, if one is due, is one island tick later. Without an
     * exact ceiling, the head write of the next tick is armed at Main's scheduled start of that
     * tick while it still lies ahead.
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
                // Islands of the other levels wait for their own sample of a detector tick.
                armDetector(ceilingTick, current.boundary);
                if (current.landing) ceiling = new Ceiling(ceilingTick, current.boundary, 0L, false);
                return;
            }
            // Consecutive Main ticks always advance the island boundary by one tick, even when
            // Main is catching up on a boundary that still lies ahead of wall time.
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

    /** Tests: whether the fence clock is open (fence or landed window time is not charged). */
    boolean fenceClockOpen() {
        return fence.openSince != 0;
    }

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

    void beginLevelQuiesce() {
        if (onMain()) openFenceClock();
    }

    void endLevelQuiesce() {
        if (onMain()) closeFenceClock();
    }

    /** Physical Main, immediately before an all-island fence frame is created. */
    void beforeGlobalFence() {
        if (!onMain()) return;
        if (!drainingRouted) {
            Kind kind = takeKind();
            if (kind != Kind.NONE) land(kind);
        }
        openFenceClock();
    }

    /** Physical Main, once the all-island fence holds every claim. */
    void fenceHeld() {
        if (!onMain() || !landing || drainingRouted) return;
        scan.reset();
        env.scan(ceilingTick, landingBoundary, true, scan);
        if (scan.incomplete == 0 && scan.passed == 0) {
            exactLandings++;
        } else {
            inexactLandings++;
            passedIslands += scan.passed;
            if (scan.passed > 0) passedSinceArm = true;
        }
    }

    /** Physical Main, after the all-island fence frame was released. */
    void afterGlobalFence() {
        if (!onMain()) return;
        closeFenceClock();
        if (!landing || drainingRouted) return;
        if (windowClock) {
            // The window that started this landing did not run its body; this fence completed it.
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

    // ------------------------------------------------------------------ FIX11 command-state window

    /**
     * Physical Main, at the start of a command-state window ({@link CommandState}): the landing
     * of an all-island fence without the fence. True when this call started a landing; the
     * window then reports {@link #windowHeld} and {@link #windowEnded}. A window that does not
     * run its body leaves the landing in force for the fence that follows.
     */
    boolean windowBegins() {
        if (!onMain() || landing || drainingRouted) return false;
        Kind kind = takeKind();
        if (kind == Kind.NONE) return false;
        land(kind);
        if (landing) {
            windowLandings++;
            // The window holds islands at the boundary as a fence does: that time is not theirs
            // (review I1). Closed by windowEnded, or by the fence that completes the landing.
            openFenceClock();
            windowClock = true;
        }
        return landing;
    }

    /**
     * Physical Main, once the window holds its claims and the write side: whether the landing is
     * still exact. Without the fence an island that is not claimed may run, so the scan is the
     * unfenced one (a unit that runs below the boundary or one that passed it is inexact).
     */
    void windowHeld() {
        if (!onMain() || !landing) return;
        scan.reset();
        env.scan(ceilingTick, landingBoundary, false, scan);
        if (scan.incomplete == 0 && scan.passed == 0) {
            exactLandings++;
        } else {
            inexactLandings++;
            windowInexact++;
            passedIslands += scan.passed;
            if (scan.passed > 0) passedSinceArm = true;
        }
    }

    /** Physical Main, after the window's body: ends the landing as the fence release does. */
    void windowEnded() {
        if (!onMain() || !landing) return;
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

    /** Physical Main, before the fence of a write of {@code kind}: land it on a common boundary. */
    void land(Kind kind) {
        if (kind == Kind.NONE || landing || !normal) return;
        long now = env.nanoTime();
        // A head write belongs to the tick Main executes, any other write to the gap before the
        // next tick whose world phases have not begun.
        long tick = kind == Kind.HEAD ? mainTick : nextWorldTick;
        Ceiling held = ceiling;
        boolean atHeld = held.boundary != OPEN && ceilingTick == tick && !broken();
        long boundary;
        if (atHeld) {
            // No island is beyond the ceiling of this tick: the write lands exactly there.
            boundary = held.boundary;
        } else {
            // FIX11 c3 (A): islands run on Main's tick (MainClock), so the write lands at the
            // boundary of its tick on Main's grid, not at the wall clock's next boundary (one tick
            // further while Main runs late, a tick no island may start yet).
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
                    // FIX11 c2 (B): no W2 in a function-tick landing (see the class doc).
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

    // ------------------------------------------------------------------ facades for the mixins

    public static String diagnostics() {
        LandingGate gate = active;
        return gate == null ? " landing=0" : gate.describe();
    }

    /** Order-ID mixin: head of {@code processPacketsAndTick}. */
    public static void beginFrame(MinecraftServer server, long nanosPerTick) {
        LandingGate gate = active;
        if (gate == null) return;
        var rate = server.tickRateManager();
        var overworld = server.overworld();
        gate.beginMainFrame(rate.runsNormally() && !rate.isSprinting(), nanosPerTick,
                overworld == null ? gate.mainTick - 1 : IslandClock.wallTime(overworld),
                server.getNextTickTime());
    }

    /** FIX11 c2 (B): the function tick starts; {@code residentRoots}: a #tick root runs on Main. */
    public static void functionTickBegins(boolean residentRoots) {
        LandingGate gate = active;
        if (gate != null) gate.beginFunctionTick(residentRoots);
    }

    /** FIX11 c2 (B): the function tick ended. */
    public static void functionTickEnds() {
        LandingGate gate = active;
        if (gate != null) gate.endFunctionTick();
    }

    /** Order-ID mixin: a Main command enters its fence decision (tail write). */
    public static void markTail() {
        LandingGate gate = active;
        if (gate != null) gate.mark(Kind.TAIL);
    }

    /** Order-ID mixin: a Main command returned. */
    public static void clearMark() {
        LandingGate gate = active;
        if (gate != null) gate.mark(Kind.NONE);
    }

    /** Order-ID mixin: the server timer queue begins its tick. */
    public static void timerTickBegins() {
        LandingGate gate = active;
        if (gate != null) gate.beginTimerTick();
    }

    /** Order-ID mixin: the server timer queue ended its tick. */
    public static void timerTickEnds(MinecraftServer server) {
        LandingGate gate = active;
        if (gate == null) return;
        var overworld = server.overworld();
        if (overworld != null) gate.endTimerTick(IslandClock.wallTime(overworld));
    }

    /** Order-ID mixin: a level published the detector inputs of its tick. */
    public static void levelPublished(ServerLevel level) {
        LandingGate gate = active;
        if (gate == null) return;
        long time = IslandClock.wallTime(level);
        OrderIds.levelPublishedTick(level, time);
        gate.afterWorldClock();
        // FIX11 c3 (C): before the publish, so the first unit of an island a player attaches to is
        // ordered after the observers' commands like any unit of an island with players.
        PlayerTickOrder.markArrivals(level.getServer(), time);
        // FIX11 c3 (A): the head of Main's tick is complete; islands may run its units now.
        MainClock.publish(level.getServer(), time);
    }

    /** Order-ID mixin: an event was scheduled on a timer queue. */
    public static void timerScheduled(Object queue, long time, TimerCallback<?> callback) {
        LandingGate gate = active;
        if (gate == null) return;
        MinecraftServer server = RegionScheduler.getServer();
        if (server == null || server.getScheduledEvents() != queue || !mainResident(server, callback)) return;
        gate.scheduled(time);
    }

    /** Order-ID mixin: events were removed from a timer queue. */
    public static void timerRemoved(Object queue) {
        LandingGate gate = active;
        if (gate == null) return;
        MinecraftServer server = RegionScheduler.getServer();
        if (server != null && server.getScheduledEvents() == queue) gate.timerRemoved();
    }

    /** A function callback that runs on Main (island loops run on the islands). */
    public static boolean mainResident(MinecraftServer server, TimerCallback<?> callback) {
        return callback instanceof FunctionTagCallback
                || (callback instanceof FunctionCallback fc && !IslandFunctionHead.islandLoop(server, fc.functionId()));
    }

    /** Order-ID mixin: right before an all-island fence frame is created. */
    public static void globalFenceBegins() {
        LandingGate gate = active;
        if (gate != null) gate.beforeGlobalFence();
    }

    /** Order-ID mixin: the all-island fence holds every claim. */
    public static void globalFenceHeld() {
        LandingGate gate = active;
        if (gate != null) gate.fenceHeld();
    }

    /** FIX11: a command-state window starts; true when it started a landing. */
    public static boolean commandStateLandingBegins() {
        LandingGate gate = active;
        return gate != null && gate.windowBegins();
    }

    /** FIX11: the command-state window holds its claims and the write side. */
    public static void commandStateLandingHeld() {
        LandingGate gate = active;
        if (gate != null) gate.windowHeld();
    }

    /** FIX11: the command-state window's body ran. */
    public static void commandStateLandingEnds() {
        LandingGate gate = active;
        if (gate != null) gate.windowEnded();
    }

    /** Order-ID mixin: the all-island fence frame was released. */
    public static void globalFenceReleased() {
        LandingGate gate = active;
        if (gate != null) gate.afterGlobalFence();
    }

    /** Order-ID mixin: level-wide quiesce (topology/coupling rebuild or save) holds all islands of a level. */
    public static void levelQuiesceBegins() {
        LandingGate gate = active;
        if (gate != null) gate.beginLevelQuiesce();
    }

    /** Order-ID mixin: level-wide quiesce ended. */
    public static void levelQuiesceEnds() {
        LandingGate gate = active;
        if (gate != null) gate.endLevelQuiesce();
    }

    /** Order-ID mixin: delay base of a write into an island's scheduled ticks. */
    public static long delayBase(long tagNow) {
        LandingGate gate = active;
        // A scheduled function is a head-of-tick write. Vanilla counts its delays from the tick it
        // runs in, which for the island is the unit it enters next.
        return gate != null && gate.headTimeBase() ? tagNow + 1 : tagNow;
    }

    /** Order-ID mixin: the deadline after a completed unit the gate held or pulled keeps its phase. */
    public static long keepPhase(Island g, long completedDeadline, long next, long end, long tickNanos,
                                 boolean chain) {
        LandingGate gate = active;
        if (chain || gate == null || completedDeadline == 0) return next;
        long boundary = gate.ceiling.boundary;
        long kept = completedDeadline + tickNanos;
        if (!g.keepsPhase(completedDeadline)) {
            if (boundary == OPEN || kept >= boundary + tickNanos || next < boundary + tickNanos) return next;
        }
        // Re-anchoring on its start or end would put every such island on one phase;
        // never skip deadlines past an active landing ceiling, or consecutive Main ticks
        // would land on the same island tick without an intervening island unit.
        // FIX11 c2 (A): within vanilla's catch-up bound nothing is skipped: the island runs its
        // late units back to back (IslandTickUnit.wallCatchUp) and returns to L = W with Main. Before,
        // a unit held by a landed fence dropped every past deadline here (5 ticks after a 336 ms
        // fence in the f11_dims_fresh trace). FIX11 c3 (A): with the Main clock this wall-grid rule
        // applies only before Main's first published tick (MainClock.deadlineAfter replaces it).
        if (end - kept >= tickNanos && IslandTickUnit.wallCatchUp(end - kept, tickNanos)) return kept;
        if (end - kept >= tickNanos) {
            long limit = boundary != OPEN ? Math.min(end, boundary) : end;
            if (limit - kept >= tickNanos) {
                kept += ((limit - kept) / tickNanos) * tickNanos;
            }
        }
        return kept;
    }

    /** The production environment of a running server. */
    static final class ServerEnv implements Env {
        private final OrderSlotClock clock;

        ServerEnv(OrderSlotClock clock) {
            this.clock = clock;
        }

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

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
                    // FIX11 c3 (A): an island whose next unit waits for Main's tick cannot start
                    // before Main lands (Main publishes after it): complete against the boundary.
                    if (!fenced && MainClock.holds(island) && !island.unitInFlight()) {
                        out.add(COMPLETE);
                        continue;
                    }
                    boolean onMainsClock = MainClock.paces(rs, island);
                    if (fenced) {
                        // Under the fence no unit runs and every claim is Main's.
                        int cls = onMainsClock ? classify(island.logicalTick, false, false, tick)
                                : classify(OrderIds.landing(island), next, false, false, boundary);
                        if (cls != COMPLETE && ClockTrace.ENABLED) {
                            ClockTrace.landingScan(island, cls, boundary, next, OrderIds.landing(island).started);
                        }
                        out.add(cls);
                        continue;
                    }
                    boolean running = island.unitInFlight();
                    // Main itself keeps such an island from running: the fence takes it as it is.
                    // Routed-command waiters are drained by waitStep() so their unit completes
                    // cleanly before Main takes the fence. An island held for Main's pending
                    // topology rebuild cannot move before Main's next level head either.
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
                    // FIX11 26.4 (item 5): the budgeted step of the player-order waits. The fence is
                    // taken only within the time left and a body starts only before the limit; the
                    // whole batch (FIX10) ran past the 150 ms bound by up to one batch (18.5).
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
                // A step that ran no body (all deferred, or the fence missed) parks like an idle one.
                if (ran > 0) return;
            } else {
                RegionScheduler.throwWorkerFailureIfAny();
            }
            LockSupport.parkNanos(20_000L);
        }

        @Override
        public void wakePacer() {
            TemporalControl.PACER.wake();
        }

        @Override
        public boolean fenceWindowHeld() {
            return IslandCommands.fenceWindowHeld();
        }

        @Override
        public boolean inScheduledFunctionCallback() {
            return IslandCommands.inMainScheduledFunctionCallback();
        }

        @Override
        public long nextMainResidentTrigger() {
            MinecraftServer server = RegionScheduler.getServer();
            if (server == null || !(server.getScheduledEvents() instanceof TimerAccess access)) return NO_TICK;
            return access.fabrolia$nextMainResidentTrigger(server);
        }
    }
}

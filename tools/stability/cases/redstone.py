"""Frozen Java 26.4 redstone traces on the ±128 block (8×8 chunk) borders.

Catch stale piston events, lost or duplicated moving blocks, dropped analog
notifications through solid blocks, misordered scheduled ticks, and missing or
duplicated impulses from an observer clock (26.4 port fix 7f9bb66).
"""

CLIENTS = 0
FIXES = ("7f9bb66",)

_Y = 80
_OBJECTIVE = "fab_rs"


def _at(pos):
    x, z = pos
    return f"{x} {_Y} {z}"


def _put(s, pos, state, *, strict=False):
    s.cmd(f"setblock {_at(pos)} minecraft:{state}" + (" strict" if strict else ""))


def _see(s, label, *blocks):
    conditions = " ".join(f"if block {_at(pos)} minecraft:{state}" for pos, state in blocks)
    s.observe(label, s.test(conditions), True)


def _floor(s, x1, z1, x2, z2):
    s.fill("minecraft:stone", x1, _Y - 1, z1, x2, _Y - 1, z2)


def _analog(s, pos):
    return int(s.data(f"block {_at(pos)}", "OutputSignal"))


def _impulse(s, pos, command):
    _put(s, pos, f'command_block[facing=up]{{Command:"{command}",TrackOutput:0b}}')


def _pistons(s):
    # East across X=128, and north across Z=-128. Both payloads start in the
    # base's chunk; the first pushed block finishes in the neighboring cell.
    sticky, sticky_in = (126, -136), (125, -136)
    front, landing = (127, -136), (128, -136)
    piston, piston_in = (119, -127), (119, -126)
    head, first, last, excess = (119, -128), (119, -129), (119, -139), (119, -140)
    stuck = (sticky, "sticky_piston[facing=east,extended=false]")
    idle = (piston, "piston[facing=north,extended=false]")
    _put(s, sticky, "sticky_piston[facing=east]")
    _put(s, front, "emerald_block")
    _put(s, piston, "piston[facing=north]")
    s.fill("minecraft:stone", 119, _Y, -140, 119, _Y, -128)
    _put(s, head, "gold_block")
    _put(s, last, "diamond_block")

    # A queued extension must recheck power. The 13-block row must not move
    # even though the other piston below proves we can run block events here.
    _put(s, sticky_in, "redstone_block")
    _put(s, sticky_in, "air")
    _put(s, piston_in, "redstone_block")
    yield 1
    _see(s, "piston-cancelled-before-event", stuck, (front, "emerald_block"), (landing, "air"))
    _see(s, "piston-refuses-thirteen", idle, (head, "gold_block"), (last, "diamond_block"),
         (excess, "stone"), ((119, -141), "air"),
         *(((119, z), "stone") for z in range(-138, -128)))

    _put(s, piston_in, "air")
    _put(s, excess, "air")
    _put(s, sticky_in, "redstone_block")
    _put(s, piston_in, "redstone_block")
    _see(s, "pistons-wait-for-block-events", stuck, idle, (front, "emerald_block"), (head, "gold_block"))

    # Events run before block entities. Movement gets two half-block steps
    # and materializes on the third tick, on both sides of the border.
    yield 1
    _see(s, "piston-events-start-motion", (sticky, "sticky_piston[extended=true]"),
         (front, "moving_piston[facing=east]"), (landing, "moving_piston[facing=east]"),
         (piston, "piston[extended=true]"), (head, "moving_piston[facing=north]"),
         (first, "moving_piston[facing=north]"), (excess, "moving_piston[facing=north]"))
    yield 1
    _see(s, "pistons-still-moving-on-second-tick", (landing, "moving_piston"), (excess, "moving_piston"))
    yield 1
    _see(s, "pistons-finish-push-on-third-tick", (front, "piston_head[facing=east,type=sticky]"),
         (landing, "emerald_block"), (head, "piston_head[facing=north,type=normal]"),
         (first, "gold_block"), (excess, "diamond_block"), ((119, -141), "air"),
         *(((119, z), "stone") for z in range(-139, -129)))

    _put(s, sticky_in, "air")
    _put(s, piston_in, "air")
    yield 1
    _see(s, "piston-retract-events", (sticky, "moving_piston"), (front, "moving_piston"),
         (landing, "air"), (piston, "moving_piston"), (head, "air"), (first, "gold_block"))
    yield 2
    _see(s, "only-sticky-piston-pulls", stuck, (front, "emerald_block"), (landing, "air"),
         idle, (head, "air"), (first, "gold_block"), (excess, "diamond_block"))


def _observer_pulse(s):
    # The observer powers a conductive stone block, splitting its pulse into
    # a sticky piston and a delay=2 repeater (four game ticks).
    watched, sensor, conductor = (123, -119), (124, -119), (125, -119)
    piston, front, landing = (126, -119), (127, -119), (128, -119)
    repeater, wire, tail = (125, -118), (125, -117), (125, -116)
    sensor_off, sensor_on = (sensor, "observer[powered=false]"), (sensor, "observer[powered=true]")
    repeater_off = (repeater, "repeater[powered=false,locked=false]")
    _floor(s, 125, -118, 125, -116)
    _put(s, piston, "sticky_piston[facing=east]")
    _put(s, front, "emerald_block")
    _put(s, conductor, "stone")
    _put(s, sensor, "observer[facing=west]", strict=True)
    _put(s, repeater, "repeater[facing=north,delay=2]")
    _put(s, wire, "redstone_wire")
    _put(s, tail, "redstone_wire")
    yield 4
    _see(s, "observer-idle-before-watched-change", sensor_off, repeater_off,
         (front, "emerald_block"), (landing, "air"), (wire, "redstone_wire[power=0]"))

    _put(s, watched, "glass")
    yield 1  # +1: neither arm has fired.
    _see(s, "observer-waits-two-ticks", sensor_off, repeater_off, (front, "emerald_block"))
    _put(s, watched, "stone")  # A second change must not restart the pending delay.
    yield 1  # +2: observer rises; the piston event runs in this tick.
    _see(s, "observer-pulse-starts-piston", sensor_on, repeater_off,
         (piston, "sticky_piston[extended=true]"), (landing, "moving_piston"))
    _put(s, watched, "air")  # A change while powered must not produce another pulse.
    yield 1
    _see(s, "observer-pulse-second-tick", sensor_on, repeater_off, (landing, "moving_piston"))
    yield 1  # +4: falling edge reaches the piston before its movement finalizes.
    _see(s, "short-pulse-leaves-sticky-payload-across-border", sensor_off, repeater_off,
         (piston, "moving_piston"), (front, "air"), (landing, "emerald_block"))
    yield 1
    _see(s, "repeater-still-off-before-delay", sensor_off, repeater_off, (wire, "redstone_wire[power=0]"))
    yield 1  # +6: a repeater plays out the already-queued, shorter input pulse.
    _see(s, "repeater-stretches-short-input", sensor_off, (repeater, "repeater[powered=true]"),
         (wire, "redstone_wire[power=15]"), (tail, "redstone_wire[power=14]"),
         (piston, "sticky_piston[extended=false]"), (front, "air"), (landing, "emerald_block"))
    yield 3
    _see(s, "repeater-stretched-pulse-last-tick", (repeater, "repeater[powered=true]"))
    yield 1  # +10: four full game ticks at strength 15, then output goes low.
    _see(s, "repeater-stretched-pulse-ends", repeater_off, (wire, "redstone_wire[power=0]"),
         (tail, "redstone_wire[power=0]"))


def _comparators(s):
    # A barrel is only an analog source. The one-block conductor path reaches
    # east across X=128 and south across Z=-128. Each side dust gets 14.
    barrel, compare, subtract = (127, -129), (129, -129), (127, -127)
    compare_out, subtract_out = (130, -129), (127, -126)
    compare_tail, subtract_tail = (131, -129), (127, -125)
    side_e, side_s = (129, -130), (126, -127)
    source_e, source_s = (129, -132), (124, -127)
    _floor(s, 124, -132, 131, -125)
    _put(s, barrel, "barrel")
    _put(s, (128, -129), "stone")
    _put(s, (127, -128), "stone")
    _put(s, compare, "comparator[facing=west,mode=compare]")
    _put(s, subtract, "comparator[facing=north,mode=subtract]")
    for pos in (compare_out, compare_tail, subtract_out, subtract_tail, side_e, side_s,
                (129, -131), (125, -127)):
        _put(s, pos, "redstone_wire")
    _put(s, source_e, "redstone_block")
    _put(s, source_s, "redstone_block")
    _see(s, "comparator-side-input-fixture", (side_e, "redstone_wire[power=14]"),
         (side_s, "redstone_wire[power=14]"), (compare_out, "redstone_wire[power=0]"),
         (subtract_out, "redstone_wire[power=0]"))

    trace = []

    def sample(tick):
        trace.append([tick, _analog(s, compare), _analog(s, subtract)])

    sample(0)
    full = ",".join(f'{{Slot:{slot}b,id:"minecraft:stone",count:64}}' for slot in range(27))
    s.cmd(f"data merge block {_at(barrel)} {{Items:[{full}]}}")
    yield 1
    sample(1)
    yield 1
    sample(2)
    _see(s, "comparator-wire-output-and-attenuation", (compare_out, "redstone_wire[power=15]"),
         (compare_tail, "redstone_wire[power=14]"), (subtract_out, "redstone_wire[power=1]"),
         (subtract_tail, "redstone_wire[power=0]"))

    # Remove two stacks in consecutive ticks. The first notification sets
    # the deadline; by then both removals are visible (rear 13, side 14).
    s.cmd(f"item replace block {_at(barrel)} container.0 with minecraft:air")
    yield 1
    sample(3)
    s.cmd(f"item replace block {_at(barrel)} container.1 with minecraft:air")
    yield 1
    sample(4)
    s.cmd(f"item replace block {_at(barrel)} container.1 with minecraft:stone 64")
    yield 1  # No redundant second-removal tick should see the refill early.
    sample(5)
    yield 1
    sample(6)  # Rear and side both 14: compare passes, subtract emits zero.
    _see(s, "comparator-equal-inputs", (compare, "comparator[powered=true]"),
         (subtract, "comparator[powered=false]"), (compare_out, "redstone_wire[power=14]"),
         (subtract_out, "redstone_wire[power=0]"))

    _put(s, source_e, "air")
    _put(s, source_s, "air")
    yield 2
    sample(8)
    _see(s, "subtract-output-after-side-release", (subtract_out, "redstone_wire[power=14]"))
    s.cmd(f"data merge block {_at(barrel)} {{Items:[]}}")
    yield 1
    sample(9)
    yield 1
    sample(10)
    _see(s, "comparator-wires-clear", (compare_out, "redstone_wire[power=0]"),
         (subtract_out, "redstone_wire[power=0]"))
    s.observe("comparator-through-border-ticks", trace,
              [[0, 0, 0], [1, 0, 0], [2, 15, 1], [3, 15, 1], [4, 0, 0],
               [5, 0, 0], [6, 14, 0], [8, 14, 14], [9, 14, 14], [10, 0, 0]])


def _routed_comparator(s):
    source, second = (135, -137), (135, -135)
    target, rear = (135, -130), (134, -130)
    _floor(s, 135, -137, 135, -128)
    for pos in (source, second):
        _put(s, pos, "comparator[facing=west]")
    _impulse(s, (139, -130), f"execute in minecraft:overworld run setblock {_at(rear)} redstone_block")
    _put(s, (134, -137), "redstone_block")
    yield 1
    _put(s, (140, -130), "redstone_block")
    # Clone preserves the deadline but assigns orders after the last copied tick.
    # The second source gets a tick after the impulse, so the impulse runs first.
    _put(s, (134, -135), "redstone_block")
    s.cmd(f"clone {_at(source)} {_at(second)} {_at(target)}")
    yield 1
    trace = [_analog(s, target)]
    if s.profile != "vanilla":
        status = s.cmd(f"fabrolia regions ticks inspect {_at(target)}")
        s.check("hasScheduledTick(current block)=false" in status, status)
    yield 1
    _put(s, rear, "air")
    yield 1
    trace.append(_analog(s, target))
    yield 1
    trace.append(_analog(s, target))
    s.observe("routed-impulse-does-not-requeue-a-collected-comparator", trace, [15, 15, 0])


def _repeater_priority(s):
    target, rear, side, side_rear = (-128, 24), (-128, 23), (-129, 24), (-130, 24)
    wire = (-128, 25)
    _floor(s, -130, 23, -128, 25)
    _put(s, target, "repeater[facing=north,delay=1]")
    _put(s, side, "repeater[facing=west,delay=1]")
    _put(s, wire, "redstone_wire")

    def frame(label, locker, power, locked, level):
        _see(s, label, (side, f"repeater[powered={locker}]"),
             (target, f"repeater[powered={power},locked={locked}]"),
             (wire, f"redstone_wire[power={level}]"))

    # A diode aimed at the side of another diode has higher priority. Queue
    # the main input first: executing by insertion order alone loses the lock.
    _put(s, rear, "redstone_block")
    _put(s, side_rear, "redstone_block")
    yield 1
    frame("repeater-lock-race-before-due", "false", "false", "false", 0)
    yield 1
    frame("repeater-priority-freezes-low-output", "true", "false", "true", 0)
    _put(s, side_rear, "air")
    yield 2
    frame("repeater-unlocks-without-immediate-edge", "false", "false", "false", 0)
    yield 1
    frame("repeater-unlock-retains-normal-delay", "false", "false", "false", 0)
    yield 1
    frame("repeater-passes-same-live-input-when-unlocked", "false", "true", "false", 15)

    _put(s, rear, "air")
    _put(s, side_rear, "redstone_block")
    yield 2
    frame("repeater-priority-freezes-high-output", "true", "true", "true", 15)
    _put(s, side_rear, "air")
    yield 2
    frame("repeater-unlock-does-not-clear-early", "false", "true", "false", 15)
    yield 2
    frame("repeater-low-input-passes-after-unlock", "false", "false", "false", 0)


def _impulse_order(s):
    a, b = (-130, 29), (-124, 29)
    a_in, b_in = (-131, 29), (-123, 29)
    compare, wire = (-128, 29), (-127, 29)
    _floor(s, -128, 29, -127, 29)
    _put(s, (-129, 29), "stone")
    _put(s, compare, "comparator[facing=west]")
    _put(s, wire, "redstone_wire")
    _impulse(s, a, f"scoreboard players add #order {_OBJECTIVE} 1")
    _impulse(s, b, f"scoreboard players operation #order {_OBJECTIVE} *= #ten {_OBJECTIVE}")
    s.cmd(f"scoreboard players set #ten {_OBJECTIVE} 10")
    s.cmd(f"scoreboard players set #order {_OBJECTIVE} 2")

    # Normal-priority, one-tick impulses are due together in different
    # chunks. Reversing insertion order reverses the noncommuting operations.
    _put(s, a_in, "redstone_block")
    _put(s, b_in, "redstone_block")
    scores = [s.score("#order", _OBJECTIVE)]
    yield 1
    scores.append(s.score("#order", _OBJECTIVE))
    analog = [_analog(s, compare)]
    yield 1
    analog.append(_analog(s, compare))
    yield 1
    scores.append(s.score("#order", _OBJECTIVE))
    analog.append(_analog(s, compare))
    s.observe("command-success-comparator-delay-across-border", analog, [0, 0, 1])
    _see(s, "command-success-powers-wire", (wire, "redstone_wire[power=1]"))

    _put(s, a_in, "air")
    _put(s, b_in, "air")
    s.cmd(f"scoreboard players set #order {_OBJECTIVE} 2")
    _put(s, b_in, "redstone_block")
    _put(s, a_in, "redstone_block")
    scores.append(s.score("#order", _OBJECTIVE))
    yield 1
    scores.append(s.score("#order", _OBJECTIVE))
    yield 1
    scores.append(s.score("#order", _OBJECTIVE))
    s.observe("same-priority-impulses-in-scheduling-order", scores, [2, 30, 30, 2, 21, 21])


def _fresh_hoppers(s):
    # Both hoppers must get their first turn now. The local one wins the last
    # slot, and a second, uncontested routed hopper proves Main's turn ran.
    stock = ",".join(f"{{Slot:{slot}b,id:'minecraft:stone',count:64}}" for slot in range(8))
    _put(s, (-138, 20), f"dropper{{Items:[{stock}]}}")
    _put(s, (-138, 23), "dropper")
    for i, (x, z, facing, item) in enumerate(((-139, 20, "east", "gold_ingot"),
                                              (-137, 20, "west", "iron_ingot"),
                                              (-137, 23, "west", "diamond"))):
        command = (f"setblock {_at((x, z))} hopper[facing={facing}]"
                   f"{{Items:[{{Slot:0b,id:'minecraft:{item}',count:1}}]}}")
        if i:
            command = "execute in minecraft:overworld run " + command
        _impulse(s, (-142, 20 + 3*i), command)
        _put(s, (-143, 20 + 3*i), "redstone_block")
    yield 1
    s.observe("first-registered-hopper-wins-last-slot",
              s.test("if items block -138 80 20 container.8 gold_ingot "
                     "if items block -137 80 20 container.0 iron_ingot"), True)
    s.observe("routed-hopper-ticks-on-placement",
              s.test("if items block -138 80 23 container.0 diamond"), True)


def _observer_clock(s):
    a, b, impulse = (-129, 18), (-128, 18), (-130, 18)
    _put(s, a, "observer[facing=east]", strict=True)
    _impulse(s, impulse, f"scoreboard players add #pulses {_OBJECTIVE} 1")
    s.cmd(f"scoreboard players set #pulses {_OBJECTIVE} 0")
    _put(s, b, "glass")  # Queue A's first rise, but not B's.
    _put(s, b, "observer[facing=west]", strict=True)

    def sample():
        return [s.test(f"if block {_at(a)} minecraft:observer[powered=true]"),
                s.test(f"if block {_at(b)} minecraft:observer[powered=true]"),
                s.score("#pulses", _OBJECTIVE)]

    # A's rise schedules B before A's fall, so in the shared due tick B
    # rises while A is still high. B's fall then starts the next cycle.
    # Each six-tick cycle runs the impulse exactly once, one tick after A rises.
    trace = [sample()]
    expected = [[False, False, 0]]
    cycles = 2 * s.rounds
    for count in range(cycles):
        for step in (2, 1, 1, 2):
            yield step
            trace.append(sample())
        expected.extend([[True, False, count], [True, False, count + 1],
                         [False, True, count + 1], [False, False, count + 1]])
    s.observe("observer-feedback-clock-impulses", trace, expected)

    # Remove B once its next tick is queued. A's third (or later) rise still
    # fires its impulse, but the stale B tick must not restart the clock.
    yield 2
    _put(s, b, "air")
    yield 1
    s.observe("last-queued-clock-impulse", s.score("#pulses", _OBJECTIVE), cycles + 1)
    yield 7
    _see(s, "observer-clock-stops-when-broken", (a, "observer[powered=false]"), (b, "air"))
    s.observe("broken-clock-no-extra-impulse", s.score("#pulses", _OBJECTIVE), cycles + 1)


def stages(s):
    # Force both sides before freezing, including the full piston payload.
    s.force(112, -144, 143, -113)
    s.force(-144, 16, -113, 31)
    yield 0
    s.cmd(f"scoreboard objectives add {_OBJECTIVE} dummy")
    yield from _pistons(s)
    yield from _observer_pulse(s)
    yield from _comparators(s)
    yield from _routed_comparator(s)
    yield from _repeater_priority(s)
    yield from _impulse_order(s)
    yield from _fresh_hoppers(s)
    yield from _observer_clock(s)

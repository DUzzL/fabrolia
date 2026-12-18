"""Play real notes across X and Z grid edges and trace sculk redstone in Java 26.4."""

CLIENTS = 0

_Y = 80
_X_EDGE = 128 + 10240


def _at(pos):
    x, z = pos
    return f"{x} {_Y} {z}"


def _put(s, pos, state):
    s.cmd(f"setblock {_at(pos)} minecraft:{state}")


def _see(s, label, *blocks):
    conditions = " ".join(f"if block {_at(pos)} minecraft:{state}" for pos, state in blocks)
    s.observe(label, s.test(conditions), True)


def _wire(pos, power):
    return pos, f"redstone_wire[power={power}]"


def _sensor(site, phase, power=0, *, kind="sculk_sensor"):
    pos, dust = site
    return (pos, f"{kind}[sculk_sensor_phase={phase},power={power}]"), _wire(dust, power)


def stages(s):
    # The four fixture chunks straddle the X edge and Z=128; load a ticking apron.
    s.force(_X_EDGE - 32, 96, _X_EDGE + 31, 159)
    yield 0

    note_x, trigger_x = _X_EDGE - 1, _X_EDGE - 2
    near_x, far_x, calibrated_x = note_x + 4, note_x + 8, note_x + 12
    note, trigger = (note_x, 127), (trigger_x, 127)
    near = (near_x, 127), (near_x, 128)
    far = (far_x, 127), (far_x, 128)
    shaded = (note_x, 135), (note_x, 136)
    wall = (note_x, 131)
    comparator, analog = (near_x + 1, 127), (near_x + 2, 127)
    calibrated = (calibrated_x, 127), (calibrated_x, 128)
    kind = "calibrated_sculk_sensor"
    filter_end, filter_input = (calibrated_x, 121), (calibrated_x, 126)

    s.fill("minecraft:stone", trigger_x, _Y - 1, 120, calibrated_x, _Y - 1, 136)
    _put(s, note, "note_block")
    _put(s, wall, "white_wool")
    for pos, dust in (near, far, shaded):
        _put(s, pos, "sculk_sensor")
        _put(s, dust, "redstone_wire")
    _put(s, comparator, "comparator[facing=west]")
    _put(s, analog, "redstone_wire")
    # FACING is the output, so the filter samples its opposite (north).
    _put(s, calibrated[0], f"{kind}[facing=south]")
    _put(s, calibrated[1], "redstone_wire")
    for z in range(122, 127):
        _put(s, (calibrated_x, z), "redstone_wire")
    _put(s, filter_end, "redstone_block")  # Five dust, delivering 11 to the crystal input.
    yield 12

    elapsed = 0

    def ticks_to(tick):
        nonlocal elapsed
        delay = tick - elapsed
        elapsed = tick
        return delay

    # One note travels east for four and eight ticks, or south for eight
    # through the wool. Output dust is on the far side of Z=128.
    _put(s, trigger, "redstone_block")
    yield ticks_to(3)
    _see(s, "vibration-not-instantaneous", *_sensor(near, "inactive"))
    yield ticks_to(4)
    _see(s, "near-vibration-arrives-at-four-ticks", *_sensor(near, "active", 8), *_sensor(far, "inactive"))
    yield ticks_to(7)
    _see(s, "far-vibration-still-in-flight", *_sensor(far, "inactive"))
    yield ticks_to(8)
    _see(s, "equal-distance-vibrations-split-by-wool", *_sensor(far, "active", 1), *_sensor(shaded, "inactive"))
    _see(s, "note-frequency-is-distinct-from-distance-power", *_sensor(near, "active", 8), _wire(analog, 10))
    _put(s, trigger, "air")

    yield ticks_to(16)
    _see(s, "calibration-rejects-note-at-frequency-eleven", _wire(filter_input, 11),
         *_sensor(calibrated, "inactive", kind=kind))
    _put(s, filter_end, "redstone_wire")
    _put(s, (calibrated_x, 120), "redstone_block")  # Six dust, delivering the note's frequency of 10.

    yield ticks_to(33)
    _see(s, "near-output-holds-through-thirtieth-active-tick", *_sensor(near, "active", 8))
    yield ticks_to(34)
    _see(s, "near-output-clears-at-cooldown", *_sensor(near, "cooldown"), *_sensor(far, "active", 1))
    yield ticks_to(38)
    _see(s, "far-output-clears-at-cooldown", *_sensor(far, "cooldown"), _wire(analog, 0))

    # Both previously active sensors are still cooling when the second note
    # plays, but would be ready by its arrival. They must discard it, not
    # queue it. The now-unshielded sensor is the live control for this note.
    yield ticks_to(41)
    _put(s, wall, "air")
    _put(s, trigger, "redstone_block")
    yield ticks_to(43)
    _see(s, "near-stays-in-cooldown-for-ten-ticks", *_sensor(near, "cooldown"))
    yield ticks_to(44)
    _see(s, "near-finishes-cooldown", *_sensor(near, "inactive"))
    yield ticks_to(49)
    _see(s, "note-during-cooldown-only-reaches-unshielded-sensor-in-range",
         *_sensor(near, "inactive"), *_sensor(far, "inactive"), *_sensor(shaded, "active", 1))

    _put(s, trigger, "air")
    _put(s, trigger, "redstone_block")  # A fresh edge now that both ordinary sensors are ready.
    yield ticks_to(52)
    _see(s, "matching-calibrated-vibration-still-in-flight", _wire(filter_input, 10),
         *_sensor(calibrated, "inactive", kind=kind))
    yield ticks_to(53)
    _see(s, "near-sensor-retriggers-after-cooldown", *_sensor(near, "active", 8))
    _see(s, "matching-calibrated-vibration-arrives-from-twelve-blocks", *_sensor(calibrated, "active", 4, kind=kind))
    yield ticks_to(57)
    _see(s, "far-sensor-retriggers-after-cooldown", *_sensor(far, "active", 1))
    yield ticks_to(62)
    _see(s, "calibrated-output-holds-through-tenth-active-tick", *_sensor(calibrated, "active", 4, kind=kind))
    yield ticks_to(63)
    _see(s, "calibrated-output-clears-at-cooldown", *_sensor(calibrated, "cooldown", kind=kind))
    yield ticks_to(73)
    _see(s, "calibrated-finishes-cooldown", *_sensor(calibrated, "inactive", kind=kind))
    yield ticks_to(97)
    _see(s, "second-ordinary-pulse-settles", *_sensor(near, "inactive"), *_sensor(far, "inactive"),
         *_sensor(shaded, "inactive"), _wire(analog, 0))

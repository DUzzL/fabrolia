"""Frozen copper bulb, comparator and redstone lamp traces across two grid edges."""

CLIENTS = 0

_Y, _Z_EDGE = 80, 128
_X_EDGE = 128 + 2048
_INPUT_X, _OUTPUT_X = _X_EDGE - 2, _X_EDGE + 1
_ROW_Z = _Z_EDGE - 1
_INPUT = f"{_INPUT_X} {_Y} {_ROW_Z}"
_BULB = f"{_X_EDGE - 1} {_Y} {_ROW_Z}"
_COMPARATOR = f"{_X_EDGE} {_Y} {_ROW_Z}"
_CONDUCTOR = f"{_OUTPUT_X} {_Y} {_ROW_Z}"
_LAMP = f"{_OUTPUT_X} {_Y} {_Z_EDGE}"
_BULB_BLOCK = "minecraft:waxed_oxidized_copper_bulb"


def stages(s):
    s.force(_INPUT_X, _ROW_Z, _OUTPUT_X, _Z_EDGE)
    yield 0

    # The comparator reads west across the X edge. Its output powers the
    # stone, which powers the lamp across Z=128, with no direct input path.
    s.fill("minecraft:stone", _X_EDGE, _Y - 1, _ROW_Z, _X_EDGE, _Y - 1, _ROW_Z)
    s.cmd(f"setblock {_BULB} {_BULB_BLOCK}")
    s.cmd(f"setblock {_CONDUCTOR} minecraft:stone")
    s.cmd(f"setblock {_COMPARATOR} minecraft:comparator[facing=west]")
    s.cmd(f"setblock {_LAMP} minecraft:redstone_lamp")
    yield 2
    trace = []

    def power(high):
        s.cmd(f"setblock {_INPUT} minecraft:{'redstone_block' if high else 'air'}")

    def sample(phase):
        trace.append([
            phase,
            s.test(f"if block {_BULB} {_BULB_BLOCK}[powered=true]"),
            s.test(f"if block {_BULB} {_BULB_BLOCK}[lit=true]"),
            int(s.data(f"block {_COMPARATOR}", "OutputSignal")),
            s.test(f"if block {_LAMP} minecraft:redstone_lamp[lit=true]"),
        ])

    sample("idle")
    power(True)
    sample("first-rise-toggles-immediately")
    yield 1
    sample("comparator-still-waiting")
    yield 1
    sample("comparator-powers-lamp-at-two-ticks")
    yield 4
    sample("held-input-does-not-toggle-again")
    power(False)
    yield 2
    sample("falling-input-leaves-bulb-latched")

    # One tick of input changes the latch; the comparator follows the light,
    # not the input power. The lamp has its own four-tick switch-off delay.
    power(True)
    sample("next-rise-toggles-dark")
    yield 1
    power(False)
    yield 1
    sample("comparator-falls-lamp-stays-lit")
    power(True)
    yield 1
    power(False)
    yield 1
    sample("lamp-repowered-before-switch-off")
    yield 2
    sample("old-lamp-deadline-does-not-extinguish")

    power(True)
    yield 1
    power(False)
    yield 1
    sample("lamp-loses-power-again")
    yield 3
    sample("lamp-lit-one-tick-before-new-deadline")
    yield 1
    sample("lamp-off-at-new-deadline")

    # Two independent rises one game tick apart produce a light pulse too
    # short for the comparator. A stray output pulse would light the lamp.
    power(True)
    sample("short-bulb-pulse-start")
    yield 1
    power(False)
    power(True)
    sample("short-bulb-pulse-end")
    power(False)
    yield 1
    sample("comparator-rechecks-and-filters-short-pulse")
    yield 5
    sample("filtered-pulse-does-not-replay")

    # A two-tick pulse that reaches the lamp must light it immediately and
    # remain visible for four more ticks after the comparator falls.
    power(True)
    yield 1
    power(False)
    yield 1
    sample("short-comparator-output-start")
    power(True)
    yield 1
    power(False)
    yield 1
    sample("short-comparator-output-end")
    yield 3
    sample("lamp-stretches-short-output")
    yield 1
    sample("stretched-lamp-pulse-ends")

    # Sample columns: bulb input power, bulb latched light, comparator level, lamp light.
    s.observe("bulb-comparator-lamp-frozen-trace", trace, [
        ["idle", False, False, 0, False],
        ["first-rise-toggles-immediately", True, True, 0, False],
        ["comparator-still-waiting", True, True, 0, False],
        ["comparator-powers-lamp-at-two-ticks", True, True, 15, True],
        ["held-input-does-not-toggle-again", True, True, 15, True],
        ["falling-input-leaves-bulb-latched", False, True, 15, True],
        ["next-rise-toggles-dark", True, False, 15, True],
        ["comparator-falls-lamp-stays-lit", False, False, 0, True],
        ["lamp-repowered-before-switch-off", False, True, 15, True],
        ["old-lamp-deadline-does-not-extinguish", False, True, 15, True],
        ["lamp-loses-power-again", False, False, 0, True],
        ["lamp-lit-one-tick-before-new-deadline", False, False, 0, True],
        ["lamp-off-at-new-deadline", False, False, 0, False],
        ["short-bulb-pulse-start", True, True, 0, False],
        ["short-bulb-pulse-end", True, False, 0, False],
        ["comparator-rechecks-and-filters-short-pulse", False, False, 0, False],
        ["filtered-pulse-does-not-replay", False, False, 0, False],
        ["short-comparator-output-start", False, True, 15, True],
        ["short-comparator-output-end", False, False, 0, True],
        ["lamp-stretches-short-output", False, False, 0, True],
        ["stretched-lamp-pulse-ends", False, False, 0, False],
    ])
    s.observe("bulb-and-lamp-finish-intact-and-off", s.test(
        f"if block {_BULB} {_BULB_BLOCK}[powered=false,lit=false] "
        f"if block {_LAMP} minecraft:redstone_lamp[lit=false]"), True)

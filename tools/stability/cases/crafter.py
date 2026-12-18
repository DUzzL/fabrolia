"""Frozen crafter pulses: preserve ingredients, report occupied slots and deliver sticks across a grid edge."""

CLIENTS = 0

_X, _Y = 12288, 80
_CRAFTER = f"{_X + 127} {_Y} -129"
_BARREL = f"{_X + 128} {_Y} -129"
_COMPARATOR = f"{_X + 127} {_Y} -128"
_DUST = f"{_X + 127} {_Y} -127"
_INPUT = f"{_X + 127} {_Y} -130"
_DROPPER = f"{_X + 126} {_Y} -129"
_FEED_POWER = f"{_X + 125} {_Y} -129"
_PLANKS = "oak_planks"
_SITE_ITEMS = f"type=minecraft:item,x={_X + 127},y={_Y},z=-129,distance=..128"


def _put(s, pos, state):
    s.cmd(f"setblock {pos} minecraft:{state}")


def _contents(pos, slots):
    # Items is sparse: require every named slot and rule out all extra stacks.
    return " ".join([*(f"if items block {pos} container.{slot} minecraft:{item}[count~{n}]"
                       for slot, item, n in slots), f"unless data block {pos} Items[{len(slots)}]"])


def _ledger(s, label, grid, sticks=0, *, feeder=()):
    barrel = ((0, "stick", sticks),) if sticks else ()
    loose = _SITE_ITEMS if s.shared else "type=minecraft:item"
    s.observe(label, s.test(f"{_contents(_CRAFTER, grid)} {_contents(_DROPPER, feeder)} "
                            f"{_contents(_BARREL, barrel)} unless entity @e[{loose}]"), True)


def _feed(s):
    _put(s, _FEED_POWER, "redstone_block")
    yield 4
    _put(s, _FEED_POWER, "air")
    yield 2  # Allow the comparator to see any change caused by the dropper.


def _rise(s):
    _put(s, _INPUT, "air")
    yield 1
    _put(s, _INPUT, "redstone_block")


def stages(s):
    s.force(_X + 125, -130, _X + 128, -127)
    yield 0

    # Products go east across the X border; the crafter's slot signal goes south across Z=-128.
    s.fill("minecraft:stone", _X + 127, _Y - 1, -128, _X + 127, _Y - 1, -127)
    _put(s, _BARREL, "barrel")
    _put(s, _CRAFTER, "crafter[orientation=east_up]")
    _put(s, _DROPPER, "dropper[facing=east]")
    _put(s, _COMPARATOR, "comparator[facing=north]")
    _put(s, _DUST, "redstone_wire")
    yield 2
    trace = []

    def sample(phase):
        trace.append([phase, int(s.data(f"block {_COMPARATOR}", "OutputSignal"))])

    sample("empty")
    # Leave only slots 1 and 8 enabled. Two planks so far apart do not form a recipe.
    s.cmd(f"data merge block {_CRAFTER} {{disabled_slots:[I;0,2,3,4,5,6,7]}}")
    yield 1
    sample("disabled-slots-not-yet-visible")
    yield 1
    sample("disabled-slots-only")
    for slot in (1, 8):
        s.cmd(f"item replace block {_CRAFTER} container.{slot} with minecraft:{_PLANKS} 3")
    yield 2
    sample("two-diagonal-stacks")
    s.observe("crafter-occupied-and-disabled-slots-power-dust",
              s.test(f"if block {_DUST} minecraft:redstone_wire[power=9]"), True)

    # Neither plank stack can accept cobblestone, and the empty slots are disabled.
    diagonal = ((1, _PLANKS, 3), (8, _PLANKS, 3))
    probe = ((0, "cobblestone", 1),)
    s.cmd(f"item replace block {_DROPPER} container.0 with minecraft:cobblestone")
    yield from _feed(s)
    _ledger(s, "crafter-blocked-feeder-keeps-its-item", diagonal, feeder=probe)

    _put(s, _INPUT, "redstone_block")
    yield 4
    s.observe("crafter-invalid-grid-is-powered-but-not-crafting",
              s.test(f"if block {_CRAFTER} minecraft:crafter[triggered=true,crafting=false]"), True)
    _ledger(s, "crafter-invalid-grid-keeps-all-ingredients", diagonal, feeder=probe)

    # Move the misplaced stack through the dropper. Slot 4 is directly below 1;
    # the dropper must skip disabled empties and balance the two enabled stacks.
    s.cmd(f"item replace block {_DROPPER} container.0 from block {_CRAFTER} container.8")
    s.cmd(f"item replace block {_CRAFTER} container.8 with minecraft:air")
    s.cmd(f"data merge block {_CRAFTER} {{disabled_slots:[I;0,2,3,5,6,7,8]}}")
    yield 2
    sample("one-occupied-slot")
    for delivered in (1, 2, 3):
        yield from _feed(s)
        left = 3 - delivered
        _ledger(s, f"crafter-feeder-delivery-{delivered}", ((1, _PLANKS, 3), (4, _PLANKS, delivered)),
                feeder=((0, _PLANKS, left),) if left else ())
        sample(f"feeder-delivery-{delivered}")
    yield 8
    full = ((1, _PLANKS, 3), (4, _PLANKS, 3))
    _ledger(s, "crafter-valid-grid-under-old-power-does-not-start", full)

    # Vanilla's vertical pair of planks makes four sticks. No tick before +4
    # may consume a pair, and held power must not craft the remaining pairs.
    yield from _rise(s)
    yield 3
    _ledger(s, "crafter-valid-pulse-still-pending-at-three-ticks", full)
    yield 1
    two_pairs = ((1, _PLANKS, 2), (4, _PLANKS, 2))
    _ledger(s, "crafter-first-four-sticks-cross-border", two_pairs, 4)
    yield 12
    _ledger(s, "crafter-held-power-crafts-only-once", two_pairs, 4)
    sample("after-first-craft")

    yield from _rise(s)
    yield 4
    _ledger(s, "crafter-second-pulse-merges-four-more-sticks", ((1, _PLANKS, 1), (4, _PLANKS, 1)), 8)
    yield from _rise(s)
    yield 4
    _ledger(s, "crafter-third-pulse-consumes-last-pair", (), 12)
    sample("ingredients-spent-comparator-still-high")
    yield 1
    sample("one-tick-after-last-craft")
    yield 1
    sample("two-ticks-after-last-craft")
    s.observe("crafter-empty-grid-still-signals-disabled-slots",
              s.test(f"if block {_DUST} minecraft:redstone_wire[power=7]"), True)

    yield from _rise(s)
    yield 4
    _ledger(s, "crafter-empty-pulse-leaves-exactly-twelve-sticks", (), 12)
    s.observe("crafter-frozen-comparator-trace", trace, [
        ["empty", 0], ["disabled-slots-not-yet-visible", 0], ["disabled-slots-only", 7],
        ["two-diagonal-stacks", 9], ["one-occupied-slot", 8],
        ["feeder-delivery-1", 9], ["feeder-delivery-2", 9], ["feeder-delivery-3", 9],
        ["after-first-craft", 9], ["ingredients-spent-comparator-still-high", 9],
        ["one-tick-after-last-craft", 9], ["two-ticks-after-last-craft", 7],
    ])

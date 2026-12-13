"""Item conservation and tick order at the x=127/128 region boundary.

Catch hoppers that move while locked, lose or duplicate a handoff, or forget
an empty receiver's visit when computing its cooldown (Lithium fix in 7f9bb66).
A loose stack shared by two intakes exposes stale copies and lost remainders.
A full dropper destination must preserve the source without spilling or
replaying the pulse. Sided furnace routing must preserve fuel and deliver
exactly the recipe output, never raw ore or extra ingots.
"""

import re

from cases._entity_clock import force_active

CLIENTS = 0
FIXES = ("7f9bb66",)
# Include either intake and the dropper's spill area, not drops from distant machines.
_LOOSE = "type=minecraft:item,x=112,y=-64,z=2048,dx=31,dy=383,dz=63"


def _place(s, pos, block, stacks=()):
    items = ",".join(
        f'{{Slot:{slot}b,id:"minecraft:{item}",count:{count}}}'
        for slot, item, count in stacks
    )
    nbt = f"{{Items:[{items}]}}" if items else ""
    s.cmd(f"setblock {pos} minecraft:{block}{nbt}")


def _replace_slot_zero(s, pos, item, count):
    s.cmd(f"item replace block {pos} container.0 with minecraft:{item} {count}")


def _fields(compound):
    # Only our plain, component-free stacks are read here. Key order is immaterial.
    return {
        key.strip(): value.strip()
        for field in compound.strip()[1:-1].split(",")
        for key, value in [field.split(":", 1)]
    }


def _stack(fields):
    return [fields["id"].strip('"').removeprefix("minecraft:"), int(fields["count"])]


def _inventory(s, pos):
    items = s.data(f"block {pos}", "Items")
    if items == "[]":
        return []
    slots = []
    for compound in re.split(r"(?<=\})\s*,\s*(?=\{)", items[1:-1].strip()):
        fields = _fields(compound)
        slots.append([int(fields["Slot"].removesuffix("b")), *_stack(fields)])
    return sorted(slots)


def _loose(s):
    selector = _LOOSE if s.shared else 'type=minecraft:item'
    count = s.count(selector)
    s.check(count <= 1, f"Unexpected loose item entities: {count}")
    if not count:
        return []
    return [_stack(_fields(s.data(f"entity @e[{selector},limit=1]", "Item")))]


def _observe(s, label, boxes, expected, *, loose=()):
    s.observe(
        label,
        {"inventories": [_inventory(s, pos) for pos in boxes], "loose": _loose(s)},
        {"inventories": expected, "loose": list(loose)},
    )


def _hopper_chain(s):
    source = "127 65 2066"
    sender = "127 64 2066"
    receiver = "128 64 2066"
    sink = "129 64 2066"
    power = "126 64 2066"
    boxes = (source, sender, receiver, sink)
    iron = [0, "iron_ingot", 1]
    gold = [0, "gold_ingot", 1]
    diamond = [0, "diamond", 1]
    source_diamond = [1, "diamond", 1]

    _place(s, sink, "barrel")
    # Register the empty receiver first and let it idle before the first send.
    # A receiver already visited this frame gets 7 ticks; otherwise it gets 8
    # and spends the first immediately. Both cases must deliver on frame 8.
    _place(s, receiver, "hopper[facing=east]")
    _place(s, sender, "hopper[facing=east]", [iron])
    _place(s, source, "barrel", [gold, source_diamond])
    _place(s, power, "redstone_block")
    yield 12
    _observe(s, "hopper-locked-input-and-output", boxes, [[gold, source_diamond], [iron], [], []])

    _place(s, power, "air")
    yield 1
    first = [[source_diamond], [gold], [iron], []]
    _observe(s, "hopper-push-before-pull", boxes, first)
    yield 6
    _observe(s, "hopper-no-premature-transfer", boxes, first)
    yield 1
    _observe(s, "hopper-receiver-frame-eight", boxes, [[source_diamond], [gold], [], [iron]])
    yield 1
    _observe(s, "hopper-sender-eight-tick-spacing", boxes, [[], [diamond], [gold], [iron]])
    yield 24  # Through the last delivery and one more full hopper cooldown.
    _observe(s, "hopper-drained-without-duplicates", boxes,
             [[], [], [], [iron, [1, "gold_ingot", 1], [2, "diamond", 1]]])


def _hopper_pickup(s):
    west = "127 64 2069"
    east = "128 64 2069"
    boxes = (west, east)
    filler = [[slot, "stone", 64] for slot in range(1, 5)]

    def stock(quartz):
        return [[0, "quartz", quartz], *filler]

    _place(s, west, "hopper[facing=down]", stock(63))
    _place(s, east, "hopper[facing=down]", stock(62))
    # The entity belongs to x>=128, but its bounding box overlaps both intake
    # columns. It hovers in the suction volume above the hopper collision boxes.
    s.cmd('summon minecraft:item 128.0625 65.125 2069.5 '
          '{NoGravity:1b,Motion:[0.0d,0.0d,0.0d],Item:{id:"minecraft:quartz",count:5}}')
    yield 1
    _observe(s, "hopper-shared-pickup-partial-remainder", boxes, [stock(64), stock(64)],
             loose=[["quartz", 2]])

    # Remove two fixture items from each hopper to let either take the entire
    # remainder; do not pin the winner. Both winning or neither winning fails.
    for pos in boxes:
        _replace_slot_zero(s, pos, "quartz", 62)
    yield 9
    s.observe("hopper-shared-remainder-exactly-once",
              {"inventories": sorted(_inventory(s, pos) for pos in boxes), "loose": _loose(s)},
              {"inventories": [stock(62), stock(64)], "loose": []})


def _dropper(s):
    sender = "127 64 2072"
    sink = "128 64 2072"
    power = "126 64 2072"
    boxes = (sender, sink)
    filler = [[slot, "stone", 64] for slot in range(1, 27)]

    def state(remaining, received):
        return [[[0, "copper_ingot", remaining]], [[0, "copper_ingot", received], *filler]]

    supply, full = state(3, 64)
    _place(s, sender, "dropper[facing=east]", supply)
    _place(s, sink, "barrel", full)
    _place(s, power, "redstone_block")
    yield 8
    _observe(s, "dropper-blocked-no-loss-or-spill", boxes, [supply, full])

    # Free two spaces while the pulse is still high. It must not retry a
    # blocked attempt or use up either space before a new rising edge.
    _replace_slot_zero(s, sink, "copper_ingot", 62)
    yield 8
    open_sink = state(3, 62)
    _observe(s, "dropper-held-power-no-retry", boxes, open_sink)
    _place(s, power, "air")
    yield 1
    _place(s, power, "redstone_block")
    yield 3
    _observe(s, "dropper-before-four-tick-delay", boxes, open_sink)
    yield 1
    transferred = state(2, 63)
    _observe(s, "dropper-one-item-on-next-pulse", boxes, transferred)
    yield 12
    _observe(s, "dropper-no-second-item-while-held", boxes, transferred)


def _start_furnace(s):
    ore = "128 66 2075"
    fuel = "127 65 2075"
    furnace = "128 65 2075"
    output = "128 64 2075"
    sink = "127 64 2075"
    _place(s, furnace, "blast_furnace")
    _place(s, ore, "hopper[facing=down]", [[0, "raw_iron", 1]])
    _place(s, fuel, "hopper[facing=east]", [[0, "diamond", 1], [1, "coal", 2]])
    _place(s, output, "hopper[facing=west]")
    _place(s, sink, "barrel")
    return (ore, fuel, furnace, output, sink)


def _check_furnace(s, boxes, started):
    rejected_fuel = [[0, "diamond", 1]]
    spare_fuel = [1, "coal", 1]
    ingot = [[0, "iron_ingot", 1]]
    # Vanilla raw iron takes 100 blast-furnace ticks. The first can occur on
    # frame 1 or 2 depending on whether the hoppers feed before its visit.
    yield 99 - (s.ticks() - started)
    _observe(s, "blast-furnace-sided-inputs-before-cook", boxes,
             [[], rejected_fuel, [[0, "raw_iron", 1], spare_fuel], [], []])
    yield 3
    _observe(s, "blast-furnace-extracts-only-finished-output", boxes,
             [[], rejected_fuel, [spare_fuel], ingot, []])
    yield 16  # More than enough to eject, but never to cook anything else.
    _observe(s, "blast-furnace-one-ingot-delivered", boxes,
             [[], rejected_fuel, [spare_fuel], [], ingot])


def stages(s):
    force_active(s, 126, 2064, 129, 2079)
    yield 0
    # Let the furnace cook during the other fixtures' steps on separate rows.
    furnace = _start_furnace(s)
    started = s.ticks()
    yield from _hopper_chain(s)
    yield from _hopper_pickup(s)
    yield from _dropper(s)
    yield from _check_furnace(s, furnace, started)

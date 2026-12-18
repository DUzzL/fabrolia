"""One quasi-power source, two independent piston updates across grid edges."""

_Y, _Z_EDGE = 80, -128
_X_EDGE = 128 + 4096
_Z = _Z_EDGE - 2
_WEST, _EAST = _X_EDGE - 1, _X_EDGE + 1
_POWER = (_X_EDGE, _Y + 1, _Z)
_WEST_UPDATE = (_WEST, _Y - 1, _Z)
_EAST_UPDATE = (_EAST, _Y - 1, _Z)
_CARGO = ((_WEST, "gold_block"), (_EAST, "diamond_block"))

_IDLE = "sticky_piston[facing=south,extended=false]"
_EXTENDED = "sticky_piston[facing=south,extended=true]"
_MOVING = "moving_piston[facing=south]"
_HEAD = "piston_head[facing=south,type=sticky]"
# Base, front, landing. None denotes the lane's payload.
_FRAMES = {
    "home": (_IDLE, None, "air"),
    "pushing": (_EXTENDED, _MOVING, _MOVING),
    "out": (_EXTENDED, _HEAD, None),
    "pulling": (_MOVING, _MOVING, "air"),
}


def _at(pos):
    x, y, z = pos
    return f"{x} {y} {z}"


def _put(s, pos, state):
    s.cmd(f"setblock {_at(pos)} minecraft:{state}")


def _see(s, label, west, east, *, powered=False):
    source = "redstone_block" if powered else "air"
    conditions = [f"if block {_at(_POWER)} minecraft:{source}"]
    for (x, cargo), phase in zip(_CARGO, (west, east)):
        # Air above each base rules out an ordinary powered conductor.
        conditions.append(f"if block {x} {_Y + 1} {_Z} minecraft:air")
        for z, state in enumerate(_FRAMES[phase], _Z):
            conditions.append(f"if block {x} {_Y} {z} minecraft:{state or cargo}")
        conditions.append(f"if block {x} {_Y} {_Z + 3} minecraft:air")
    s.observe(f"piston-qc-{label}", s.test(" ".join(conditions)), True)


def stages(s):
    # Quasi-power reaches the west base across the X edge. The lanes push
    # from Z=-129 to Z=-128, and the source is adjacent to neither piston.
    s.force(_WEST, _Z, _EAST, _Z + 3)
    yield 0

    for x, cargo in _CARGO:
        _put(s, (x, _Y, _Z), _IDLE)
        _put(s, (x, _Y, _Z + 1), cargo)
    _see(s, "fixture", "home", "home")

    _put(s, _POWER, "redstone_block")
    yield 4
    _see(s, "high-without-updates-stays-home", "home", "home", powered=True)

    # Glass below the base gives it a neighbor update, but no power.
    _put(s, _WEST_UPDATE, "glass")
    _see(s, "west-update-waits-for-event", "home", "home", powered=True)
    yield 1
    _see(s, "west-starts-with-east-still-dormant", "pushing", "home", powered=True)
    _put(s, _EAST_UPDATE, "glass")
    yield 1
    _see(s, "staggered-pushes-overlap", "pushing", "pushing", powered=True)
    yield 1
    _see(s, "west-settles-one-tick-before-east", "out", "pushing", powered=True)
    yield 1
    _see(s, "both-payloads-settle-across-edge", "out", "out", powered=True)

    _put(s, _POWER, "air")
    yield 4
    _see(s, "low-without-updates-stays-out", "out", "out")

    # Notify the east base while low, then restore quasi-power before
    # its queued release can run. It must not retract on stale power.
    _put(s, _EAST_UPDATE, "air")
    _put(s, _POWER, "redstone_block")
    yield 1
    _see(s, "repower-cancels-queued-east-release", "out", "out", powered=True)

    _put(s, _POWER, "air")
    _put(s, _EAST_UPDATE, "glass")
    _see(s, "unpowered-east-update-waits-for-event", "out", "out")
    yield 1
    _see(s, "east-retracts-with-west-still-latched", "out", "pulling")
    yield 1
    _see(s, "east-retraction-still-moving-on-second-tick", "out", "pulling")
    yield 1
    _see(s, "east-settles-with-west-still-latched", "out", "home")

    _put(s, _WEST_UPDATE, "air")
    yield 1
    _see(s, "west-retracts-only-after-its-own-update", "pulling", "home")
    yield 2
    _see(s, "both-payloads-return", "home", "home")
    yield 4
    _see(s, "no-late-motion", "home", "home")
    # Include drops outside the sweep, but not at other sites.
    items = f"type=minecraft:item,x={_X_EDGE - 32},y=-64,z={_Z_EDGE - 32},dx=63,dy=383,dz=63"
    s.observe("piston-qc-item-drops", s.count(items if s.shared else "type=minecraft:item"), 0)

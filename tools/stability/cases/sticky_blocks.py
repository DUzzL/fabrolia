"""Push and pull adjacent slime and honey assemblies with distinct side cargo."""

_Y, _Z_EDGE = 80, 128
_X_EDGE = 128 + 6144
_BASE_X, _START_X = _X_EDGE - 2, _X_EDGE - 1
_SLIME_Z, _HONEY_Z = _Z_EDGE - 1, _Z_EDGE
# (Y, Z, block); the first block is the one in front of the piston.
_SLIME = (
    (_Y, _SLIME_Z, "slime_block"),
    (_Y, 126, "slime_block"),
    (_Y, 125, "amethyst_block"),
    (_Y + 1, 126, "emerald_block"),
)
_HONEY = (
    (_Y, _HONEY_Z, "honey_block"),
    (_Y, 129, "lapis_block"),
    (_Y - 1, _HONEY_Z, "gold_block"),
)
_STOP = (_X_EDGE, _Y, 125)
_SLIME_POWER = (_BASE_X - 1, _Y, _SLIME_Z)
_HONEY_POWER = (_BASE_X - 1, _Y, _HONEY_Z)

_IDLE = "sticky_piston[facing=east,extended=false]"
_EXTENDED = "sticky_piston[facing=east,extended=true]"
_MOVING = "moving_piston[facing=east]"
_HEAD = "piston_head[facing=east,type=sticky]"
# Base, front of piston, side origins, landings. None denotes the row's cargo.
_FRAMES = {
    "home": (_IDLE, None, None, "air"),
    "pushing": (_EXTENDED, _MOVING, "air", _MOVING),
    "out": (_EXTENDED, _HEAD, "air", None),
    "pulling": (_MOVING, _MOVING, _MOVING, "air"),
}


def _at(pos):
    x, y, z = pos
    return f"{x} {y} {z}"


def _put(s, pos, state):
    s.cmd(f"setblock {_at(pos)} minecraft:{state}")


def _sweep(cargo, phase):
    base, front, side, landing = _FRAMES[phase]
    y, z, _ = cargo[0]
    yield (_BASE_X, y, z), base
    for i, (y, z, material) in enumerate(cargo):
        yield (_START_X, y, z), (side if i else front) or material
        yield (_X_EDGE, y, z), landing or material
        yield (_X_EDGE + 1, y, z), "air"


def _see(s, label, slime, honey, *, blocked=False):
    conditions = []
    for cargo, phase in ((_SLIME, slime), (_HONEY, honey)):
        for pos, state in _sweep(cargo, phase):
            if blocked and pos == _STOP:
                state = "obsidian"
            conditions.append(f"if block {_at(pos)} minecraft:{state}")
    s.observe(f"adhesion-{label}", s.test(" ".join(conditions)), True)


def stages(s):
    # Both assemblies push across the X edge; their cores touch across Z=128.
    s.force(_BASE_X - 1, 125, _X_EDGE + 1, 129)
    yield 0

    for cargo in (_SLIME, _HONEY):
        y, z, _ = cargo[0]
        _put(s, (_BASE_X, y, z), _IDLE)
        for y, z, material in cargo:
            _put(s, (_START_X, y, z), material)
    # Obsidian is in the amethyst's path, not the piston shaft. The
    # amethyst attaches to a second slime block on the side of the core.
    _put(s, _STOP, "obsidian")
    _see(s, "fixture-with-obstructed-side-branch", "home", "home", blocked=True)
    _put(s, _SLIME_POWER, "redstone_block")
    yield 4
    _see(s, "obstructed-slime-moves-nothing", "home", "home", blocked=True)

    # Honey must move even while touching the obstructed slime group.
    _put(s, _HONEY_POWER, "redstone_block")
    yield 1
    _see(s, "honey-push-starts-with-slime-obstructed", "home", "pushing", blocked=True)
    yield 1
    _see(s, "honey-side-cargo-still-moving-on-second-tick", "home", "pushing", blocked=True)
    yield 1
    _see(s, "only-honey-and-its-side-cargo-settle", "home", "out", blocked=True)
    _put(s, _HONEY_POWER, "air")
    yield 1
    _see(s, "honey-side-cargo-retracts", "home", "pulling", blocked=True)
    yield 2
    _see(s, "honey-and-side-cargo-return", "home", "home", blocked=True)

    # The remote obstruction doesn't notify the powered piston. Update
    # it with glass below the base, outside either assembly's sweep.
    _put(s, _STOP, "air")
    yield 4
    _see(s, "cleared-branch-waits-for-update", "home", "home")
    _put(s, (_BASE_X, _Y - 1, _SLIME_Z), "glass")
    _see(s, "updated-slime-waits-for-event", "home", "home")
    yield 1
    _see(s, "slime-recovers-with-entire-branch-in-motion", "pushing", "home")
    yield 1
    _see(s, "slime-branch-still-moving-on-second-tick", "pushing", "home")
    yield 1
    _see(s, "only-slime-and-its-branch-settle", "out", "home")

    # Bring honey alongside slime at the other end of the sweep. A pull
    # on the slime group must now leave the touching honey group there.
    _put(s, _HONEY_POWER, "redstone_block")
    yield 3
    _see(s, "both-assemblies-touch-at-landings", "out", "out")
    _put(s, _SLIME_POWER, "air")
    yield 1
    _see(s, "only-slime-branch-is-pulled", "pulling", "out")
    yield 1
    _see(s, "slime-pull-still-moving-on-second-tick", "pulling", "out")
    yield 1
    _see(s, "slime-branch-returns-with-honey-still-out", "home", "out")
    _put(s, _HONEY_POWER, "air")
    yield 3
    _see(s, "all-original-blocks-return", "home", "home")
    yield 4
    _see(s, "no-late-motion", "home", "home")
    # Include drops outside the sweep, but not at other sites.
    items = f"type=minecraft:item,x={_X_EDGE - 32},y=-64,z={_Z_EDGE - 32},dx=63,dy=383,dz=63"
    s.observe("adhesion-item-drops", s.count(items if s.shared else "type=minecraft:item"), 0)

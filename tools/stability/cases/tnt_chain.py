"""Follow a redstone-primed TNT block and its blast-primed successor across a chunk border."""

from cases._entity_clock import force_active

_X = 18432
_PRIMARY = f"{_X + 127} 80 24"
_SECONDARY = f"{_X + 128} 80 24"
_POWER = f"{_X + 126} 80 24"
_FIRST_GLASS = (f"{_X + 127} 80 23", f"{_X + 128} 80 23")
_SECOND_GLASS = f"{_X + 129} 80 24"
_CONTROLS = ((f"{_X + 127} 80 25", "obsidian"), (f"{_X + 128} 80 25", "obsidian"))
_TNT = "type=minecraft:tnt"
TNT_AREA = f"{_TNT},x={_X + 128},y=80,z=24,distance=..128"
_ENTITY = f"entity @e[{TNT_AREA},limit=1]"


def _see(s, label, primed, *blocks):
    s.observe(label, {
        "primed": s.count(TNT_AREA),
        "blocks": s.test(" ".join(f"if block {pos} minecraft:{state}" for pos, state in blocks)),
    }, {"primed": primed, "blocks": True})


def _fuse(s):
    return int(s.data(_ENTITY, "fuse").removesuffix("s"))


def stages(s):
    force_active(s, _X + 112, 16, _X + 143, 31)
    yield 0

    # The full-block floor keeps both charges close to their initial cells.
    # The exposed glass is close to the blast on each side of the border.
    s.fill("minecraft:obsidian", _X + 124, 79, 21, _X + 131, 79, 27)
    s.fill("minecraft:obsidian", _X + 127, 80, 25, _X + 128, 80, 25)
    s.fill("minecraft:glass", _X + 127, 80, 23, _X + 128, 80, 23)
    s.cmd(f"setblock {_PRIMARY} minecraft:tnt")
    s.cmd(f"setblock {_SECONDARY} minecraft:tnt")
    intact = tuple((pos, "glass") for pos in _FIRST_GLASS)
    shattered = tuple((pos, "air") for pos in _FIRST_GLASS)
    _see(s, "tnt-chain-idle", 0, (_PRIMARY, "tnt"), (_SECONDARY, "tnt"), *intact, *_CONTROLS)

    s.cmd(f"setblock {_POWER} minecraft:redstone_block")
    s.cmd(f"setblock {_POWER} minecraft:air")
    _see(s, "tnt-chain-redstone-primes-only-west", 1, (_POWER, "air"),
         (_PRIMARY, "air"), (_SECONDARY, "tnt"), *intact)
    s.observe("tnt-chain-primary-full-fuse", _fuse(s), 80)
    original = s.data(_ENTITY, "UUID")

    yield 1
    s.observe("tnt-chain-first-tick", _fuse(s), 79)
    yield 78
    s.observe("tnt-chain-last-tick-before-blast", _fuse(s), 1)
    _see(s, "tnt-chain-no-early-blast", 1, (_SECONDARY, "tnt"), *intact)
    yield 1
    _see(s, "tnt-chain-first-blast-breaks-glass-on-both-sides", 1,
         (_SECONDARY, "air"), *shattered, *_CONTROLS)

    # Block destruction replaces the eastern TNT with a different entity.
    # Its randomized shortened fuse may already have ticked once.
    fuse = _fuse(s)
    s.note("tnt-chain-secondary-fuse", ticks=fuse)
    s.observe("tnt-chain-new-short-fuse-across-border", {
        "east": s.test(f"positioned {_X + 128.5} 80 24.5 if entity @e[{_TNT},distance=..0.5]"),
        "new_entity": s.data(_ENTITY, "UUID") != original,
        "short_fuse": 9 <= fuse <= 29,
    }, {"east": True, "new_entity": True, "short_fuse": True})

    # Install a fresh witness after the first blast. Only the successor
    # can break it, regardless of the first blast's randomized reach.
    s.cmd(f"setblock {_SECOND_GLASS} minecraft:glass")
    yield fuse - 1
    _see(s, "tnt-chain-secondary-still-primed", 1, (_SECOND_GLASS, "glass"))
    yield 1
    _see(s, "tnt-chain-second-blast", 0, (_SECOND_GLASS, "air"), *_CONTROLS)
    yield 4
    s.observe("tnt-chain-no-late-primed-entities", s.count(TNT_AREA), 0)

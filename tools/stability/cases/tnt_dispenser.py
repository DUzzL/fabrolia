"""Dispense real TNT into a wet then dry basin from the same inventory and circuit."""

from cases._entity_clock import force_active

_X = 20480
_DISPENSER = f"{_X + 128} 92 40"
_POWER = f"{_X + 127} 92 40"
_BASIN = (_X + 127, 80, 39, _X + 129, 83, 41)
_GLASS = f"{_X + 128} 79 40"
_TNT = "type=minecraft:tnt"
TNT_AREA = f"{_TNT},x={_X + 128},y=80,z=40,distance=..128"
_ENTITY = f"entity @e[{TNT_AREA},limit=1]"
_WITNESS = "type=minecraft:armor_stand,tag=tnt_water_witness"


def _see_dispenser(s, label, *, stock, powered, primed):
    state = f"dispenser[facing=down,triggered={str(powered).lower()}]"
    items = (
        f"if items block {_DISPENSER} container.0 minecraft:tnt[count~{stock}] "
        f"unless data block {_DISPENSER} Items[1]"
        if stock else f"unless data block {_DISPENSER} Items[0]"
    )
    s.observe(label, {
        "dispenser": s.test(f"if block {_DISPENSER} minecraft:{state}"),
        "inventory": s.test(items),
        "primed": s.count(TNT_AREA),
    }, {"dispenser": True, "inventory": True, "primed": primed})


def _before_blast(s, shot, medium):
    s.observe(f"tnt-dispenser-{shot}-appears-in-mouth", s.test(
        f"positioned {_X + 128.5} 91 40.5 if entity @e[{_TNT},distance=..0.5]"
    ), True)
    fuse = int(s.data(_ENTITY, "fuse").removesuffix("s"))
    # Vanilla processes the newborn in the same tick as the dispenser.
    s.observe(f"tnt-dispenser-{shot}-fuse-at-release", fuse, 79)
    yield fuse - 1
    seated = f"@e[{_TNT},x={_X + 127},y=80,z=39,dx=2,dy=0,dz=2,limit=1]"
    s.observe(f"tnt-dispenser-{shot}-seated-before-blast", s.test(
        f"if block {_GLASS} minecraft:glass positioned as {seated} if block ~ ~ ~ minecraft:{medium}"
    ), True)


def stages(s):
    force_active(s, _X + 112, 32, _X + 143, 47)
    yield 0

    # The witness is flush with the floor. A raised glass block catches a
    # drifting charge on an edge and can shield the stand from the blast.
    s.fill("minecraft:obsidian", _X + 126, 79, 38, _X + 130, 83, 42)
    s.fill("minecraft:water[level=0]", *_BASIN)
    s.cmd(f'summon minecraft:armor_stand {_X + 129.5} 80 39.4 {{Tags:["tnt_water_witness"]}}')
    s.cmd(f"setblock {_GLASS} minecraft:glass")
    s.cmd(f"setblock {_DISPENSER} minecraft:dispenser[facing=down]")
    s.cmd(f"item replace block {_DISPENSER} container.0 with minecraft:tnt 2")
    _see_dispenser(s, "tnt-dispenser-loaded", stock=2, powered=False, primed=0)

    s.cmd(f"setblock {_POWER} minecraft:redstone_block")
    yield 3
    _see_dispenser(s, "tnt-dispenser-held-before-fourth-tick", stock=2, powered=True, primed=0)
    yield 1
    _see_dispenser(s, "tnt-dispenser-held-fires-on-fourth-tick", stock=1, powered=True, primed=1)
    yield from _before_blast(s, "wet", "water[level=0]")
    s.observe("tnt-dispenser-wet-blast-witness-present", s.count(_WITNESS), 1)
    yield 1
    _see_dispenser(s, "tnt-dispenser-held-does-not-repeat", stock=1, powered=True, primed=0)
    s.observe("tnt-dispenser-wet-blast-spares-glass-not-stand", {
        "glass": s.test(f"if block {_GLASS} minecraft:glass"),
        "stand": s.count(_WITNESS),
    }, {"glass": True, "stand": 0})

    # Change only the medium. The same glass and dispenser remain in
    # place. A one-tick high signal must still deliver the scheduled shot.
    s.cmd(f"setblock {_POWER} minecraft:air")
    s.fill("minecraft:air replace minecraft:water", *_BASIN)
    s.cmd(f"setblock {_POWER} minecraft:redstone_block")
    yield 1
    s.cmd(f"setblock {_POWER} minecraft:air")
    yield 2
    _see_dispenser(s, "tnt-dispenser-short-pulse-before-fourth-tick", stock=1, powered=False, primed=0)
    yield 1
    _see_dispenser(s, "tnt-dispenser-short-pulse-fires-on-fourth-tick", stock=0, powered=False, primed=1)
    yield from _before_blast(s, "dry", "air")
    yield 1
    s.observe("tnt-dispenser-dry-blast-breaks-same-glass", s.test(f"if block {_GLASS} minecraft:air"), True)
    _see_dispenser(s, "tnt-dispenser-dry-fuse-expires", stock=0, powered=False, primed=0)
    yield 4
    s.observe("tnt-dispenser-no-late-primed-entities", s.count(TNT_AREA), 0)

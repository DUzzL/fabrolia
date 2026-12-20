"""A server stall under two seconds against a minecart chunk loader (world eater report, 2026-12-18).

Layout as portal_hol: a clock in the Nether sends a minecart through a loader portal every CYCLE ticks;
each arrival places vanilla's PORTAL ticket (300 ticks) on the Overworld exit chunk, which nothing else
keeps loaded; a repeating command block there counts its ticks and records every loader arrival.

The event has no slow portal: the clock force-loads ungenerated Overworld terrain, which vanilla
generates inside the command (ServerLevel.setChunkForced loads the chunk), so the server stalls for
about a second. That is below vanilla's two-second skip, so vanilla then catches up the missed ticks
back to back. In vanilla every level runs in each of those ticks, so the loader cart still crosses
two ticks after it leaves and the exit chunk never stops ticking. The loader leaves a few ticks into
the catch-up.

Observed (compared with vanilla): missed exit-chunk ticks around the event and the spread of the loader
carts' crossing delays in game ticks.
"""

import re

from cases.portal_hol import (CLOCK, CYCLE, EX, EZ, LX, LZ, NETHER, OVERWORLD, PROBE, Y,
                              _clock_block, _forceload, _ints, _missed, _portal)

TERRAIN = 'normal'
TRIGGER_AT = CYCLE - 8       # the stall, eight ticks before a loader cart
# 12 x 12 ungenerated chunks: about a second of generation inside the command, below the skip.
STALL = ((40000, 0, 191),)

PACK = {
    'data/hol/function/loader.mcfunction': (
        'scoreboard players add #timer hol 1\n'
        f'execute if score #trigger hol matches 1 if score #timer hol matches {TRIGGER_AT} run function hol:stall\n'
        f'execute if score #timer hol matches {CYCLE}.. run function hol:send\n'
    ),
    'data/hol/function/send.mcfunction': (
        'scoreboard players set #timer hol 0\n'
        f'summon minecraft:minecart {LX + 1.5} {Y} {LZ + 0.5} {{Tags:["hol_loader"]}}\n'
        'data modify storage hol:log depart append value 0\n'
        'execute store result storage hol:log depart[-1] int 1 run time query gametime\n'
    ),
    'data/hol/function/stall.mcfunction': (
        'scoreboard players set #trigger hol 0\n'
        + ''.join(f'execute in {OVERWORLD} run forceload add {x} {z} {x + w} {z + w}\n' for x, z, w in STALL)
        + 'execute store result score #slowAt hol run time query gametime\n'
    ),
    'data/hol/function/probe.mcfunction': (
        'scoreboard players add #probe hol 1\n'
        'execute as @e[type=minecraft:minecart,tag=hol_loader,distance=..12] run function hol:arrive\n'
        'kill @e[type=minecraft:item,distance=..12]\n'
    ),
    'data/hol/function/arrive.mcfunction': (
        'data modify storage hol:log arrive append value 0\n'
        'execute store result storage hol:log arrive[-1] int 1 run time query gametime\n'
        'kill @s\n'
    ),
}

DIAG = r'\b((?:netherHold|netherDue|mainClock(?:BehindMax|CatchUpUnits|LeadWait))\w*)=(\d+)'


def _diag(s, label):
    if s.profile == 'vanilla':
        return {}
    reply = s.cmd('fabrolia regions debug orderids')
    values = {k: int(v) for k, v in re.findall(DIAG, reply)}
    s.note(label, **values)
    return values


def run(s):
    s.cmd('scoreboard objectives add hol dummy')
    for name in ('#timer', '#trigger', '#probe'):
        s.cmd(f'scoreboard players set {name} hol 0')
    s.cmd('data modify storage hol:log depart set value []')
    s.cmd('data modify storage hol:log arrive set value []')

    _forceload(s, NETHER, LX - 16, LZ - 8, LX + 32, LZ + 8)
    _portal(s, NETHER, LX, LZ)
    _forceload(s, OVERWORLD, EX - 16, EZ - 16, EX + 16, EZ + 16)
    _portal(s, OVERWORLD, EX, EZ)
    _clock_block(s, OVERWORLD, PROBE, 'hol:probe')
    _clock_block(s, NETHER, CLOCK, 'hol:loader')
    s.until_ticks(lambda: len(_ints(s, 'arrive')) >= 1, 'The first loader cart did not arrive', 2 * CYCLE)
    s.cmd(f'execute in {OVERWORLD} run forceload remove {EX - 16} {EZ - 16} {EX + 16} {EZ + 16}')

    s.wait_ticks(CYCLE)
    s.observe('steady-missed-ticks', _missed(s, 2 * CYCLE))
    _diag(s, 'diag-before')

    s.cmd('scoreboard players set #trigger hol 1')
    s.until_ticks(lambda: s.score('#trigger', 'hol') == 0, 'The stall was not triggered', 2 * CYCLE)
    s.observe('event-missed-ticks', _missed(s, 3 * CYCLE))
    for x, z, w in STALL:
        s.cmd(f'execute in {OVERWORLD} run forceload remove {x} {z} {x + w} {z + w}')

    depart, arrive = _ints(s, 'depart'), _ints(s, 'arrive')
    delays = [a - d for d, a in zip(depart, arrive)]
    s.note('loader-crossings', depart=depart, arrive=arrive, delays=delays, slow_at=s.score('#slowAt', 'hol'))
    s.check(len(delays) >= 4, f'Too few loader crossings: {delays}')
    s.observe('loader-delay-spread', max(delays) - min(delays))
    s.observe('loader-carts-lost', len(depart) - len(arrive) > 1)
    _diag(s, 'diag-after')

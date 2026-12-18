"""portal_hol after vanilla's overload skip (world eater report, 2026-12-18).

As portal_hol, but the force-loaded area is large enough that its generation (inside the command) stalls
the server for well over two seconds. Vanilla then skips its backlog once ("Can't keep up!") and does not
skip again for fifteen seconds, so the slow destination's stall that follows is caught up back to back.
The loader cart leaves a few ticks into that catch-up. In vanilla every level runs in each caught-up tick:
the cart crosses on time and the exit chunk never stops ticking.
"""

import re

from cases.portal_hol import (CLOCK, CYCLE, EX, EZ, LX, LZ, NETHER, OVERWORLD, PROBE, SX, Y,
                              _clock_block, _forceload, _ints, _missed, _portal)

TERRAIN = 'normal'
TRIGGER_AT = CYCLE - 7       # the slow cart, seven ticks before a loader cart
# Two 16 x 16 ungenerated areas: several seconds of generation inside the command, above the skip.
BUSY = ((40000, 0), (40000, 256))

PACK = {
    'data/hol/function/loader.mcfunction': (
        'scoreboard players add #timer hol 1\n'
        f'execute if score #trigger hol matches 1 if score #timer hol matches {TRIGGER_AT} run function hol:slow\n'
        f'execute if score #timer hol matches {CYCLE}.. run function hol:send\n'
    ),
    'data/hol/function/send.mcfunction': (
        'scoreboard players set #timer hol 0\n'
        f'summon minecraft:minecart {LX + 1.5} {Y} {LZ + 0.5} {{Tags:["hol_loader"]}}\n'
        'data modify storage hol:log depart append value 0\n'
        'execute store result storage hol:log depart[-1] int 1 run time query gametime\n'
    ),
    'data/hol/function/slow.mcfunction': (
        'scoreboard players set #trigger hol 0\n'
        + ''.join(f'execute in {OVERWORLD} run forceload add {x} {z} {x + 255} {z + 255}\n' for x, z in BUSY)
        + f'summon minecraft:minecart {SX + 1.5} {Y} {LZ + 0.5} {{Tags:["hol_slow"]}}\n'
        'execute store result score #slowAt hol run time query gametime\n'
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

    _forceload(s, NETHER, LX - 16, LZ - 8, SX + 16, LZ + 8)
    _portal(s, NETHER, LX, LZ)
    _portal(s, NETHER, SX, LZ)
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
    s.until_ticks(lambda: s.score('#trigger', 'hol') == 0, 'The unrelated cart was not sent', 2 * CYCLE)
    s.observe('event-missed-ticks', _missed(s, 3 * CYCLE))
    for x, z in BUSY:
        s.cmd(f'execute in {OVERWORLD} run forceload remove {x} {z} {x + 255} {z + 255}')
    s.cmd('execute as @e[tag=hol_slow] run kill @s')

    depart, arrive = _ints(s, 'depart'), _ints(s, 'arrive')
    delays = [a - d for d, a in zip(depart, arrive)]
    s.note('loader-crossings', depart=depart, arrive=arrive, delays=delays, slow_at=s.score('#slowAt', 'hol'))
    s.check(len(delays) >= 4, f'Too few loader crossings: {delays}')
    s.observe('loader-delay-spread', max(delays) - min(delays))
    s.observe('loader-carts-lost', len(depart) - len(arrive) > 1)

    hold = _diag(s, 'diag-after')
    if s.profile != 'vanilla':
        s.check(hold.get('netherHoldReleases', 0) == 0, f'A next-tick hold was released: {hold}')

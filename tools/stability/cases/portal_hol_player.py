"""portal_hol with a real player riding the slow cart (review of the next-tick hold, 2026-12-18).

The slow transfer carries a client. A transfer with a player holds Main's next tick only once that player
waits for no turn of its own on the server thread; a player with nothing queued at the seal is ready at
once. The slow destination is terrain no island owns yet, as in portal_hol. Everything else is as there:
the loader carts queued behind the slow transfer must lose no tick, so the exit chunk keeps ticking.
"""

import re

from cases import portal_hol as hol
from cases.portal_hol import (BUSY, CLOCK, CYCLE, EX, EZ, LX, LZ, NETHER, OVERWORLD, PROBE, SX, Y,
                              _clock_block, _forceload, _ints, _missed, _portal)

TERRAIN = hol.TERRAIN
CLIENTS = 1
PACK = dict(hol.PACK)
PACK['data/hol/function/slow.mcfunction'] = (
    'scoreboard players set #trigger hol 0\n'
    + ''.join(f'execute in {OVERWORLD} run forceload add {x} {z} {x + 255} {z + 255}\n' for x, z in BUSY)
    + f'summon minecraft:minecart {SX + 1.5} {Y} {LZ + 0.5} {{Tags:["hol_slow"]}}\n'
    'ride @a[tag=hol_traveller,limit=1] mount @e[type=minecraft:minecart,tag=hol_slow,limit=1]\n'
    'execute store result score #slowAt hol run time query gametime\n'
)


def run(s):
    name, = s.names
    s.cmd('scoreboard objectives add hol dummy')
    for score in ('#timer', '#trigger', '#probe'):
        s.cmd(f'scoreboard players set {score} hol 0')
    s.cmd('data modify storage hol:log depart set value []')
    s.cmd('data modify storage hol:log arrive set value []')

    _forceload(s, NETHER, LX - 16, LZ - 8, SX + 16, LZ + 8)
    _portal(s, NETHER, LX, LZ)
    _portal(s, NETHER, SX, LZ)

    # The traveller (connected by the harness) waits on the slow portal's floor, out of the portal,
    # until the slow cart picks it up.
    s.cmd(f'gamemode creative {name}')
    s.cmd(f'tag {name} add hol_traveller')
    s.cmd(f'execute in {NETHER} run tp {name} {SX + 1.5} {Y} {LZ - 2.5}')
    s.until(lambda: s.test(f'in {NETHER} positioned {SX + 1.5} {Y} {LZ - 2.5} if entity @a[name={name},distance=..1]'),
            'The traveller did not reach the Nether', 40)

    _forceload(s, OVERWORLD, EX - 16, EZ - 16, EX + 16, EZ + 16)
    _portal(s, OVERWORLD, EX, EZ)
    _clock_block(s, OVERWORLD, PROBE, 'hol:probe')
    _clock_block(s, NETHER, CLOCK, 'hol:loader')
    s.until_ticks(lambda: len(_ints(s, 'arrive')) >= 1, 'The first loader cart did not arrive', 2 * CYCLE)
    s.cmd(f'execute in {OVERWORLD} run forceload remove {EX - 16} {EZ - 16} {EX + 16} {EZ + 16}')

    s.wait_ticks(CYCLE)
    s.observe('steady-missed-ticks', _missed(s, 2 * CYCLE))

    s.cmd('scoreboard players set #trigger hol 1')
    s.until_ticks(lambda: s.score('#trigger', 'hol') == 0, 'The slow cart was not sent', 2 * CYCLE)
    s.observe('event-missed-ticks', _missed(s, 3 * CYCLE))
    for x, z in BUSY:
        s.cmd(f'execute in {OVERWORLD} run forceload remove {x} {z} {x + 255} {z + 255}')
    s.observe('traveller-crossed', s.test(f'in {OVERWORLD} if entity @a[name={name},distance=0..]'))
    s.cmd('execute as @e[tag=hol_slow] run kill @s')

    depart, arrive = _ints(s, 'depart'), _ints(s, 'arrive')
    delays = [a - d for d, a in zip(depart, arrive)]
    s.note('loader-crossings', depart=depart, arrive=arrive, delays=delays, slow_at=s.score('#slowAt', 'hol'))
    s.check(len(delays) >= 4, f'Too few loader crossings: {delays}')
    s.observe('loader-delay-spread', max(delays) - min(delays))
    s.observe('loader-carts-lost', len(depart) - len(arrive) > 1)

    if s.profile != 'vanilla':
        reply = s.cmd('fabrolia regions debug orderids')
        hold = {k: int(v) for k, v in re.findall(r'\b(nether(?:Hold|Due)\w*)=(\d+)', reply)}
        s.note('nether-hold', **hold)
        s.check(hold.get('netherHoldReleases', 0) == 0, f'A next-tick hold was released: {hold}')

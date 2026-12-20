"""portal_hol with the unrelated portal in a different Nether island (world eater report, 2026-12-18).

The slow portal stands 1024 Nether blocks away from the loader, so its transfer is queued in another
island's FIFO; only shared chunk work can delay the loader. Everything else is as in portal_hol.

A clock in the Nether sends a minecart through a loader portal every CYCLE ticks. Each arrival places
vanilla's PORTAL ticket (300 ticks) on the Overworld exit chunk, and nothing else keeps that chunk
loaded, so it ticks only while the loader keeps its margin. A repeating command block there counts the
ticks it runs and records every loader arrival.

The event: an unrelated minecart enters a second portal whose Overworld
destination is ungenerated, while far force-loaded areas keep the generator busy, so that destination
loads slowly. Vanilla resolves a portal inside the entity's tick: the slow load stalls the server, but no
game tick passes, so the next loader cart still crosses on time and the exit chunk never stops ticking.

Observed (compared with vanilla): missed exit-chunk ticks before and around the event, and the spread
of the loader carts' crossing delays in game ticks. Steady offsets cancel in the spread.
"""

import re

TERRAIN = 'normal'
OVERWORLD = 'minecraft:overworld'
NETHER = 'minecraft:the_nether'
Y = 160                      # above the Nether roof and in the Overworld sky
LX, LZ = 128, 8              # loader portal (Nether)
SX = LX + 1024               # unrelated portal in its own force-loaded Nether island
EX, EZ = LX * 8, LZ * 8      # loader exit (Overworld), chunk (64, 4)
CYCLE = 290                  # PORTAL ticket lasts 300 ticks: 10 ticks of margin
TRIGGER_AT = CYCLE - 2       # the unrelated cart enters its portal two ticks before a loader cart
CLOCK = (LX + 12, Y - 3, LZ + 4)
PROBE = (EX + 6, Y - 3, EZ + 6)
# Far ungenerated Overworld area, 16 x 16 chunks (the forceload limit per command). Vanilla stalls
# while it generates; one area keeps that stall well below the harness's 25 s stopped-clock limit.
BUSY = ((40000, 0),)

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


def _portal(s, dimension, x, z):
    for command in (
        f'fill {x - 2} {Y - 1} {z - 3} {x + 5} {Y - 1} {z + 3} minecraft:stone',
        f'fill {x - 1} {Y - 1} {z} {x + 4} {Y + 3} {z} minecraft:obsidian',
        f'fill {x} {Y} {z} {x + 3} {Y + 2} {z} minecraft:air',
        f'setblock {x} {Y} {z} minecraft:fire',
    ):
        s.cmd(f'execute in {dimension} run {command}')
    s.check(s.test(f'in {dimension} if block {x} {Y} {z} minecraft:nether_portal[axis=x] '
                   f'if block {x + 3} {Y + 2} {z} minecraft:nether_portal[axis=x]'),
            f'{dimension} portal at {x} {z} did not ignite')


def _forceload(s, dimension, x1, z1, x2, z2):
    s.cmd(f'execute in {dimension} run forceload add {x1} {z1} {x2} {z2}')
    for cx in range(x1 // 16, x2 // 16 + 1):
        for cz in range(z1 // 16, z2 // 16 + 1):
            s._until_io(lambda: s.test(f'in {dimension} if loaded {cx * 16} {Y} {cz * 16}'),
                        f'{dimension} chunk {cx} {cz} did not load', 120)


def _clock_block(s, dimension, pos, function):
    x, y, z = pos
    s.cmd(f'execute in {dimension} run setblock {x} {y} {z} minecraft:repeating_command_block'
          f'{{auto:1b,TrackOutput:0b,Command:"function {function}"}}')


def _ints(s, path):
    return [int(v) for v in re.findall(r'-?\d+', s.data('storage hol:log', path))]


def _missed(s, ticks):
    """Exit-chunk ticks missed over the next `ticks` game ticks (two ticks of read skew allowed)."""
    t0, p0 = s.ticks(), s.score('#probe', 'hol')
    s.wait_ticks(ticks)
    t1, p1 = s.ticks(), s.score('#probe', 'hol')
    missed = (t1 - t0) - (p1 - p0)
    s.note('probe-window', ticks=t1 - t0, probe=p1 - p0, missed=missed)
    return max(0, missed - 2)


def run(s):
    s.cmd('scoreboard objectives add hol dummy')
    for name in ('#timer', '#trigger', '#probe'):
        s.cmd(f'scoreboard players set {name} hol 0')
    s.cmd('data modify storage hol:log depart set value []')
    s.cmd('data modify storage hol:log arrive set value []')

    # Two force-loaded Nether areas, at least three unloaded regions apart: two islands.
    _forceload(s, NETHER, LX - 16, LZ - 8, LX + 32, LZ + 8)
    _forceload(s, NETHER, SX - 16, LZ - 8, SX + 16, LZ + 8)
    _portal(s, NETHER, LX, LZ)
    _portal(s, NETHER, SX, LZ)

    # Build the exit portal and the probe while a forceload holds the chunk; the loader takes over.
    _forceload(s, OVERWORLD, EX - 16, EZ - 16, EX + 16, EZ + 16)
    _portal(s, OVERWORLD, EX, EZ)
    _clock_block(s, OVERWORLD, PROBE, 'hol:probe')
    _clock_block(s, NETHER, CLOCK, 'hol:loader')
    s.until_ticks(lambda: len(_ints(s, 'arrive')) >= 1, 'The first loader cart did not arrive', 2 * CYCLE)
    s.cmd(f'execute in {OVERWORLD} run forceload remove {EX - 16} {EZ - 16} {EX + 16} {EZ + 16}')

    # Steady state: only the loader's PORTAL tickets keep the exit chunk ticking.
    s.wait_ticks(CYCLE)
    s.observe('steady-missed-ticks', _missed(s, 2 * CYCLE))

    # The event fires inside the loader function, two ticks before its next cart.
    s.cmd('scoreboard players set #trigger hol 1')
    s.until_ticks(lambda: s.score('#trigger', 'hol') == 0, 'The unrelated cart was not sent', 2 * CYCLE)
    s.observe('event-missed-ticks', _missed(s, 3 * CYCLE))
    for x, z in BUSY:
        s.cmd(f'execute in {OVERWORLD} run forceload remove {x} {z} {x + 255} {z + 255}')
    s.cmd('execute as @e[tag=hol_slow] run kill @s')

    depart, arrive = _ints(s, 'depart'), _ints(s, 'arrive')
    pairs = list(zip(depart, arrive))
    delays = [a - d for d, a in pairs]
    s.note('loader-crossings', depart=depart, arrive=arrive, delays=delays, slow_at=s.score('#slowAt', 'hol'))
    s.check(len(delays) >= 4, f'Too few loader crossings: {delays}')
    s.observe('loader-delay-spread', max(delays) - min(delays))
    s.observe('loader-carts-lost', len(depart) - len(arrive) > 1)

    if s.profile != 'vanilla':
        # Main's next-tick hold for queued Nether transfers: a release means a hold gave up and the
        # queued transfers continued across ticks.
        reply = s.cmd('fabrolia regions debug orderids')
        hold = {k: int(v) for k, v in re.findall(r'\b(nether(?:Hold|Due)\w*)=(\d+)', reply)}
        s.note('nether-hold', **hold)
        s.check(hold.get('netherHoldReleases', 0) == 0, f'A next-tick hold was released: {hold}')

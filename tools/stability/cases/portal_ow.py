"""Minecarts crossing from the Overworld into the Nether: the tick a cart first ticks in the Nether.

Vanilla ticks the Overworld before the Nether and teleports inside the entity's tick. A cart that
crosses in the Overworld's tick S is in the Nether before the Nether runs S, so a command block there
sees it in S. The reverse direction is covered by portal_hol; this case measures the other one.

A clock in the Overworld summons a cart in a portal every CYCLE ticks and records the tick; a
repeating command block at the Nether exit records the first tick it sees the cart.

Observed (compared with vanilla): the set of crossing delays in game ticks.

A canary (run.py CANARIES): with Fabrolia the cart first ticks in the Nether one tick later (2 ticks
against vanilla's 1), the documented forward-direction deviation. Run it explicitly; it must not become
a passing assertion.
"""

import re

OVERWORLD = 'minecraft:overworld'
NETHER = 'minecraft:the_nether'
Y = 160                      # in the Overworld sky and above the Nether roof
OX, OZ = 1024, 64            # Overworld portal, chunk (64, 4)
NX, NZ = OX // 8, OZ // 8    # its Nether exit, chunk (8, 0)
CYCLE = 40
CROSSINGS = 12
CLOCK = (OX + 12, Y - 3, OZ + 4)
PROBE = (NX + 6, Y - 3, NZ + 6)

PACK = {
    'data/pow/function/clock.mcfunction': (
        'scoreboard players add #timer pow 1\n'
        f'execute if score #timer pow matches {CYCLE}.. run function pow:send\n'
    ),
    'data/pow/function/send.mcfunction': (
        'scoreboard players set #timer pow 0\n'
        f'summon minecraft:minecart {OX + 1.5} {Y} {OZ + 0.5} {{Tags:["pow_cart"]}}\n'
        'data modify storage pow:log depart append value 0\n'
        'execute store result storage pow:log depart[-1] int 1 run time query gametime\n'
    ),
    'data/pow/function/probe.mcfunction': (
        'execute as @e[type=minecraft:minecart,tag=pow_cart,distance=..12] run function pow:arrive\n'
        'kill @e[type=minecraft:item,distance=..12]\n'
    ),
    'data/pow/function/arrive.mcfunction': (
        'data modify storage pow:log arrive append value 0\n'
        'execute store result storage pow:log arrive[-1] int 1 run time query gametime\n'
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
    return [int(v) for v in re.findall(r'-?\d+', s.data('storage pow:log', path))]


def run(s):
    s.cmd('scoreboard objectives add pow dummy')
    s.cmd('scoreboard players set #timer pow 0')
    s.cmd('data modify storage pow:log depart set value []')
    s.cmd('data modify storage pow:log arrive set value []')

    # Both ends stay force-loaded: the probe ticks every tick, whatever the carts' tickets do.
    _forceload(s, OVERWORLD, OX - 16, OZ - 16, OX + 16, OZ + 16)
    _forceload(s, NETHER, NX - 16, NZ - 16, NX + 16, NZ + 16)
    _portal(s, OVERWORLD, OX, OZ)
    _portal(s, NETHER, NX, NZ)
    _clock_block(s, NETHER, PROBE, 'pow:probe')
    _clock_block(s, OVERWORLD, CLOCK, 'pow:clock')
    s.until_ticks(lambda: len(_ints(s, 'arrive')) >= CROSSINGS,
                  f'Fewer than {CROSSINGS} carts reached the Nether', (CROSSINGS + 3) * CYCLE)
    s.cmd(f'execute in {OVERWORLD} run setblock {CLOCK[0]} {CLOCK[1]} {CLOCK[2]} minecraft:air')

    depart, arrive = _ints(s, 'depart'), _ints(s, 'arrive')
    delays = [a - d for d, a in zip(depart, arrive)][:CROSSINGS]
    s.note('ow-crossings', depart=depart, arrive=arrive, delays=delays)
    s.check(len(delays) == CROSSINGS, f'Too few Overworld to Nether crossings: {delays}')
    s.observe('ow-crossing-delays', sorted(set(delays)))

    if s.profile != 'vanilla':
        reply = s.cmd('fabrolia regions debug orderids')
        hold = {k: int(v) for k, v in re.findall(r'\b(nether(?:Hold|Due)\w*)=(\d+)', reply)}
        s.note('nether-hold', **hold)

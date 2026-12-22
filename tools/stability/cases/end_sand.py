"""Sand sent through an End portal faster than it lands must not pile up behind the platform.

Every arrival rebuilds the End platform. Fabrolia once held each falling block until the previous one
had landed, so a stream with a shorter period than its flight queued up and kept arriving long after
the source had stopped. In vanilla the flights simply overlap.

A clock in the Overworld summons BLOCKS falling sand blocks, one every PERIOD ticks, inside a lone
portal block in the sky. The sand starts with an upward push, which the portal preserves: it is in the
End for about 19 ticks, so flights overlap and a clock there sees each block well before it lands.
A plain drop lands in 6 ticks, on the same tick as a later arrival, and could be missed.

The End clock records the first sight of each block, and counts its own ticks from the last summon.
At DEADLINE it stops recording and counts the sand still in the air. One landing per arrival would
need about 680 ticks for the stream, against the 208 allowed here.
"""

import re

from cases._entity_clock import clock_command, force_active

END = 'minecraft:the_end'
SAND = 'type=minecraft:falling_block,tag=end_sand'
BLOCKS = 36
PERIOD = 3
DEADLINE = 100               # End ticks after the last summon; vanilla needs about 20

X, Y, Z = 1032, 160, 72      # source portal, the middle of chunk (64, 4)
SOURCE = (X + 4, Y, Z + 4)
PROBE = (106, 50, 6)         # beside the 5x5 platform at 100 48 0, in the arrivals' chunk

PACK = {
    'data/end_sand/function/source.mcfunction': (
        'scoreboard players add #timer end_sand 1\n'
        f'execute if score #timer end_sand matches {PERIOD}.. if score #sent end_sand matches ..{BLOCKS - 1} '
        'run function end_sand:send\n'
    ),
    'data/end_sand/function/send.mcfunction': (
        'scoreboard players set #timer end_sand 0\n'
        + ''.join(
            f'execute if score #sent end_sand matches {i} run summon minecraft:falling_block {X}.5 {Y} {Z}.5 '
            f'{{BlockState:{{Name:"minecraft:sand"}},Time:1,Motion:[0.0d,0.4d,0.0d],Tags:["end_sand","end_sand_{i}"]}}\n'
            for i in range(BLOCKS))
        + 'scoreboard players add #sent end_sand 1\n'
    ),
    'data/end_sand/function/probe.mcfunction': (
        'scoreboard players add #clock end_sand 1\n'
        f'execute if score #sent end_sand matches {BLOCKS}.. run scoreboard players add #after end_sand 1\n'
        f'execute if score #after end_sand matches ..{DEADLINE} '
        f'as @e[{SAND},tag=!end_sand_seen,distance=..24] run function end_sand:arrive\n'
        f'execute if score #after end_sand matches {DEADLINE} '
        f'store result score #left end_sand if entity @e[{SAND},distance=0..]\n'
    ),
    'data/end_sand/function/arrive.mcfunction': (
        'data modify storage end_sand:log blocks append from entity @s Tags\n'
        'data modify storage end_sand:log ticks append value 0\n'
        'execute store result storage end_sand:log ticks[-1] int 1 run scoreboard players get #clock end_sand\n'
        'tag @s add end_sand_seen\n'
    ),
}


def _clock_block(pos, function):
    x, y, z = pos
    return (f'setblock {x} {y} {z} minecraft:repeating_command_block'
            f'{{auto:1b,TrackOutput:0b,Command:"function {function}"}}')


def _prepare_end(s):
    s.cmd(f'execute in {END} run forceload add 96 -16 111 15')
    s.until(lambda: s.test(f'in {END} if loaded 100 50 -1 if loaded 100 50 0'), 'End platform did not load')
    # Real End terrain: leave the arrivals open sky above the part each one clears.
    s.cmd(f'execute in {END} run fill 98 49 -2 102 60 2 minecraft:air')
    s.cmd(f'execute in {END} run {_clock_block(PROBE, "end_sand:probe")}')
    s.until(lambda: s.score('#clock', 'end_sand') > 0, 'End clock did not start')

    # A loaded chunk is not yet a ticking one; sand must not arrive frozen.
    s.cmd(f'execute in {END} run {clock_command(100, 0)}')
    s.until(lambda: s.test(f'in {END} if entity @e[type=item,tag=activation,nbt=!{{Age:10s}},distance=0..]'),
            'Entities did not start ticking at the End platform')
    s.cmd(f'execute in {END} run kill @e[type=item,tag=activation,distance=0..]')


def run(s):
    s.cmd('scoreboard objectives add end_sand dummy')
    for name, value in (('#timer', 0), ('#sent', 0), ('#clock', 0), ('#after', 0), ('#left', -1)):
        s.cmd(f'scoreboard players set {name} end_sand {value}')
    for log in ('blocks', 'ticks'):
        s.cmd(f'data modify storage end_sand:log {log} set value []')

    _prepare_end(s)
    force_active(s, X - 8, Z - 8, X + 7, Z + 7)
    s.cmd(f'setblock {X} {Y} {Z} minecraft:end_portal')
    s.cmd(_clock_block(SOURCE, 'end_sand:source'))

    # The verdict is taken by the End clock. This budget only bounds a clock that stopped.
    s.until_ticks(lambda: s.score('#after', 'end_sand') > DEADLINE, 'End clock did not reach its deadline', 1200)

    blocks = [int(i) for i in re.findall(r'end_sand_(\d+)', s.data('storage end_sand:log', 'blocks'))]
    ticks = [int(t) for t in re.findall(r'-?\d+', s.data('storage end_sand:log', 'ticks'))]
    s.note('end-sand', blocks=blocks, ticks=ticks)
    # Sorted ids: a lost, late or repeated block changes the list; order within a tick does not.
    s.observe('arrived', sorted(blocks), list(range(BLOCKS)))
    s.observe('airborne-in-end', s.score('#left', 'end_sand'), 0)
    s.observe('left-at-source', s.count(f'{SAND},distance=0..'), 0)
    # The first landing after the last rebuild stays, whatever the earlier ones dropped.
    s.observe('sand-on-platform', s.test(f'in {END} if block 100 49 0 minecraft:sand'), True)

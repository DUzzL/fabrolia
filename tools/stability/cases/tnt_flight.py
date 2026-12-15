"""Launch all three Yisibite 6gt machines by hand and track the actual carts on both legs.

Source: https://www.bilibili.com/video/BV1Ew411j71G/ (Yisibite, 6gt三向机.zip).
The fixture contains only local block states and cart positions from the three
.litematic files, with their original names and SHA-256. The Discord labels
1x/2x/4x correspond to the author's 1.7/3.3/6.7 versions respectively.
"""

import json
from math import ceil
from pathlib import Path


CLIENTS = 3
FIRST_X, Y, Z = 116 + 4096, 106, 108
OBJ = 'tnt_flight'
DURATION = 520
# Bound the untagged-entity checks to the flight grounds, not the shared world.
SITE = f'x={FIRST_X + 128},y={Y},z={Z},distance=..512'
# Keeps the fractional fixture Z cutoffs exact within the scoreboard range.
Z_SCALE = 1 << 22
# Separate the two stations without changing any mechanism. All three original
# structures have an air gap at z=7..8. The carts now have to cross z=128.
GAP = 12


def _position(x0, x, y, z):
    return x0 + x, Y + y, Z + z + (GAP if z > 8 else 0)


def _building_plans():
    setups = {}
    plans = []
    for index, layout in enumerate(json.loads(Path(__file__).with_name('yisibite_6gt.json').read_text())):
        x0 = FIRST_X + index * 128
        lane = f'flight{1 << index}'
        commands = [f'scoreboard players set #{lane} {OBJ} 0']
        gates = []
        checks = []
        # One function tick; no neighbor updates or early TNT priming while pasting.
        for state, offsets in layout['blocks'].items():
            for offset in offsets:
                pos = _position(x0, *offset)
                if 'fence_gate' in state:
                    gates.append(pos)
                block = f'{pos[0]} {pos[1]} {pos[2]} minecraft:{state}'
                commands.append(f'setblock {block} strict')
                checks.append(f'execute if block {block} run scoreboard players add #{lane} {OBJ} 1')
        commands.extend(checks)
        carts = {}
        for n, offset in enumerate(layout['carts']):
            tag = f'{lane}_{n}'
            x, y, z = _position(x0, *offset)
            carts[tag] = z
            commands.append(f'summon minecart {x} {y} {z} {{Tags:["{lane}","{tag}"]}}')
        gate, = gates
        setups[lane] = commands
        plans.append((lane, x0, gate, carts, len(checks), len(layout['blocks']['tnt'])))
    return setups, plans


def _cart_sample(tag, origin):
    z = f'#{tag}_z'
    out, back, fault = (f'#{tag}_{key}' for key in ('out', 'back', 'fault'))
    north = (Z + 6) * Z_SCALE - 1
    home = ceil((origin - 1) * Z_SCALE)
    return [
        # These distance endpoints are exactly Y + 1 and Y + 4 at Pos[0], Pos[2].
        f'execute at @s positioned ~ {Y+2.5} ~ if entity @s[distance=1.5..] '
        f'run scoreboard players operation {fault} {OBJ} = #tick {OBJ}',
        f'execute store result score {z} {OBJ} run data get entity @s Pos[2] {Z_SCALE}',
        # Reach the north turnaround station, not just the region edge.
        f'execute if score {out} {OBJ} matches 0 if score {z} {OBJ} matches ..{north} '
        f'run scoreboard players operation {out} {OBJ} = #tick {OBJ}',
        f'execute if score {out} {OBJ} matches 1.. if score {back} {OBJ} matches 0 '
        f'if score {z} {OBJ} matches {home}.. run scoreboard players operation {back} {OBJ} = #tick {OBJ}',
    ]


def _sampling_functions(plans):
    functions = {}
    counters = ['#done', '#deadline']
    gates, returned, sample = [], [], []
    for lane, x, (gx, gy, gz), carts, *_ in plans:
        gate, drops, peak = (f'#{lane}_{key}' for key in ('gate', 'drops', 'peak'))
        counters.extend((gate, drops, peak))
        gates.append(f'if score {gate} {OBJ} matches 1..')
        sample += [
            f'execute if score {gate} {OBJ} matches 0 if block {gx} {gy} {gz} birch_fence_gate[open=true] '
            f'run scoreboard players operation {gate} {OBJ} = #tick {OBJ}',
            # Count simultaneous live drops below the machine on the far side.
            f'execute store result score {drops} {OBJ} if entity '
            f'@e[type=tnt,x={x-12},y=70,z=96,dx=51,dy=30,dz=30]',
            f'scoreboard players operation {peak} {OBJ} > {drops} {OBJ}',
        ]
        for tag, origin in carts.items():
            fault, back = f'#{tag}_fault', f'#{tag}_back'
            counters.extend((f'#{tag}_out', back, fault))
            returned.append(f'if score {back} {OBJ} matches 1..')
            cart = f'@e[type=minecart,tag={tag},limit=1]'
            sample += [
                f'execute unless entity {cart} run scoreboard players operation {fault} {OBJ} = #tick {OBJ}',
                f'execute as {cart} run function tnt_flight:sample_{tag}',
            ]
            functions[f'sample_{tag}'] = _cart_sample(tag, origin)
    functions.update({
        'arm': [
            *(f'scoreboard players set {holder} {OBJ} 0' for holder in counters),
            'schedule function tnt_flight:probe 1t replace',
        ],
        'probe': [
            f'execute store result score #tick {OBJ} run time query gametime',
            f'execute if score #deadline {OBJ} matches 1.. if score #tick {OBJ} >= #deadline {OBJ} '
            f'run scoreboard players set #done {OBJ} 1',
            f'execute if score #done {OBJ} matches 0 run function tnt_flight:sample',
            f'execute if score #done {OBJ} matches 0 run schedule function tnt_flight:probe 1t replace',
        ],
        'sample': [
            *sample,
            f'execute if score #deadline {OBJ} matches 0 {" ".join(gates)} run function tnt_flight:deadline',
            f'execute {" ".join(returned)} run scoreboard players set #done {OBJ} 1',
        ],
        'deadline': [
            f'scoreboard players operation #deadline {OBJ} = #tick {OBJ}',
            f'scoreboard players add #deadline {OBJ} {DURATION}',
        ],
    })
    return functions


def _pack():
    setups, plans = _building_plans()
    functions = {**setups, **_sampling_functions(plans)}
    return {f'data/tnt_flight/function/{name}.mcfunction': '\n'.join(lines) + '\n'
            for name, lines in functions.items()}, plans


PACK, PLANS = _pack()


def _intact(s, x):
    # Identical glass sheet below the obsidian floor, outside the blast area.
    return s.test(f'if blocks {x-12} 70 96 {x+39} 70 159 {x-12} 60 96 all')


def prepare(s):
    s.cmd(f'scoreboard objectives add {OBJ} dummy')
    for player, (lane, x, gate, origins, size, _) in zip(s.names, PLANS, strict=True):
        s.force(x - 12, 96, x + 39, 159)
        for y, block in ((60, 'glass'), (69, 'obsidian'), (70, 'glass')):
            s.fill(block, x - 12, y, 96, x + 39, y, 159)
        s.observe(lane + '-untouched-ground', _intact(s, x), True)
        s.cmd(f'function tnt_flight:{lane}')
        s.observe(lane + '-blocks', s.score('#' + lane, OBJ), size)
        s.observe(lane + '-rail-carts', s.count(f'type=minecart,tag={lane}'), len(origins))
        gx, gy, gz = gate
        s.cmd(f'setblock {gx-1} {gy+2} {gz} white_glazed_terracotta')
        s.move(player, gx - 1, gz, gy + 3)
    s.wait_ticks(10)


def start(s):
    s.observe('quiet-before-gate', s.count(f'type=tnt,{SITE}'), 0)
    # Arm before the real player packets: neither gate nor cart sightings depend on RCON polling.
    s.cmd('function tnt_flight:arm')
    for player, (_, _, (x, y, z), _, _, _) in zip(s.names, PLANS, strict=True):
        s.packet(player, 'use_on', x=x, y=y, z=z, face=1)
    for lane, *_ in PLANS:
        s.until_ticks(lambda: s.test(f'if score #{lane}_gate {OBJ} matches 1..'), f'{lane}: gate not opened', 60)


def finish(s):
    s.until_ticks(lambda: s.test(f'if score #done {OBJ} matches 1'), 'Flight sampling to finish', DURATION + 1)
    gates, outbound, returned, peak, faults = {}, {}, {}, {}, {}
    for lane, _, _, origins, *_ in PLANS:
        gates[lane] = s.score(f'#{lane}_gate', OBJ)
        peak[lane] = s.score(f'#{lane}_peak', OBJ)
        for tag in origins:
            outbound[tag] = s.score(f'#{tag}_out', OBJ)
            returned[tag] = s.score(f'#{tag}_back', OBJ)
            fault = s.score(f'#{tag}_fault', OBJ)
            if fault:
                faults[tag] = fault
    s.note('flight', gates=gates, outbound=outbound, returned=returned, peak=peak, faults=faults)
    s.check(not faults, f'Carts missing or off the flight path at game ticks {faults}')

    for lane, x, _, origins, _, stock in PLANS:
        tags = sorted(origins)
        s.observe(lane + '-outbound', [tag for tag in tags if outbound[tag]], tags)
        s.observe(lane + '-returned', [tag for tag in tags if returned[tag]], tags)
        s.observe(lane + '-intact-carts', s.count(f'type=minecart,tag={lane}'), len(origins))
        # More than the entire starting stock rules out just igniting the rig.
        s.observe(lane + '-more-drops-than-source-blocks', peak[lane] > stock, True)
        s.observe(lane + '-blasted-glass', _intact(s, x), False)
    s.observe('no-lost-or-extra-carts', s.count(f'type=minecart,{SITE}'), len(returned))
    return max(gates.values()), min(returned.values())

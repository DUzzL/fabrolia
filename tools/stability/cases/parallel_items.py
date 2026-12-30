"""Move dense item batches over a cell border, with and without a minecart forcing serial order."""

import re

from cases.entities import _stack

CLIENTS = 2
SIZE = 32


def _launch():
    # Distinct components forbid merging, even on overlap. Both groups are
    # summoned by a single command, not by separate RCON calls across many ticks.
    for i in range(SIZE * 2):
        east = i < SIZE
        direction = 'east' if east else 'west'
        x = 125.5 if east else 130.5
        speed = 0.35 if east else -0.35
        yield (f'summon minecraft:item {x} 76.0 {36 + i % SIZE / SIZE} '
               f'{{Tags:["batch","{direction}","serial{i}"],NoGravity:1b,Age:100s,PickupDelay:5000s,'
               f'Motion:[{speed}d,0d,0d],Item:{_stack(i + 1, i, "paper")}}}')


PACK = {'data/batch/function/launch.mcfunction': '\n'.join(_launch()) + '\n'}


def run(s):
    for name, x in zip(s.names, (120, 136)):
        s.move(name, x, 32, -63)
    s.until(lambda: s.test('if loaded 96 76 36 if loaded 160 76 36'), 'Missing active cells')
    if s.profile != 'vanilla':
        s.cmd('fabrolia regions islandentities parallel')
        status = s.cmd('fabrolia status')
        s.check('Island entity calculations: on' in status, f'Parallel entity phase not enabled: {status}')
        def same_island():
            clocks = s.clocks()
            return all(p in clocks for p in s.names) and len({clocks[p][0] for p in s.names}) == 1
        s.until(same_island, 'Batch players did not share an island')
    for trial in range(3 * s.rounds):
        # On pre3 a minecart in this island selects the serial fallback for the
        # next unit. The next batch after its removal exercises re-entry.
        serial = trial % 3 == 1
        if serial:
            s.cmd('summon minecart 120 75 44 {NoGravity:1b,Tags:["sentinel"]}')
        s.wait_ticks(3)
        s.check(s.count('type=minecart') == int(serial), 'Wrong fallback precondition')
        s.cmd('function batch:launch')
        s.check(s.count('type=item,tag=batch') == SIZE * 2, 'Wrong initial batch occupancy')
        s.wait_ticks(14)
        east = s.count('type=item,tag=east,x=128,y=75,z=35,dx=30,dy=2,dz=3')
        west = s.count('type=item,tag=west,x=97,y=75,z=35,dx=30,dy=2,dz=3')
        s.observe(f'batch-{trial}-ownership', [east, west, s.count('type=item')], [SIZE, SIZE, SIZE * 2])
        for i in range(SIZE * 2):
            actor = f'@e[type=item,tag=serial{i},limit=1]'
            # Read both counters from one snapshot. Neither a data race nor a
            # dropped owner should leave a partial timer update or a wrong stack.
            data = s.cmd(f'data get entity {actor}')
            age = re.search(r'\bAge: (\d+)s', data)
            delay = re.search(r'\bPickupDelay: (\d+)s', data)
            s.check(age and delay and int(age[1]) > 100 and int(age[1]) + int(delay[1]) == 5100,
                    f'Broken item timers for {i}: {data}')
            s.check(s.test(f'if data entity {actor} Item.components."minecraft:custom_data"{{stability_variant:{i}}} '
                           f'if items entity {actor} contents minecraft:paper[count~{i+1}]'),
                    f'Lost or changed stack {i}')
        s.cmd('kill @e[type=item,tag=batch]')
        if serial:
            s.cmd('kill @e[type=minecart,tag=sentinel]')
        s.until(lambda: s.count('tag=batch') == 0 and s.count('tag=sentinel') == 0, 'Stale entities in index')

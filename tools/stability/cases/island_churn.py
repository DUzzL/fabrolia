"""Players fly and teleport between three working bases so that islands merge, split, load and unload.

Every base runs an observer clock that drives a sticky piston which spits and takes back a redstone
block, streams sand through a slab into hoppers, moves a fixed stock down a hopper line and keeps two
leashed cows. Each clock stops itself after the same number of pulses, so every counter at the end is
vanilla's number whatever the timing was. This checks output totals, not the timing of each piston edge.
"""

import re

from load import Islands, expect, finish_load, schedule

CLIENTS = 8
BASES = (0, 384, 768)
Y = -63
# Command blocks couple the three machines. Keep separate player islands north and south;
# at view distance six the midpoint bridges their chunks to the machines.
ANCHORS = ((8, 712), (712, -696))
BRIDGES = ((8, 360), (712, -344))


class Base:
    """One set of machines around (x, z); `pulses` is how long its clock runs."""

    def __init__(self, s, b, x, z, pulses, stock):
        self.s, self.b, self.x, self.z, self.pulses, self.stock = s, b, x, z, pulses, stock
        for holder in ('pulses', 'arrivals', 'sand', 'last', 'repeat'):
            s.cmd(f'scoreboard players set #{holder}{b} m 0')
        self.build()

    def put(self, dx, dy, dz, block):
        reply = self.s.cmd(f'setblock {self.x + dx} {Y + dy} {self.z + dz} minecraft:{block}')
        self.s.check(reply.startswith('Changed the block'), reply)

    def command(self, step, kind, text):
        auto = '' if kind == 'command_block' else ',auto:1b'
        self.put(2, 0, -step, f'{kind}[facing=north]{{Command:"{text}"{auto}}}')

    def build(self):
        s, b, x, z = self.s, self.b, self.x, self.z
        s.force(x - 8, z - 8, x + 23, z + 15)
        # Power the piston and the counter from the same observer. The other observer
        # can see an extra edge when the clock is dismantled, even in vanilla.
        self.put(2, 0, 0, 'stone')
        self.put(3, 0, 0, 'sticky_piston[facing=south]')
        self.put(3, 0, 1, 'redstone_block')
        self.put(4, 0, 2, f'command_block{{Command:"scoreboard players add #arrivals{b} m 1"}}')
        self.command(4, 'chain_command_block', f'execute if score #pulses{b} m matches {self.pulses}.. run '
                                               f'setblock {x} {Y} {z} minecraft:air')
        self.command(3, 'chain_command_block', f'scoreboard players operation #sand{b} m += #last{b} m')
        self.command(2, 'chain_command_block', f'execute store success score #last{b} m '
                                               f'if score #pulses{b} m matches ..1700 run '
                                               f'setblock {x + 12} {Y + 5} {z} minecraft:sand')
        self.command(1, 'command_block', f'scoreboard players add #pulses{b} m 1')
        # Sand breaks on the slab; the hopper under it takes the item. Glass keeps it from bouncing away.
        for dx, dz in ((11, 0), (13, 0), (12, -1), (12, 1)):
            s.fill('glass', x + dx, Y + 1, z + dz, x + dx, Y + 5, z + dz)
        self.put(13, 0, 0, 'barrel')
        self.put(12, 0, 0, 'hopper[facing=east]')
        self.put(12, 1, 0, 'smooth_stone_slab')
        # A stock that goes down a line of hoppers once.
        self.put(16, 0, 6, 'barrel')
        self.put(16, 0, 5, 'hopper[facing=south]')
        self.put(16, 1, 5, 'hopper[facing=down]')
        self.put(16, 2, 5, 'hopper[facing=down]')
        self.put(16, 3, 5, 'barrel')
        for slot in range((self.stock + 63) // 64):
            s.cmd(f'item replace block {x + 16} {Y + 3} {z + 5} container.{slot} with minecraft:iron_nugget '
                  f'{min(64, self.stock - 64 * slot)}')
        for cow in range(2):
            post = 6 + 3 * cow
            self.put(post, 0, 10, 'oak_fence')
            s.cmd(f'summon minecraft:cow {x + post + 1.5} {Y} {z + 10.5} {{Tags:["cow{b}","cow{b}_{cow}"],'
                  f'PersistenceRequired:1b,Silent:1b,leash:[I;{x + post},{Y},{z + 10}]}}')
        self.put(20, 0, 0, f'repeating_command_block[facing=up]{{Command:"scoreboard players add #repeat{b} m 1",'
                           f'auto:1b}}')
        # The second observer's placement starts the clock.
        self.put(0, 0, 0, 'observer[facing=east]')
        self.put(1, 0, 0, 'observer[facing=west]')

    def moving(self):
        """The counters that must go on until the clock is done."""
        return [f'pulses{self.b}', f'repeat{self.b}']

    def stalled(self, before, after):
        return [h for h in self.moving() if after[h] <= before[h]
                and not (h.startswith('pulses') and after[h] == self.pulses)]

    def finish(self):
        """Run the machines out and compare what they moved; every number follows from `pulses` alone."""
        s, b, x, z = self.s, self.b, self.x, self.z
        expect(s, [f'if score #pulses{b} m matches {self.pulses}'], f'base {b}: the clock reached its end',
               self.pulses // 4 + 30)
        s.until(lambda: _stored(s, x + 16, Y, z + 6) == self.stock, f'base {b}: the hopper line ran empty',
                self.stock * 8 // 20 + 30)
        s.wait_ticks(60)  # the last sand lands and the piston comes to rest
        counts = scores(s, [f'pulses{b}', f'arrivals{b}', f'sand{b}'])
        counts.update(line=_stored(s, x + 16, Y, z + 6), cows=s.count(f'type=minecraft:cow,tag=cow{b}'),
                      leashed=sum(s.test(f'if data entity @e[tag=cow{b}_{cow},limit=1] leash') for cow in range(2)))
        s.observe(f'base-{b}', counts)
        s.observe(f'base-{b}-sand-kept', _stored(s, x + 13, Y, z) + _stored(s, x + 12, Y, z), counts[f'sand{b}'])
        s.check(counts[f'sand{b}'] == min(1700, self.pulses) and counts[f'arrivals{b}'] > 0,
                f'base {b}: {counts}')
        s.check(counts['line'] == self.stock and counts['cows'] == 2 and counts['leashed'] == 2, f'base {b}: {counts}')
        s.observe(f'base-{b}-line-left', sum(_stored(s, x + 16, Y + y, z + 5) for y in range(4)), 0)


def machines(s, positions, pulses):
    """Bases at the given places whose clocks stop after `pulses`."""
    s.cmd('scoreboard objectives add m dummy')
    return [Base(s, b, x, z, pulses, min(1700, pulses // 2)) for b, (x, z) in enumerate(positions)]


def _stored(s, x, y, z):
    """The items in the container at a position."""
    if not s.test(f'if data block {x} {y} {z} Items[0]'):
        return 0
    return sum(map(int, re.findall(r'count: (\d+)', s.data(f'block {x} {y} {z}', 'Items'))))


def scores(s, holders):
    return {holder: s.score(f'#{holder}', 'm') for holder in holders}


def run(s):
    # One pulse every four ticks; the machines finish a little after the flights do.
    rng, cycles = schedule(s, 6, minimum=9)
    pulses = 40 * len(cycles)
    s.cmd('gamemode creative @a')
    bases = machines(s, [(x, 0) for x in BASES], pulses)

    islands = Islands()
    islands.sample(s)
    baseline = islands.counts()
    done = dict.fromkeys(('cycles', 'teleports', 'flights', 'apart', 'joined', 'gone'), 0)
    for turn in cycles:
        # The last move after every bridge sends its players back to the machines.
        pattern = 'gone' if turn % 7 == 6 else 'joined' if turn % 3 == 1 else 'apart'
        walks, teleports, expected = [], [], []
        for i, name in enumerate(s.names):
            far = pattern == 'gone' or i >= 4 and rng.random() < .2
            if not far and i < 2:
                x, z = ANCHORS[i]
            elif pattern == 'joined' and 2 <= i < 4:
                x, z = BRIDGES[i - 2]
            else:
                x = rng.choice(BASES) + rng.randrange(-20, 21)
                z = rng.choice((-3000, 3000)) if far else rng.randrange(-40, 41)
            x, z = x + .5, z + .5
            expected.append(f'positioned {x} -30 {z} if entity @a[name={name},distance=..2]')
            if not far and (i in (4, 5) or i >= 2 and rng.random() < .5):
                # Fly the last stretch through the air; the ground track crosses cell borders.
                yaw, begin = rng.choice(((-90.0, x - 60), (90.0, x + 60)))
                teleports.append(f'tp {name} {begin} -30 {z}')
                walks.append({'name': name, 'action': 'walk', 'x': begin, 'z': z, 'yaw': yaw, 'steps': 60,
                              'speed': 1.0})
                done['flights'] += 1
            else:
                teleports.append(f'tp {name} {x} -30 {z}')
                done['teleports'] += 1
        s.note('cycle', turn=turn, pattern=pattern, commands=teleports)
        before = scores(s, [holder for base in bases for holder in (*base.moving(), f'arrivals{base.b}')])
        s.console(*teleports)
        if walks:
            s.wait_ticks(20)  # a flight into chunks that are not there yet is pulled back
            s.packets(walks)
        expect(s, expected, f'cycle {turn}: players arrived', 30)
        s.wait_ticks(rng.randrange(20, 80))
        if pattern == 'gone':
            expect(s, [f'unless loaded {x} 0 {z}' for x, z in ANCHORS], 'away: anchors still loaded', 30)
        after = scores(s, before)
        stalled = [h for h in before if after[h] <= before[h]]
        s.check(not stalled, f'cycle {turn}: nothing moved at {stalled}: {before} -> {after}')
        islands.sample(s)
        done['cycles'] += 1
        done[pattern] += 1

    # Everybody comes to rest at a base, then the machines run out.
    s.console(*(f'tp {name} {BASES[i % len(BASES)]}.5 -30 30.5' for i, name in enumerate(s.names)))
    for base in bases:
        base.finish()
    s.observe('loose-items', s.count('type=item'), 0)
    s.observe('players', s.count('type=player'), CLIENTS)
    s.observe('cows', s.count('type=cow'), 2 * len(bases))
    done['pulses'] = pulses * len(bases)
    minimum = dict(cycles=9, teleports=20, flights=10, joined=3, gone=1)
    if s.profile != 'vanilla':
        minimum.update(merges=3, splits=3)
    finish_load(s, done, minimum, piston_arrivals=sum(after[f'arrivals{base.b}'] for base in bases),
                **{key: n - baseline[key] for key, n in islands.counts().items()})

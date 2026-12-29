"""The server is stopped, by `/stop` or SIGTERM, while players, mobs, items and boats go through portals.

After every restart each of them exists exactly once, a player who changed the dimension has the one
reward of that crossing and one who did not has none, an advancement earned before is still earned with
its reward given once, and the island machines, which run through all restarts, end with vanilla's counts.
"""

from cases import island_churn, player_portals
from cases._stations import NETHER, OVERWORLD, Y, at, discard, site_x, spot, start
from load import expect, finish_load, in_dim, schedule

CLIENTS = 8
OTHER = {OVERWORLD: NETHER, NETHER: OVERWORLD}
# Mobs and items use the portal columns that no player stands in.
FREIGHT = range(CLIENTS, 12)
PACK = {
    **player_portals.PACK,
    'data/restart/advancement/kept.json':
        '{"criteria":{"c":{"trigger":"minecraft:impossible"}},"rewards":{"experience":7,"function":"restart:kept"}}',
    'data/restart/function/kept.mcfunction': 'scoreboard players add @s kept 1\n',
}


class Player:
    def __init__(self, column, name):
        self.column, self.name = column, name
        self.dim = NETHER if column % 2 else OVERWORLD
        self.site = column % 4
        self.cross = 0

    def destination(self, radius):
        dim = OTHER[self.dim]
        return at(self.name, dim, (site_x(dim, self.site) + self.column + .5, Y[dim], .5), radius)

    def verify(self, s, health, mounted, confirmed):
        """The dimension and the rewards of one crossing go together, whenever the server stopped."""
        dim = s.data(f'entity {self.name}', 'Dimension').strip('"').removeprefix('minecraft:')
        cross = s.score(self.name, 'cross')
        s.check(dim == OTHER[self.dim] or dim == self.dim and not (mounted or confirmed),
                f'{self.name}: invalid crossing {self.dim} -> {dim} (mounted: {mounted}, confirmed: {confirmed})')
        s.check(cross - self.cross == (dim != self.dim),
                f'{self.name}: was in {self.dim} with {self.cross} crossing rewards, is in {dim} with {cross}')
        crossed = dim != self.dim
        # An unentered walker can still be on the two-block approach, never inside the portal after 60 ticks.
        expected = self.destination(3 if mounted else 1.5) if crossed else at(
            self.name, dim, (site_x(dim, self.site) + self.column + .5, Y[dim], -.8), .79)
        s.check(s.test(expected), f'{self.name}: wrong station or approach, expected {expected}')
        self.dim, self.cross = dim, cross
        counts = {score: s.score(self.name, score) for score in ('got', 'recipe', 'em', 'xp', 'kept', 'cargo', 'hp',
                                                                 'deaths')}
        wanted = dict(got=cross, recipe=cross, em=cross, xp=5 * cross + 7, kept=1, cargo=self.column + 1, hp=health,
                      deaths=0)
        s.check(counts == wanted, f'{self.name} after {cross} crossings: expected {wanted}, got {counts}')
        s.check(s.test(f'if entity @a[name={self.name},advancements={{restart:kept=true}},'
                       f'nbt={{active_effects:[{{id:"minecraft:luck"}}]}}]'),
                f'{self.name}: the earned advancement or an effect is gone')
        return crossed


def freight(number, dim, site, column):
    """A pig or a marked item on the floor of a portal."""
    where = f'execute in minecraft:{dim} run summon'
    position = f'{site_x(dim, site) + column + .5} {Y[dim]} 0.5'
    if number % 2:
        return 'pig', f'{where} minecraft:pig {position} {{Tags:["freight","n{number}"],NoAI:1b,PersistenceRequired:1b}}'
    return 'item', (f'{where} minecraft:item {position} {{Tags:["freight","n{number}"],Age:-32768,PickupDelay:32767,'
                    f'Item:{{id:"minecraft:stick",count:1,components:{{"minecraft:custom_data":{{n:{number}}}}}}}}}')


def run(s):
    rng, cycles = schedule(s, 30, minimum=2)
    health = player_portals.setup(s)
    players = [Player(c, name) for c, name in enumerate(s.names)]
    s.cmd('scoreboard objectives add kept dummy')
    s.cmd('scoreboard objectives add restart dummy')
    s.cmd('scoreboard players set #sent restart 0')
    s.cmd('scoreboard players set @a kept 0')
    s.cmd('advancement grant @a only restart:kept')
    bases = island_churn.machines(s, [(x, 400) for x in island_churn.BASES],
                                  max(120, int(s.settings['minutes'] * 250)))
    done = dict.fromkeys(('restarts', 'stop', 'sigterm', 'freight', 'boats'), 0)
    measured = dict(crossed_by_restart=0, on_foot=0, freight_across=0, items=0, pigs=0, passengers=0)
    method = rng.randrange(2)
    number = 0
    for cycle in cycles:
        terminate = (cycle + method) % 2 == 1
        starts = {p.name: start('nether', p.dim, p.site, p.column) for p in players}
        s.console(*(f'execute in minecraft:{p.dim} run tp {p.name} {" ".join(map(str, starts[p.name][0]))}'
                    for p in players))
        expect(s, [at(p.name, p.dim, starts[p.name][0], .6) for p in players], f'cycle {cycle}: start positions')
        s.wait_ticks(12)
        commands, walkers, riders, sent = [], [], [], []
        passengers = {}
        seats = rng.sample(players, rng.randrange(2, 5))
        for p in players:
            (x, y, z), yaw, steps = starts[p.name]
            if p in seats:
                riders.append(p)
                commands += [f'execute in minecraft:{p.dim} run summon minecraft:oak_boat {x} {y} 0.5 '
                             f'{{Tags:["boat{p.column}"]}}', f'ride {p.name} mount @e[tag=boat{p.column},limit=1]']
                number += 1
                sent.append((number, 'pig', p.dim, p.site, p.column))
                passengers[number] = p.column
                commands += [f'execute in minecraft:{p.dim} run summon minecraft:pig {x} {y} 0.5 '
                             f'{{Tags:["freight","n{number}"],NoAI:1b,PersistenceRequired:1b}}',
                             f'ride @e[tag=n{number},limit=1] mount @e[tag=boat{p.column},limit=1]']
            else:
                walkers.append({'name': p.name, 'action': 'walk', 'x': x, 'z': z, 'yaw': yaw, 'steps': steps})
        columns = rng.sample(FREIGHT, len(FREIGHT))
        for column in columns[:2]:
            number += 1
            dim = rng.choice((OVERWORLD, NETHER))
            site = rng.randrange(4)
            kind, command = freight(number, dim, site, column)
            sent.append((number, kind, dim, site, column))
            commands.append(command)
        commands.append('scoreboard players add #sent restart 1')
        if walkers:
            s.packets(walkers)
        s.console(*commands)
        s.until(lambda: s.score('#sent', 'restart') == cycle + 1, 'the summons did not run')
        s.wait_ticks(rng.randrange(10, 14) if not cycle else rng.randrange(1, 14))
        confirmed = None
        if not cycle:
            walker = next(p for p in players if p not in riders)
            expect(s, [walker.destination(1.5)], 'first on-foot arrival before shutdown')
            confirmed = walker.name
        # The last freight enters its portal in the very tick in which a `/stop` comes.
        late = []
        for column in columns[2:]:
            number += 1
            dim = rng.choice((OVERWORLD, NETHER))
            site = rng.randrange(4)
            kind, command = freight(number, dim, site, column)
            late.append((number, kind, dim, site, column))
            # SIGTERM may precede console dispatch. Persist a receipt with the summon itself.
            s.cmd(f'scoreboard players set #n{number} restart 0')
            s.console(f'execute store success score #n{number} restart run {command}')
        s.note('restart', cycle=cycle, terminate=terminate, riders=[p.name for p in riders],
               confirmed_walker=confirmed, freight=sent, late=late)
        s.restart(active=True, terminate=terminate)
        s.wait_ticks(60)  # whoever stood in a portal at the stop goes through now
        s.cmd('function portals:tally')
        for p in players:
            if p.verify(s, health[p.name], p in riders, p.name == confirmed):
                measured['crossed_by_restart'] += 1
                measured['on_foot'] += p not in riders
        loaded = 0
        for shipment in sent + late:
            numbered, kind, dim, site, column = shipment
            receipt = s.score(f'#n{numbered}', 'restart') if shipment in late else 1
            if not terminate:
                s.check(receipt == 1, f'cycle {cycle}: /stop missed summon {numbered}')
            found = s.count(f'type=minecraft:{kind},tag=n{numbered}')
            s.check(found == receipt, f'cycle {cycle}: {kind} n{numbered} expected {receipt}, found {found}')
            loaded += found
            if kind == 'item' and found:
                s.check(s.test(f'if entity @e[tag=n{numbered},nbt={{Item:{{id:"minecraft:stick",count:1}}}}]'),
                        f'cycle {cycle}: n{numbered} changed stack')
            measured['items' if kind == 'item' else 'pigs'] += found
            if found:
                dest = OTHER[dim]
                x = site_x(dest, site) + column + .5
                s.check(s.test(f'in minecraft:{dest} positioned {x} {Y[dest]} 0.5 '
                               f'if entity @e[tag=n{numbered},distance=..4]'),
                        f'cycle {cycle}: n{numbered} missed {dest} station {site}, column {column}')
                if numbered in passengers:
                    boat = passengers[numbered]
                    s.check(s.test(f'as @e[tag=n{numbered}] on vehicle if entity @s[tag=boat{boat}]'),
                            f'cycle {cycle}: n{numbered} lost boat{boat}')
                    measured['passengers'] += 1
                measured['freight_across'] += 1
        s.check(s.count('tag=freight') == loaded, f'cycle {cycle}: unexpected freight')
        if riders:
            expect(s, [f'as @a[name={p.name}] on vehicle if entity @s[tag=boat{p.column}]' for p in riders],
                   f'cycle {cycle}: riders still in their boats')
        boats = s.count('type=minecraft:oak_boat')
        s.check(boats == len(riders), f'cycle {cycle}: {len(riders)} boats went in, {boats} exist')
        for p in riders:  # `tp` also takes them out of the portal
            p.site = p.column % 4
            in_dim(s, p.dim, f'tp {p.name} {spot(p.dim, p.column)}')
        s.cmd('execute as @e[tag=freight] at @s run tp @s ~ -200 ~')
        discard(s, ('oak_boat',))
        s.until(lambda: s.count('tag=freight') == 0, f'cycle {cycle}: freight did not leave the world')
        done['restarts'] += 1
        done['sigterm' if terminate else 'stop'] += 1
        done['freight'] += len(sent)
        done['boats'] += len(riders)
    s.observe('players', s.count('type=player'), CLIENTS)
    for base in bases:
        base.finish()
    measured['rewards'] = sum(s.score(p.name, 'got') for p in players)
    measured['xp'] = sum(s.score(p.name, 'xp') for p in players)
    finish_load(s, done, dict(restarts=len(cycles), stop=1, sigterm=1, freight=4 * len(cycles),
                              boats=2 * len(cycles), passengers=done['boats'], freight_across=done['freight'],
                              on_foot=1, crossed_by_restart=done['boats'] + 1, rewards=done['boats'] + 1), **measured)

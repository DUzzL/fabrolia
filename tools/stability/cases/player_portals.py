"""Twelve players walk through Nether portals, End portals and gateways while a datapack rewards every step.

Each round all players cross at once, in both directions through the same portals, on foot or riding a
minecart, boat or horse. Advancements for `changed_dimension`, `location` and `inventory_changed` give
functions, loot, experience and recipes; the crossing reward may message, teleport or mount its player, and
the reward for the gold under a gateway's exit may kill them or send them on to the Nether. (During the
crossing itself vanilla ignores a kill, the player being invulnerable then, and a teleport to another
dimension can give a third crossing, so those two wait for the gold.) After each round every player stands where vanilla puts them and
holds exactly one reward per crossing.
"""

import json
import re

from cases._stations import (DIMENSIONS, END, NETHER, OVERWORLD, SITES, Y, at, build, discard, safe, site_x,
                             spot, start)
from load import Islands, all_true, expect, finish_load, in_dim, schedule

CLIENTS = 12
VEHICLES = ('minecart', 'oak_boat', 'horse')
MODES = ('none', 'say', 'tp', 'mount')
DOOMS = ('spare', 'kill', 'hop')
# What a player can do next, by the dimension they are in. Several entries weigh a choice.
ACTIONS = {OVERWORLD: ('nether', 'nether', 'ride', 'end', 'gateway', 'gateway'),
           NETHER: ('nether', 'nether', 'ride'), END: ('exit',)}
EFFECTS = (('resistance', 'infinite', 4), ('luck', 'infinite', 1), ('hero_of_the_village', '5000', 0))
TALLIED = ('cross', 'got', 'recipe', 'loc', 'em', 'xp', 'deaths', 'hp', 'cargo')


def _per_player(line):
    return '\n'.join(line(f'Wire{c + 1:03d}', c) for c in range(CLIENTS)) + '\n'


def _goto(name, column):
    return '\n'.join(f'execute if entity @s[name={name}] if dimension minecraft:{d} run tp @s {spot(d, column)}'
                     for d in DIMENSIONS)


def _hop(name, column):
    return (f'execute if entity @s[name={name}] run execute in minecraft:{NETHER} run tp @s {spot(NETHER, column)}')


def _advancement(trigger, conditions, **rewards):
    return json.dumps({'criteria': {'c': {'trigger': f'minecraft:{trigger}', 'conditions': conditions}},
                       'rewards': rewards})


PACK = {
    'data/portals/advancement/crossed.json': _advancement(
        'changed_dimension', {}, experience=5, loot=['portals:crossing'], recipes=['minecraft:stick'],
        function='portals:crossed'),
    'data/portals/advancement/got.json': _advancement(
        'inventory_changed', {'items': [{'items': 'minecraft:amethyst_shard'}]}, function='portals:got'),
    'data/portals/advancement/gold.json': _advancement(
        'location', {'player': {'type': 'minecraft:entity_properties', 'entity': 'this', 'predicate': {
            'minecraft:stepping_on': {'block': {'blocks': 'minecraft:gold_block'}}}}},
        experience=1, function='portals:gold'),
    'data/portals/loot_table/crossing.json': json.dumps({'type': 'minecraft:advancement_reward', 'pools': [
        {'rolls': 1, 'entries': [{'type': 'minecraft:item', 'name': f'minecraft:{item}'}]}
        for item in ('emerald', 'amethyst_shard')]}),
    'data/portals/function/crossed.mcfunction': '''\
scoreboard players add @s cross 1
execute if dimension minecraft:overworld run say crossed into the Overworld
execute if dimension minecraft:the_nether run say crossed into the Nether
execute if dimension minecraft:the_end run say crossed into the End
execute if entity @s[nbt={recipeBook:{recipes:["minecraft:stick"]}}] run scoreboard players add @s recipe 1
recipe take @s minecraft:stick
advancement revoke @s only portals:crossed
scoreboard players operation @s now = @s mode
scoreboard players set @s mode 0
function portals:act
''',
    'data/portals/function/act.mcfunction': ''.join(
        f'execute if score @s now matches {MODES.index(mode)} run {command}\n' for mode, command in (
            ('say', 'say rewarded'), ('tp', 'function portals:goto'), ('mount', 'function portals:mount'))),
    'data/portals/function/goto.mcfunction': _per_player(_goto),
    'data/portals/function/hop.mcfunction': _per_player(_hop),
    'data/portals/function/mount.mcfunction': '''\
function portals:goto
execute at @s run summon minecraft:minecart ~ ~ ~ {Tags:["rw_mount"]}
execute at @s run ride @s mount @e[type=minecraft:minecart,tag=rw_mount,sort=nearest,limit=1]
''',
    'data/portals/function/got.mcfunction': '''\
execute store result score @s tmp run clear @s minecraft:amethyst_shard 0
scoreboard players operation @s got += @s tmp
clear @s minecraft:amethyst_shard
advancement revoke @s only portals:got
''',
    'data/portals/function/gold.mcfunction': '''\
scoreboard players add @s loc 1
scoreboard players operation @s now = @s doom
scoreboard players set @s doom 0
execute if score @s now matches 1 run kill @s
execute if score @s now matches 2 run function portals:hop
''',
    'data/portals/function/tally.mcfunction': '''\
execute as @a store result score @s em run clear @s minecraft:emerald 0
execute as @a store result score @s cargo run clear @s minecraft:diamond 0
execute as @a store result score @s xp run data get entity @s XpTotal
execute as @a store result score @s hp run data get entity @s Health 100
''',
    # The finite effect must go on counting down, and never more than a round's worth.
    'data/portals/function/clock.mcfunction': '''\
execute as @a store result score @s dur run data get entity @s active_effects[{id:"minecraft:hero_of_the_village"}].duration
execute as @a run scoreboard players operation @s drop = @s prev
execute as @a run scoreboard players operation @s drop -= @s dur
execute as @a run scoreboard players operation @s prev = @s dur
''',
}


def _rules(s):
    for name, value in (('keep_inventory', 'true'), ('natural_health_regeneration', 'false'),
                        ('players_nether_portal_default_delay', 1), ('mob_griefing', 'false'),
                        # Wild Nether plants that lose their footing would look like a player's lost item.
                        ('block_drops', 'false')):
        s.rule(name, value)


def _effects(s, name):
    for effect, duration, amplifier in EFFECTS:
        s.cmd(f'effect give {name} minecraft:{effect} {duration} {amplifier} true')
    s.cmd(f'scoreboard players set {name} prev 100000')


def setup(s):
    _rules(s)
    build(s, CLIENTS)
    for objective in (*TALLIED, 'mode', 'doom', 'now', 'tmp', 'dur', 'prev', 'drop'):
        s.cmd(f'scoreboard objectives add {objective} {"deathCount" if objective == "deaths" else "dummy"}')
    for column, name in enumerate(s.names):
        x, y, z = safe(OVERWORLD, column)
        s.cmd(f'spawnpoint {name} {int(x)} {y} {int(z)}')
        dimension = NETHER if column % 2 else OVERWORLD
        s.cmd(f'execute in minecraft:{dimension} run tp {name} {spot(dimension, column)}')
    expect(s, [at(n, NETHER if c % 2 else OVERWORLD, safe(NETHER if c % 2 else OVERWORLD, c), 1)
               for c, n in enumerate(s.names)], 'first sites', 40)
    s.wait_ticks(40)
    in_dim(s, END, 'kill @e[type=experience_orb]')
    s.cmd('advancement revoke @a everything')
    s.cmd('recipe take @a *')
    s.cmd('clear @a')
    s.cmd('xp add @a -100000 points')  # `xp set` would keep XpTotal
    for objective in (*TALLIED[:4], 'deaths', 'mode', 'doom'):
        s.cmd(f'scoreboard players set @a {objective} 0')
    s.cmd('effect clear @a minecraft:resistance')
    s.wait_ticks(60)  # login protection
    for column, name in enumerate(s.names):
        s.cmd(f'give {name} minecraft:diamond {column + 1}')
        s.cmd(f'damage {name} 5 minecraft:generic')
        _effects(s, name)
    s.cmd('function portals:tally')
    health = {name: s.score(name, 'hp') for name in s.names}
    s.check(all(0 < hp < 2000 for hp in health.values()), f'expected wounded players: {health}')
    return health


class Player:
    def __init__(self, column, name, health):
        self.column, self.name, self.health = column, name, health
        self.dim = NETHER if column % 2 else OVERWORLD
        self.site = column % SITES
        self.pos, self.radius = safe(self.dim, column), 1
        self.count = dict.fromkeys(('cross', 'loc', 'deaths'), 0)
        self.riding = None

    def arrive(self, action):
        c = self.column
        self.riding = None
        if action in ('nether', 'ride'):
            self.dim = NETHER if self.dim == OVERWORLD else OVERWORLD
            self.pos, self.radius = (site_x(self.dim, self.site) + c + .5, Y[self.dim], .5), 3 if action == 'ride' else 1.5
        elif action == 'end':
            self.dim, self.pos, self.radius = END, (100.5, Y[END], .5), 1
        elif action == 'exit':
            self.dim, self.site = OVERWORLD, c % SITES
            self.pos, self.radius = safe(OVERWORLD, c), 2
        else:
            self.site = (self.site + 2) % SITES
            self.pos, self.radius = (site_x(OVERWORLD, self.site) + 2 * c + .5, Y[OVERWORLD], -24.5), 1
            self.count['loc'] += 1

    def reward(self, mode):
        """The effect of one crossing reward."""
        self.count['cross'] += 1
        if mode in ('tp', 'mount'):
            self.site = self.column % SITES
            self.pos, self.radius = safe(self.dim, self.column), 1
            if mode == 'mount':
                self.riding = 'rw_mount'

    def die(self):
        self.count['deaths'] += 1
        self.site = self.column % SITES
        self.dim, self.pos, self.radius, self.health = OVERWORLD, safe(OVERWORLD, self.column), 2, 2000

    def hop(self):
        self.count['cross'] += 1
        self.site = self.column % SITES
        self.dim, self.pos, self.radius = NETHER, safe(NETHER, self.column), 1

    def conditions(self):
        n, cross, loc = self.name, self.count['cross'], self.count['loc']
        wanted = dict(cross=cross, got=cross, recipe=cross, em=cross, loc=loc, xp=5 * cross + loc,
                      deaths=self.count['deaths'], hp=self.health, cargo=self.column + 1)
        yield from (f'if score {n} {objective} matches {value}' for objective, value in wanted.items())
        # NBT leaves out an amplifier of zero.
        effects = ','.join(f'{{id:"minecraft:{e}"' + (f',amplifier:{a}b}}' if a else '}') for e, _, a in EFFECTS)
        yield f'if entity @a[name={n},nbt={{active_effects:[{effects}]}}]'
        yield at(n, self.dim, self.pos, self.radius)
        if self.riding:
            yield f'as @a[name={n}] on vehicle if entity @s[tag={self.riding}]'


def _deck(rng, cards):
    while True:
        yield from rng.sample(cards, len(cards))


class Rounds:
    """Rounds in which every player crosses at once; `during` runs while they are on their way."""

    # What may not lie on the ground after a round.
    litter = 'type=item'

    def __init__(self, s, rng):
        health = setup(s)
        self.s, self.rng = s, rng
        self.players = [Player(c, name, health[name]) for c, name in enumerate(s.names)]
        self.modes, self.rides, self.dooms = _deck(rng, MODES), _deck(rng, VEHICLES), _deck(rng, DOOMS)
        self.islands = Islands()
        self.done = dict.fromkeys(('rounds', 'crossings', 'nether', 'ride', 'end', 'exit', 'gateway', 'opposite',
                                   'say', 'tp', 'kill', 'mount', 'hop'), 0)

    def play(self, turn, during=None):
        s, rng, players, done = self.s, self.rng, self.players, self.done
        plan = []
        if turn == 0:
            # Even the shortest seed exercises every reward and both directions.
            opening = {OVERWORLD: ['nether', 'end', 'end', 'gateway', 'gateway', 'gateway'],
                       NETHER: ['ride', 'ride', 'nether', 'nether', 'nether', 'nether']}
            for actions in opening.values():
                rng.shuffle(actions)
        for p in players:
            action = opening[p.dim].pop() if turn == 0 else rng.choice(ACTIONS[p.dim])
            vehicle = next(self.rides) if action == 'ride' else None
            # Vanilla seats a rider again after the crossing's triggers: leave the rider in place there.
            if vehicle:
                mode = rng.choice(('none', 'say'))
            else:
                mode = next(self.dooms) if action == 'gateway' else next(self.modes)
            plan.append((p, action, mode, vehicle))
        if turn == 0:
            outbound = next(p for p, action, _, _ in plan if p.dim == OVERWORLD and action == 'nether')
            inbound = next(p for p, action, _, _ in plan if p.dim == NETHER and action == 'nether')
            inbound.site = outbound.site
        s.note('round', turn=turn, plan=[(p.name, p.dim, p.site, a, m, v) for p, a, m, v in plan])

        starts = {p.name: start(action, p.dim, p.site, p.column) for p, action, _, _ in plan}
        s.console(*(f'execute in minecraft:{p.dim} run tp {p.name} {" ".join(map(str, starts[p.name][0]))}'
                    for p in players))
        expect(s, [at(p.name, p.dim, starts[p.name][0], .6) for p in players], f'round {turn}: start positions')
        s.cmd('advancement revoke @a only portals:gold')
        s.wait_ticks(12)  # portal cooldown of the last arrival
        setup = [f'scoreboard players set {p.name} doom {DOOMS.index(mode)}' if action == 'gateway' else
                 f'scoreboard players set {p.name} mode {MODES.index(mode)}' for p, action, mode, _ in plan]
        walkers = []
        for p, action, _, vehicle in plan:
            (x, y, z), yaw, steps = starts[p.name]
            if vehicle:
                nbt = ',NoAI:1b,Tame:1b,PersistenceRequired:1b' if vehicle == 'horse' else ''
                setup.append(f'execute in minecraft:{p.dim} run summon minecraft:{vehicle} {x} {y} 0.5 '
                             f'{{Tags:["ride{p.column}"],Silent:1b{nbt}}}')
                setup.append(f'ride {p.name} mount @e[tag=ride{p.column},limit=1]')
            else:
                walkers.append({'name': p.name, 'action': 'walk', 'x': x, 'z': z, 'yaw': yaw, 'steps': steps})
        s.console(*setup)
        if walkers:
            s.packets(walkers)
        if during:
            during()

        dying = []
        directions = set()
        for p, action, mode, vehicle in plan:
            if action in ('nether', 'ride'):
                directions.add((p.site, p.dim))
            p.arrive(action)
            if vehicle:
                p.riding = f'ride{p.column}'
            done[action] += 1
            if action != 'gateway':
                p.reward(mode)
            elif mode == 'kill':
                p.die()
                dying.append(p)
            elif mode == 'hop':
                p.hop()
            if mode in done:
                done[mode] += 1
        done['opposite'] += any((site, OVERWORLD) in directions and (site, NETHER) in directions
                                for site in range(SITES))
        if dying:
            expect(s, [f'if score {p.name} deaths matches {p.count["deaths"]}' for p in dying],
                   f'round {turn}: rewards that kill')
            s.packets([{'name': p.name, 'action': 'respawn'} for p in dying])
            expect(s, [f'if entity @a[name={p.name},nbt={{Health:20.0f}}]' for p in dying],
                   f'round {turn}: respawns')
            for p in dying:
                _effects(s, p.name)
        self.verify(f'round {turn}: crossings and rewards')
        s.cmd('function portals:clock')
        # Whoever died got the effect again just now.
        steady = [f'if score {p.name} drop matches 1..600' for p in players if p not in dying]
        if not all_true(s, steady):
            raise AssertionError(f'round {turn}: an effect stood still or ran too fast: '
                                 f'{[(p.name, s.score(p.name, "drop")) for p in players]}')
        # A `tp` takes the rider out of the portal too: left standing in it after dismounting, they would
        # cross back at once, their own portal cooldown having run out in the seat.
        for p in players:
            if p.riding:
                p.pos, p.radius, p.riding = safe(p.dim, p.column), 1, None
                p.site = p.column % SITES
                in_dim(s, p.dim, f'tp {p.name} {spot(p.dim, p.column)}')
        # Everything summoned for a ride is still there exactly once, and nothing was dropped.
        vehicles = sum(1 for _, _, mode, v in plan if v or mode == 'mount')
        found = sum(s.count(f'type=minecraft:{kind}') for kind in VEHICLES)
        s.check(found == vehicles, f'round {turn}: {vehicles} vehicles went in, {found} exist')
        discard(s, VEHICLES)
        if s.count(self.litter):
            item = s.data(f'entity @e[{self.litter},limit=1]', 'Item')
            s.check(False, f'round {turn}: an item was dropped: {item} at '
                           f'{s.data(f"entity @e[{self.litter},limit=1]", "Pos")}')
        done['rounds'] += 1
        done['crossings'] = sum(p.count['cross'] for p in players)
        self.islands.sample(s)

    def verify(self, what):
        expect(self.s, [c for p in self.players for c in p.conditions()], what, tally='portals:tally')

    def settle(self):
        """Nothing more may happen once everybody stands still, and the totals are vanilla's."""
        s, players, done = self.s, self.players, self.done
        s.wait_ticks(60)
        s.cmd('function portals:tally')
        totals = [s.observe(f'{p.name}-totals', {name: s.score(p.name, name) for name in TALLIED}) for p in players]
        self.verify('Something changed after the last round')
        done['rewards'] = sum(t['got'] for t in totals)
        done['items'] = sum(t['em'] + t['cargo'] for t in totals)
        done['xp'] = sum(t['xp'] for t in totals)
        s.observe('players', s.count('type=player'), CLIENTS)
        said = len(re.findall(r'\[Wire\d{3}\] rewarded', s.log.read_text(errors='replace')))
        s.observe('messages', said, done['say'])
        s.observe('leftovers', [s.count(self.litter), *(s.count(f'type=minecraft:{t}') for t in VEHICLES)], [0] * 4)


def run(s):
    rng, turns = schedule(s, 7, minimum=3)
    rounds = Rounds(s, rng)
    for turn in turns:
        rounds.play(turn)
    rounds.settle()
    finish_load(s, rounds.done, dict(crossings=3 * len(turns), rewards=3 * len(turns), ride=2, end=2, exit=2,
                                     gateway=3, opposite=1, say=1, tp=1, kill=1, mount=1, hop=1),
                **rounds.islands.counts())

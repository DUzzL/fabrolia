"""Twelve players are moved every way at once: commands, pearls, chorus fruit, spectating, respawns,
vehicles, and deaths, logouts and kicks inside a portal and around the moment of the crossing.

Each round every player does something else and the actions overlap. An action ends only when the
player is where vanilla puts them; after the round nobody lost or gained a death, an item or a vehicle.
Where vanilla's outcome depends on timing (a kill right at the crossing, which it ignores), the case asserts
only what holds either way.
"""

from cases._stations import (DIMENSIONS, END, NETHER, OVERWORLD, SITES, Y, at, build, safe, site_x,
                             spot, start)
from load import all_true, expect, finish_load, in_dim, schedule

CLIENTS = 12
VEHICLES = ('oak_boat', 'minecart', 'horse')
KINDS = ('tp', 'execute', 'spread', 'pearl', 'pearl_portal', 'pearl_end', 'pearl_left', 'chorus', 'spectate',
         'bed', 'anchor', 'world_spawn', 'die_in_portal', 'leave_in_portal', 'kick_in_portal', 'leave_in_transfer',
         'kick_in_transfer', 'kill_in_transfer', 'vehicle', 'vehicle_tp')
WORLD_SPAWN = (8.5, Y[OVERWORLD], 24.5)
OTHER = {OVERWORLD: NETHER, NETHER: OVERWORLD}


def until(s, conditions, what, checks=75):
    """Let the other players' actions go on until every condition holds."""
    for _ in range(checks):
        if all_true(s, conditions):
            return
        yield 4
    failed = [c for c in conditions if not s.test(c)]
    raise AssertionError(f'{what}: never held: {failed}')


def together(s, tasks):
    """Run generator actions side by side; each yields the ticks it wants to wait."""
    due = dict.fromkeys(tasks, 0)
    now = 0
    while due:
        for task, tick in list(due.items()):
            if tick <= now:
                try:
                    due[task] = now + next(task)
                except StopIteration:
                    del due[task]
        if due:
            step = max(1, min(due.values()) - now)
            s.wait_ticks(step)
            now += step


class Player:
    def __init__(self, s, column, name):
        self.s, self.column, self.name = s, column, name
        self.dim = OVERWORLD
        self.site = column % SITES
        self.deaths = 0

    def at(self, position, radius, dim=None):
        return at(self.name, dim or self.dim, position, radius)

    def gone_from(self, position, radius):
        return self.at(position, radius).replace(' if entity ', ' unless entity ')

    def packet(self, action, **fields):
        self.s.packet(self.name, action, **fields)

    def effects(self):
        for effect, amplifier in (('resistance', 4), ('luck', 1)):
            self.s.cmd(f'effect give {self.name} minecraft:{effect} infinite {amplifier} true')

    def hold(self, item):
        self.s.cmd(f'item replace entity {self.name} weapon.mainhand with minecraft:{item}')

    def tp(self, dim, position, yaw=0):
        x, y, z = position
        self.s.cmd(f'execute in minecraft:{dim} run tp {self.name} {x} {y} {z} {yaw} 0')
        self.dim = dim
        yield from until(self.s, [self.at(position, .6)], f'{self.name}: tp')
        yield 10  # the client has to confirm the new place before it can act there

    def stand(self, dim=None, site=None):
        """Go to this player's spot at a station, in the current dimension unless one is given."""
        dim = dim or (self.dim if self.dim != END else OVERWORLD)
        if site is not None:
            self.site = site
        yield from self.tp(dim, safe(dim, self.column, self.site))

    def respawn(self, dim, position, radius):
        self.deaths += 1
        yield from until(self.s, [f'if score {self.name} deaths matches {self.deaths}'], f'{self.name}: death')
        self.packet('respawn')
        self.dim = dim
        yield from until(self.s, [f'if entity @a[name={self.name},nbt={{Health:20.0f}}]',
                                  self.at(position, radius)], f'{self.name}: respawn')
        self.effects()
        yield 10

    def kill(self):
        self.s.cmd(f'kill {self.name}')
        self.site = self.column % SITES
        yield from self.respawn(OVERWORLD, safe(OVERWORLD, self.column), 2)

    def rejoin(self):
        self.s.until(lambda: self.name not in self.s.cmd('list'), f'{self.name} did not log out')
        self.packet('join')
        self.s.until(lambda: self.name in self.s.cmd('list'), f'{self.name} did not come back', 40)
        yield 1

    def walk_into_portal(self, *, inside_only=False):
        """The transfer cards can catch either side. Source-portal actions require the actual portal block."""
        yield from self.stand()
        (x, y, z), yaw, steps = start('nether', self.dim, self.site, self.column)
        yield from self.tp(self.dim, (x, y, z))
        self.packet('walk', x=x, z=z, yaw=yaw, steps=steps)
        other = OTHER[self.dim]
        inside = (f'as {self.name} at @s if dimension minecraft:{self.dim} '
                  f'positioned {x} {y} 0.5 if entity @s[distance=..0.6] at @s if block ~ ~ ~ minecraft:nether_portal')
        beyond = self.at((site_x(other, self.site) + self.column + .5, Y[other], .5), 2, other)
        for _ in range(100):
            if self.s.test(inside):
                return inside
            if self.s.test(beyond):
                self.s.check(not inside_only, f'{self.name}: crossed before the source-side action')
                return
            yield 2
        raise AssertionError(f'{self.name} never reached the portal')

    def crossed(self):
        self.dim = OTHER[self.dim]
        yield from until(self.s, [self.at((site_x(self.dim, self.site) + self.column + .5, Y[self.dim], .5), 2)],
                         f'{self.name}: crossing')
        yield 12

    def ride(self, vehicle, x, y, z):
        c, dim = self.column, self.dim
        nbt = ',NoAI:1b,Tame:1b,PersistenceRequired:1b' if vehicle == 'horse' else ''
        commands = [f'execute in minecraft:{dim} run summon minecraft:{vehicle} {x} {y} {z} '
                    f'{{Tags:["ride{c}"],Silent:1b{nbt}}}', f'ride {self.name} mount @e[tag=ride{c},limit=1]']
        if vehicle == 'oak_boat':
            commands += [f'execute in minecraft:{dim} run summon minecraft:pig {x} {y} {z} '
                         f'{{Tags:["pig{c}"],NoAI:1b,Silent:1b}}', f'ride @e[tag=pig{c},limit=1] mount '
                         f'@e[tag=ride{c},limit=1]']
        self.s.console(*commands)

    def seated(self, vehicle):
        yield f'as @a[name={self.name}] on vehicle if entity @s[tag=ride{self.column}]'
        if vehicle == 'oak_boat':
            yield f'as @e[tag=pig{self.column}] on vehicle if entity @s[tag=ride{self.column}]'

    def unride(self, vehicle):
        c = self.column
        self.s.check(self.s.count(f'tag=ride{c}') == 1, f'{self.name}: missing or duplicate {vehicle}')
        self.s.check(self.s.count(f'tag=pig{c}') == (vehicle == 'oak_boat'), f'{self.name}: wrong pig count')
        for tag in (f'ride{c}', f'pig{c}'):
            self.s.cmd(f'execute as @e[tag={tag}] at @s run tp @s ~ -200 ~')
        yield from until(self.s, [f'unless entity @e[tag=ride{c}]', f'unless entity @e[tag=pig{c}]'],
                         f'{self.name}: vehicle cleanup')

    def do(self, kind, rng, vehicle):
        s, c, name = self.s, self.column, self.name
        if kind == 'tp':
            yield from self.stand()
            yield from self.stand(site=(self.site + rng.randrange(1, SITES)) % SITES)
        elif kind == 'execute':
            yield from self.stand(rng.choice([d for d in DIMENSIONS if d != self.dim]), rng.randrange(SITES))
        elif kind == 'spread':
            dim = rng.choice(DIMENSIONS)
            self.site = rng.randrange(SITES)
            x, y, z = safe(dim, c, self.site)
            under = {OVERWORLD: '', NETHER: 'under 84 ', END: 'under 53 '}[dim]
            if s.test(self.at((x, y, z), 8, dim)):
                yield from self.tp(OVERWORLD, safe(OVERWORLD, c, (self.site + 1) % SITES))
            reply = in_dim(s, dim, f'spreadplayers {x} {z} 0 4 {under}false {name}')
            s.check(reply.startswith('Spread 1 '), reply)
            self.dim = dim
            yield from until(s, [self.at((x, y, z), 8)], f'{name}: spreadplayers')
            yield 10
        elif kind == 'pearl':
            yield from self.stand()
            position = safe(self.dim, c, self.site)
            self.hold('ender_pearl')
            yield 2
            self.packet('use', yaw=0.0, pitch=20.0)
            yield from until(s, [f'unless items entity {name} weapon.mainhand minecraft:ender_pearl',
                                 self.at(position, 14), self.gone_from(position, 1.5)], f'{name}: pearl')
        elif kind == 'pearl_portal':
            yield from self.stand()
            x = site_x(self.dim, self.site) + c + .5
            yield from self.tp(self.dim, (x, Y[self.dim], -3.5))
            self.hold('ender_pearl')
            yield 2
            self.packet('use', yaw=0.0, pitch=0.0)
            self.dim = OTHER[self.dim]
            yield from until(s, [self.at((site_x(self.dim, self.site) + c + .5, Y[self.dim], .5), 20)],
                             f'{name}: pearl through a Nether portal')
            yield 10
        elif kind == 'pearl_end':
            yield from self.stand(OVERWORLD)
            position, yaw, _ = start('end', OVERWORLD, self.site, c)
            yield from self.tp(OVERWORLD, position, yaw)
            self.hold('ender_pearl')
            yield 2
            self.packet('use', yaw=yaw, pitch=40.0)
            self.dim = END
            yield from until(s, [self.at((100.5, Y[END], .5), 10)], f'{name}: pearl through an End portal')
            yield 10
        elif kind == 'pearl_left':
            yield from self.stand(OVERWORLD)
            position = safe(OVERWORLD, c, self.site)
            self.hold('ender_pearl')
            yield 2
            self.packet('use', yaw=0.0, pitch=-50.0)
            yield from until(s, [f'unless items entity {name} weapon.mainhand minecraft:ender_pearl',
                                 f'as {name} at @s if entity @e[type=ender_pearl,distance=..30]'],
                             f'{name}: airborne pearl')
            self.packet('leave')
            yield 20
            yield from self.rejoin()
            yield from until(s, [f'unless items entity {name} weapon.mainhand minecraft:ender_pearl',
                                 self.at(position, 80), self.gone_from(position, 3)],
                             f'{name}: pearl of an owner who had left', 150)
        elif kind == 'chorus':
            yield from self.stand(OVERWORLD)
            position = safe(self.dim, c, self.site)
            self.hold('chorus_fruit')
            yield 2
            self.packet('use', yaw=0.0, pitch=0.0)
            yield from until(s, [f'unless items entity {name} weapon.mainhand minecraft:chorus_fruit'],
                             f'{name}: eating')
            yield 4
            yield from until(s, [self.at(position, 16), self.gone_from(position, .0001)], f'{name}: chorus fruit')
        elif kind == 'spectate':
            dim, site = rng.choice(DIMENSIONS), rng.randrange(SITES)
            tag, position = anchor(dim, site)
            s.cmd(f'gamemode spectator {name}')
            s.cmd(f'execute as {name} run spectate @e[tag={tag},limit=1]')
            self.dim, self.site = dim, site
            yield from until(s, [self.at(position, 2)], f'{name}: spectate')
            yield 6
            s.cmd(f'execute as {name} run spectate')
            yield 2
            s.cmd(f'gamemode survival {name}')
            yield from until(s, [self.at(position, 2)], f'{name}: end of spectating')
            yield 10
        elif kind in ('bed', 'world_spawn'):
            self.site = c % SITES
            yield from self.stand(OVERWORLD)
            x, y = site_x(OVERWORLD, self.site) + 3 * c, Y[OVERWORLD]
            for z, part in ((36, 'foot'), (37, 'head')):
                s.cmd(f'execute in minecraft:overworld run setblock {x} {y} {z} '
                      f'minecraft:red_bed[facing=south,part={part}] strict')
            yield from self.tp(OVERWORLD, (x + .5, y, 34.5))
            self.hold('air')
            self.packet('use_on', x=x, y=y, z=36)
            yield 6
            if kind == 'bed':
                yield from self.stand(rng.choice(DIMENSIONS), rng.randrange(SITES))
                s.cmd(f'kill {name}')
                self.site = c % SITES
                yield from self.respawn(OVERWORLD, (x + .5, y, 36.5), 3)
            else:
                in_dim(s, OVERWORLD, f'fill {x} {y} 36 {x} {y} 37 air strict')
                s.cmd(f'kill {name}')
                yield from self.respawn(OVERWORLD, WORLD_SPAWN, 2)
            in_dim(s, OVERWORLD, f'fill {x} {y} 36 {x} {y} 37 air strict')
            x, y, z = safe(OVERWORLD, c)
            in_dim(s, OVERWORLD, f'spawnpoint {name} {int(x)} {y} {int(z)}')
        elif kind == 'anchor':
            self.site = c % SITES
            yield from self.stand(NETHER)
            x, y = site_x(NETHER, self.site) + 3 * c, Y[NETHER]
            in_dim(s, NETHER, f'setblock {x} {y} 13 minecraft:respawn_anchor[charges=4]')
            yield from self.tp(NETHER, (x + .5, y, 11.5))
            self.hold('air')
            self.packet('use_on', x=x, y=y, z=13)
            yield 6
            yield from self.stand(rng.choice(DIMENSIONS), rng.randrange(SITES))
            s.cmd(f'kill {name}')
            self.site = c % SITES
            yield from self.respawn(NETHER, (x + .5, y, 13.5), 3)
            yield from until(s, [f'in minecraft:the_nether if block {x} {y} 13 respawn_anchor[charges=3]'],
                             f'{name}: one charge of the anchor')
            in_dim(s, NETHER, f'setblock {x} {y} 13 minecraft:air')
            x, y, z = safe(OVERWORLD, c)
            in_dim(s, OVERWORLD, f'spawnpoint {name} {int(x)} {y} {int(z)}')
        elif kind in ('die_in_portal', 'leave_in_portal', 'kick_in_portal'):
            inside = yield from self.walk_into_portal(inside_only=True)
            # No intervening yield: act on the source-side observation, not four ticks later.
            if kind == 'die_in_portal':
                s.cmd(f'execute {inside} run kill @s')
                self.site = c % SITES
                yield from self.respawn(OVERWORLD, safe(OVERWORLD, c), 2)
            else:
                if kind == 'kick_in_portal':
                    self.packet('expect_kick')
                    s.cmd(f'execute {inside} run kick @s')
                else:
                    self.packet('leave')
                yield 10
                yield from self.rejoin()
                yield from self.crossed()
        elif kind in ('leave_in_transfer', 'kick_in_transfer'):
            yield from self.walk_into_portal()
            yield rng.randrange(12, 28)
            if kind == 'kick_in_transfer':
                self.packet('expect_kick')
                s.cmd(f'kick {name}')
            else:
                self.packet('leave')
            yield 10
            yield from self.rejoin()
            yield from self.crossed()
        elif kind == 'kill_in_transfer':
            yield from self.walk_into_portal()
            yield rng.randrange(12, 28)
            s.cmd(f'kill {name}')
            yield 10
            # Vanilla ignores a kill while the player changes dimension; then it kills them on the other side.
            if not s.test(f'if score {name} deaths matches {self.deaths + 1}'):
                yield from self.crossed()
                s.cmd(f'kill {name}')
            self.site = c % SITES
            yield from self.respawn(OVERWORLD, safe(OVERWORLD, c), 2)
        elif kind == 'vehicle':
            yield from self.stand()
            x = site_x(self.dim, self.site) + c + .5
            yield from self.tp(self.dim, (x, Y[self.dim], -1.5))
            self.ride(vehicle, x, Y[self.dim], .5)
            self.dim = OTHER[self.dim]
            yield from until(s, [self.at((site_x(self.dim, self.site) + c + .5, Y[self.dim], .5), 3),
                                 *self.seated(vehicle)], f'{name}: {vehicle} through a portal')
            yield 6
            yield from self.stand()  # out of the portal: left in it after dismounting, they would cross back
            yield from self.unride(vehicle)
        else:  # /tp of a vehicle with its riders, within a dimension, across, and of the rider alone
            yield from self.stand()
            self.ride(vehicle, *safe(self.dim, c, self.site))
            yield from until(s, list(self.seated(vehicle)), f'{name}: mount')
            for dim in (self.dim, OTHER[self.dim]):
                self.dim, self.site = dim, (self.site + 1) % SITES
                position = safe(dim, c, self.site)
                in_dim(s, dim, f'tp @e[tag=ride{c},limit=1] {spot(dim, c, self.site)}')
                yield from until(s, [self.at(position, 3), *self.seated(vehicle)], f'{name}: tp of the {vehicle}')
                yield 10
            yield from self.stand(site=(self.site + 1) % SITES)
            yield from until(s, [f'unless entity @a[name={name},nbt={{RootVehicle:{{}}}}]'], f'{name}: dismounted')
            yield from self.unride(vehicle)


def anchor(dim, site):
    """An armor stand to spectate at a station; the End has one."""
    site = 0 if dim == END else site
    x, z = {OVERWORLD: (40, 30.5), NETHER: (38, 9.5), END: (128, 12.5)}[dim]
    return f'look_{dim}_{site}', (site_x(dim, site) * (dim != END) + x + .5, Y[dim], z)


def _setup(s):
    for name, value in (('keep_inventory', 'true'), ('natural_health_regeneration', 'false'), ('fall_damage', 'false'),
                        ('respawn_radius', 0), ('players_nether_portal_default_delay', 20),
                        ('mob_griefing', 'false'), ('block_drops', 'false')):
        s.rule(name, value)
    build(s, CLIENTS)
    for dim in DIMENSIONS:
        for site in range(SITES if dim != END else 1):
            tag, position = anchor(dim, site)
            in_dim(s, dim, f'summon minecraft:armor_stand {" ".join(map(str, position))} '
                           f'{{Tags:["{tag}"],NoGravity:1b,Invisible:1b,Marker:1b}}')
    s.cmd('scoreboard objectives add deaths deathCount')
    s.cmd('scoreboard players set @a deaths 0')
    s.cmd('scoreboard objectives add cargo dummy')
    s.cmd('scoreboard objectives add xp dummy')
    s.cmd('clear @a')
    s.cmd('xp add @a 7 points')
    players = [Player(s, c, name) for c, name in enumerate(s.names)]
    for p in players:
        x, y, z = safe(OVERWORLD, p.column)
        in_dim(s, OVERWORLD, f'spawnpoint {p.name} {int(x)} {y} {int(z)}')
        # Out of the way of the hand, which the actions fill with pearls and fruit.
        s.cmd(f'item replace entity {p.name} inventory.0 with minecraft:diamond {p.column + 1}')
    together(s, [p.stand(OVERWORLD) for p in players])
    s.cmd('effect clear @a minecraft:resistance')
    s.wait_ticks(60)  # the protection of a fresh login is over
    for p in players:
        s.cmd(f'damage {p.name} 5 minecraft:generic')
        p.health = s.data(f'entity {p.name}', 'Health')
        s.check(p.health != '20.0f', f'{p.name}: not hurt')
        p.effects()
    return players


def _totals(s, players):
    s.cmd('execute as @a store result score @s cargo run clear @s minecraft:diamond 0')
    s.cmd('execute as @a store result score @s xp run data get entity @s XpTotal')
    conditions = []
    for p in players:
        health = '20.0f' if p.deaths else p.health
        conditions += [
            f'if score {p.name} deaths matches {p.deaths}',
            f'if entity @a[name={p.name},nbt={{Health:{health}}}]',
            f'if entity @a[name={p.name},nbt={{active_effects:[{{id:"minecraft:resistance"}},{{id:"minecraft:luck"}}]}}]',
            f'if score {p.name} cargo matches {p.column + 1}',
            f'if score {p.name} xp matches 7',
            f'in minecraft:{p.dim} positioned 0 0 0 if entity @a[name={p.name},distance=0..]',
        ]
    expect(s, conditions, 'players after the round')
    leftovers = {kind: s.count(f'type=minecraft:{kind}') for kind in ('item', 'ender_pearl', 'pig', *VEHICLES)}
    s.check(not any(leftovers.values()), f'Left behind after the round: {leftovers}')
    s.check(s.count('type=player') == CLIENTS, f'Not {CLIENTS} players')


def run(s):
    players = _setup(s)
    rng, rounds = schedule(s, 20, minimum=2)
    deck, vehicles = [], []
    done = dict.fromkeys(('rounds', 'actions', 'deaths', *KINDS), 0)
    for turn in rounds:
        plan = []
        for p in players:
            if not deck:
                deck = rng.sample(KINDS, len(KINDS))
            kind = deck.pop()
            vehicle = None
            if kind.startswith('vehicle'):
                if not vehicles:
                    vehicles = rng.sample(VEHICLES, len(VEHICLES))
                vehicle = vehicles.pop()
            plan.append((p, kind, vehicle))
        s.note('round', turn=turn, plan=[(p.name, kind, vehicle, p.dim, p.site) for p, kind, vehicle in plan])
        # Each player draws from their own stream: the order in which actions finish must not change the plan.
        together(s, [p.do(kind, type(rng)(rng.getrandbits(64)), vehicle) for p, kind, vehicle in plan])
        s.wait_ticks(5)
        _totals(s, players)
        for _, kind, _ in plan:
            done[kind] += 1
        done['rounds'] += 1
        done['actions'] += len(plan)
    done['deaths'] = sum(p.deaths for p in players)
    s.observe('end', {p.name: [p.dim, p.deaths, s.score(p.name, 'deaths')] for p in players})
    done['teleports'] = sum(done[k] for k in ('tp', 'execute', 'spread', 'vehicle_tp'))
    done['items'] = sum(s.score(p.name, 'cargo') for p in players)
    done['xp'] = sum(s.score(p.name, 'xp') for p in players)
    done['players'] = s.count('type=player')
    finish_load(s, done, dict(actions=24, teleports=4, deaths=5, **dict.fromkeys(KINDS, 1)))

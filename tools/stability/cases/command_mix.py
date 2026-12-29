"""Commands from every source reach other islands and dimensions while players cross and machines run.

Portal rounds and the island machines go on while RCON, the console, command blocks, a `#tick` function
and a self-rescheduling function count on armor stands in all three dimensions, items are summoned into
far places, and `/reload`, `/save-all flush`, `/tick` and `/forceload` come in between. Every counter
must equal the number of times its source spoke.
"""

from cases import island_churn, player_portals
from cases._stations import DIMENSIONS, END, NETHER, OVERWORLD, Y, site_x
from load import TICK_TAG, expect, finish_load, force, in_dim, schedule

CLIENTS = player_portals.CLIENTS
# Where the counting armor stands wait: (dimension, x, z).
MARKERS = (*((OVERWORLD, site_x(OVERWORLD, site) + 44, 50) for site in range(4)),
           *((NETHER, site_x(NETHER, site) + 39, 12) for site in range(2)), (END, 129, 13))
SOURCES = ('tickhits', 'schedhits', 'rconhits', 'conhits', 'cbhits')
SERVER_OPS = ('freeze', 'sprint', 'rate', 'reload', 'save', 'forceload')
PACK = {
    **player_portals.PACK,
    TICK_TAG: '{"values":["mix:tick"]}',
    'data/minecraft/tags/function/load.json': '{"values":["mix:loaded"]}',
    'data/mix/function/loaded.mcfunction': 'scoreboard players add #loads mix 1\n',
    'data/mix/function/tick.mcfunction': '''\
scoreboard players add #tick mix 1
execute as @e[type=minecraft:armor_stand,tag=mix] run scoreboard players add @s tickhits 1
''',
    'data/mix/function/sched.mcfunction': '''\
scoreboard players add #sched mix 1
execute as @e[type=minecraft:armor_stand,tag=mix] run scoreboard players add @s schedhits 1
schedule function mix:sched 1t replace
''',
    'data/mix/function/reset.mcfunction': ''.join(
        f'scoreboard players set @e[type=minecraft:armor_stand,tag=mix] {source} 0\n' for source in SOURCES) + '''\
scoreboard players set #tick mix 0
scoreboard players set #sched mix 0
function mix:sched
''',
    'data/mix/function/gap.mcfunction': '''\
scoreboard players operation #gap mix = #tick mix
scoreboard players operation #gap mix -= #sched mix
''',
}


def hits(marker, source):
    return f'execute as @e[type=minecraft:armor_stand,tag={marker}] run scoreboard players add @s {source} 1'


def _markers(s):
    s.cmd('scoreboard objectives add mix dummy')
    s.cmd('scoreboard players set #loads mix 0')
    for source in SOURCES:
        s.cmd(f'scoreboard objectives add {source} dummy')
    for k, (dim, x, z) in enumerate(MARKERS):
        in_dim(s, dim, f'summon minecraft:armor_stand {x} {Y[dim]} {z} '
                       f'{{Tags:["mix","m{k}"],NoGravity:1b,Invisible:1b,Marker:1b}}')
    # A command block at each Overworld station, pulsed by the console, that reaches every marker.
    for site in range(4):
        x = site_x(OVERWORLD, site) + 46
        in_dim(s, OVERWORLD, f'setblock {x} {Y[OVERWORLD]} 50 minecraft:command_block'
                             f'{{Command:"{hits("mix", "cbhits")}"}}')
    s.cmd('function mix:reset')


class Storm:
    def __init__(self, s, rng):
        self.s, self.rng = s, rng
        self.sent = dict.fromkeys(('rconhits', 'conhits', 'cbhits'), 0)
        self.items = 0
        self.ops = []
        self.done = dict.fromkeys(('rcon', 'console', 'pulses', 'items', *SERVER_OPS), 0)

    def command(self, kind):
        s, rng = self.s, self.rng
        if kind == 'rcon':
            dim = rng.choice(DIMENSIONS)
            s.cmd(f'execute in minecraft:{dim} run {hits("mix", "rconhits")}')
            self.sent['rconhits'] += 1
        elif kind == 'console':
            count = rng.randrange(2, 12)
            s.console(*[f'execute in minecraft:{rng.choice(DIMENSIONS)} run {hits("mix", "conhits")}'
                        for _ in range(count)])
            self.sent['conhits'] += count
        else:  # items, far from every player, each unlike the others so that none merge
            dim = rng.choice(DIMENSIONS)
            x = {OVERWORLD: site_x(OVERWORLD, rng.randrange(4)), NETHER: 20, END: 110}[dim]
            z = {OVERWORLD: 55, NETHER: 13, END: 9}[dim]
            self.items += 1
            in_dim(s, dim, f'summon minecraft:item {x + rng.randrange(8)} {Y[dim]} {z} {{Tags:["mixitem"],'
                           f'Age:-32768,PickupDelay:32767,Item:{{id:"minecraft:stick",count:1,components:'
                           f'{{"minecraft:custom_data":{{n:{self.items}}}}}}}}}')
        self.done[kind] += count if kind == 'console' else 1

    def server_op(self):
        s, rng = self.s, self.rng
        if not self.ops:
            self.ops = rng.sample(SERVER_OPS, len(SERVER_OPS))
        op = self.ops.pop()
        if op == 'freeze':
            s.check(s.cmd('tick freeze') == 'The game is frozen', 'freeze was refused')
            s.cmd(f'execute in minecraft:the_nether run {hits("mix", "rconhits")}')
            self.sent['rconhits'] += 1
            s.step(rng.randrange(1, 8))
            s.check(s.cmd('tick unfreeze') == 'The game is running normally', 'unfreeze was refused')
        elif op == 'sprint':
            start = s.log.stat().st_size
            ticks = rng.randrange(20, 80)
            before = s.ticks()
            s.check(s.cmd(f'tick sprint {ticks}') == 'The game is sprinting', 'sprint was refused')
            with s.log.open('rb') as log:
                def complete():
                    log.seek(start)
                    return b'Sprint completed' in log.read()
                s.until(complete, 'sprint did not finish')
            s.check(s.ticks() >= before + ticks, 'sprint ended early')
        elif op == 'rate':
            original = s.settings['tick_rate']
            temporary = rng.choice([rate for rate in (10, 40) if rate != original])
            try:
                reply = s.cmd(f'tick rate {temporary}')
                s.check(reply == f'Set the target tick rate to {temporary}.0 per second', reply)
                s.wait_ticks(10)
            finally:
                s.cmd(f'tick rate {original}')
                reply = s.cmd('tick query')
                s.check(f'Target tick rate: {original}.0 per second.' in reply, reply)
        elif op == 'reload':
            generation = s.score('#loads', 'mix')
            s.cmd('reload')
            expect(s, [f'if score #loads mix matches {generation + 1}'], 'pack did not reload')
        elif op == 'save':
            s.save()
        else:
            x = rng.randrange(8, 40) * 512
            for dim, z in ((NETHER, x), (OVERWORLD, -x)):
                force(s, dim, x, z)
                query = f'forceload query {x} {z}'
                s.check(in_dim(s, dim, query).endswith(' is marked for force loading'), f'{dim}: no ticket')
                reply = in_dim(s, dim, f'forceload remove {x} {z}')
                s.check(reply.startswith('Unmarked chunk '), reply)
                s.check(in_dim(s, dim, query).endswith(' is not marked for force loading'), f'{dim}: ticket remains')
        self.done[op] += 1

    def __call__(self):
        """One round's worth of commands, in a seeded order, around one server operation."""
        plan = [self.rng.choice(('rcon', 'console', 'items')) for _ in range(9)] + ['rcon', 'console', 'items']
        where = self.rng.randrange(len(plan))
        site = self.rng.randrange(4)
        x = site_x(OVERWORLD, site) + 46
        for i, kind in enumerate(plan):
            if i == where:
                # One pulse per round and block: a pulse during a pending run would be ignored, as in vanilla.
                self.s.console(f'setblock {x} {Y[OVERWORLD]} 51 minecraft:redstone_block',
                               f'setblock {x} {Y[OVERWORLD]} 51 minecraft:air')
                self.sent['cbhits'] += 1
                self.done['pulses'] += 1
                self.server_op()
            self.command(kind)

    def verify(self, what):
        conditions = []
        for k in range(len(MARKERS)):
            marker = f'@e[type=minecraft:armor_stand,tag=m{k},limit=1]'
            conditions += [f'if score {marker} tickhits = #tick mix', f'if score {marker} schedhits = #sched mix']
            conditions += [f'if score {marker} {source} matches {count}' for source, count in self.sent.items()]
        expect(self.s, conditions, what)


class Rounds(player_portals.Rounds):
    # The machines' sand and the storm's items lie around on purpose.
    litter = 'type=item,tag=!mixitem,nbt=!{Item:{id:"minecraft:sand"}}'


def _gap(s):
    s.cmd('function mix:gap')
    return s.score('#gap', 'mix')


def run(s):
    rng, turns = schedule(s, 10, minimum=len(SERVER_OPS))
    rounds = Rounds(s, rng)
    bases = island_churn.machines(s, [(x, 400) for x in island_churn.BASES],
                                  max(120, int(s.settings['minutes'] * 250)))
    _markers(s)
    s.wait_ticks(5)
    gap = _gap(s)
    storm = Storm(s, type(rng)(rng.getrandbits(64)))
    for turn in turns:
        holders = [holder for base in bases for holder in base.moving()]
        before = island_churn.scores(s, holders)
        functions = {holder: s.score(holder, 'mix') for holder in ('#tick', '#sched')}
        rounds.play(turn, storm)
        for holder, previous in functions.items():
            s.check(s.score(holder, 'mix') > previous, f'round {turn}: {holder} stopped at {previous}')
        storm.verify(f'round {turn}: every command counted once')
        after = island_churn.scores(s, holders)
        stalled = [h for base in bases for h in base.stalled(before, after)]
        s.check(not stalled, f'round {turn}: nothing moved at {stalled}')
    rounds.settle()
    s.observe('scheduled-and-tick-functions-in-step', _gap(s) - gap, 0)
    s.observe('summoned-items', s.count('type=item,tag=mixitem'), storm.items)
    for base in bases:
        base.finish()
    done = {**rounds.done, 'reward_and_cargo_items': rounds.done['items'], **storm.done,
            'rcon': storm.sent['rconhits']}
    finish_load(s, done, dict(crossings=3 * len(turns), rewards=3 * len(turns), rcon=len(turns), console=len(turns),
                              pulses=len(turns), items=len(turns), **dict.fromkeys(SERVER_OPS, 1)),
                tick_calls=s.score('#tick', 'mix'), scheduled_calls=s.score('#sched', 'mix'), **rounds.islands.counts())

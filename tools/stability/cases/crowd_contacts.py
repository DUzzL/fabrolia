"""Compare touching villagers' tick-by-tick motion with vanilla in both summon orders."""

import re

from cases._entity_clock import force_active

CLIENTS = 1

_STEPS = 6
_SCALE = 1_000_000
_VILLAGERS = 'type=minecraft:villager,tag=crowd_contacts'
_STORAGE = 'storage crowd_contacts:probe'
_VECTORS = ('Pos', 'Motion')

# A pair that stays in contact on tick one, an edge broken by the first
# push, and a staggered A--B--C chain. The other pens hold singletons.
_PENS = {
    (0, 0): ((0, 0), (.25, 0)),
    (1, 0): ((0, 0), (0, .578125)),
    (2, 0): ((0, 0), (.375, .125), (.75, 0)),
}
_POSITIONS = {
    f'v{i:02d}': pos for i, pos in enumerate(
        (4.5 + 5 * x + dx, 80, 4.5 + 5 * z + dz)
        for x in range(8) for z in range(8)
        for dx, dz in _PENS.get((x, z), ((0, 0),))
    )
}
# In 26.4 Mob.isEffectiveAi checks NoAI, and LivingEntity.aiStep gates
# travel (though not pushEntities) on effective AI. Keep AI and travel on;
# suppress only self-propulsion, with no beds, workstations or food present.
_ATTRIBUTES = 'attributes:[{id:"minecraft:movement_speed",base:0d},{id:"minecraft:jump_strength",base:0d}]'


def _summon(names):
    for name in names:
        x, y, z = _POSITIONS[name]
        yield (f'summon minecraft:villager {x} {y} {z} '
               f'{{Tags:["crowd_contacts","crowd_contacts_{name}"],{_ATTRIBUTES}}}')


def _sample_commands():
    yield f'data modify {_STORAGE} trace set value {{}}'
    for name in _POSITIONS:
        villager = f'@e[{_VILLAGERS},tag=crowd_contacts_{name},limit=1]'
        for vector in _VECTORS:
            yield f'data modify {_STORAGE} trace.{name}_{vector} set from entity {villager} {vector}'


PACK = {
    f'data/crowd_contacts/function/{name}.mcfunction': ''.join(line + '\n' for line in commands)
    for name, commands in (
        ('forward', _summon(_POSITIONS)),
        ('reverse', _summon(reversed(_POSITIONS))),
        ('sample', _sample_commands()),
    )
}


def _sample(s):
    s.cmd('function crowd_contacts:sample')
    fields = {}
    for key, vector in re.findall(r'(v\d+_(?:Pos|Motion)): \[([^\]]+)\]', s.data(_STORAGE, 'trace')):
        # Canonical integer microblocks (and microblocks/tick), including Y.
        fields[key] = tuple(round(float(axis.strip().removesuffix('d')) * _SCALE) for axis in vector.split(','))
    s.check(len(fields) == 2 * len(_POSITIONS) and all(len(vector) == 3 for vector in fields.values()),
            f'incomplete villager position/motion sample: {len(fields)} vectors')
    return {name: tuple(fields[f'{name}_{vector}'] for vector in _VECTORS) for name in _POSITIONS}


def _crowd_counts(s):
    status = s.cmd('fabrolia regions')
    match = re.search(r'windows=(\d+), bodies=(\d+), helper bodies=(\d+)', status)
    s.check(match, f'missing crowd counters: {status}')
    return tuple(map(int, match.groups()))


def _trace(s, order):
    before = _crowd_counts(s) if s.profile != 'vanilla' else None
    start = s.ticks()
    s.cmd(f'function crowd_contacts:{order}')
    s.observe(f'{order}-population', s.count(_VILLAGERS), len(_POSITIONS))
    initial = _sample(s)
    s.check(all(initial[name] == (tuple(round(axis * _SCALE) for axis in pos), (0, 0, 0))
                for name, pos in _POSITIONS.items()), f'{order}: villagers did not start at rest at their pens')
    for tick in range(1, _STEPS + 1):
        s.step()
        sample = _sample(s)
        s.observe(f'{order}-tick-{tick}', sample)
        if tick == 1:
            # At a 0.25-block gap the first impulse is 0.05 * sqrt(0.25).
            # The earlier villager has traveled; only the later one moves
            # now. They remain in contact and both receive the second push.
            pair_dx = tuple(sample[name][0][0] - initial[name][0][0] for name in ('v00', 'v01'))
            pair_vx = tuple(sample[name][1][0] for name in ('v00', 'v01'))
            expected = (0, 25_000) if order == 'forward' else (-25_000, 0)
            earlier, later = pair_vx if order == 'forward' else pair_vx[::-1]
            # Only the later villager's first impulse has been damped by travel.
            s.check(pair_dx == expected and pair_vx[0] < 0 < pair_vx[1]
                    and abs(earlier) > abs(later) > 25_000,
                    f'{order}: first-tick pair dx={pair_dx}, vx={pair_vx}; expected dx={expected} and two pushes')
    s.check(s.ticks() == start + _STEPS, f'{order}: the frozen world advanced outside its steps')
    if before is not None:
        windows, bodies, helpers = (after - prior for after, prior in zip(_crowd_counts(s), before))
        s.note('crowd-admission', order=order, windows=windows, bodies=bodies, helpers=helpers)
        # Helper participation depends on worker availability, not game state.
        s.check(windows >= _STEPS and bodies >= _STEPS * len(_POSITIONS),
                f'{order}: the test crowd was not admitted every step ({windows} windows, {bodies} bodies)')
    s.cmd(f'kill @e[{_VILLAGERS}]')


def run(s):
    force_active(s, 0, 0, 47, 47)
    s.fill('minecraft:stone', 0, 79, 0, 47, 79, 47)
    (player,) = s.names
    s.move(player, 47, z=47, y=80)
    if s.profile != 'vanilla':
        s.cmd('fabrolia regions islandcrowd on')
    s.cmd('tick freeze')
    try:
        _trace(s, 'forward')
        # Killed villagers disappear from @e before the end of their death
        # animation. They still push the next set if the pens are reused now.
        s.step(21)
        _trace(s, 'reverse')
    finally:
        s.cmd('tick unfreeze')

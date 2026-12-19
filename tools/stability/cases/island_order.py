"""Order-sensitive item merges along four populated seams of one player island."""

from cases.entities import _item, _stack

ANCHORS = (64, 192, 376, 448, 576)
CLIENTS = len(ANCHORS)
MIDDLE = 2
SHIFTED = 392  # Move the middle player across x=384 without dropping either side.
PLAYER_Y, PLAYER_Z = -63, 40
SEAMS = (128, 256, 384, 512)
ROWS = (34.5, 38.5)  # Separate merges within the same pair of chunks.
SITES = tuple((x, z) for x in SEAMS for z in ROWS)
SIDES = (-1, 1)
Y = 80.5
START = 2.125
PAPER = 3
DROPS = 'type=item,tag=island_order'
PROBES = 'type=item,tag=island_order_probe'


def _position(s, name, x):
    s.move(name, x, PLAYER_Z, PLAYER_Y)


def _ready(s, middle_x):
    middle = s.names[MIDDLE]
    s.until(lambda: s.test(f'if entity @a[name={middle},x={middle_x + .5},'
                           f'y={PLAYER_Y},z={PLAYER_Z + .5},distance=..0.1]'),
            'The middle player did not reach its seat')
    if s.profile != 'vanilla':
        roster = set(s.names)

        def joined():
            reply = s.cmd(f'fabrolia regions player {middle}')
            for line in reply.splitlines():
                label, sep, names = line.strip().partition(': ')
                if sep and label == 'Players on it':
                    return set(names.split(', ')) == roster
            return False

        s.until(joined, 'The five players do not share one island')

    # Let player tickets alone load the chain. /execute if loaded can precede
    # entity admission, so require a live vertical displacement in each chunk.
    z = ROWS[0]
    xs = [edge + side * START for edge in SEAMS for side in SIDES]
    loaded = ' '.join(f'if loaded {int(x)} {int(Y)} {int(z)}' for x in xs)
    s.until(lambda: s.test(loaded), 'The seam chunks are not loaded')
    probe = _item('island_order_probe', kind='feather', delay=32767, dy=1.0)
    for x in xs:
        s.cmd(f'summon minecraft:item {x} {Y} {z} {probe}')
    lifted = ' '.join(f'if entity @e[{PROBES},x={x},y={Y + .5},z={z},dx=0,dy=50,dz=0]' for x in xs)
    s.until(lambda: s.test(lifted), 'An item did not move in each seam chunk')
    s.cmd(f'kill @e[{PROBES}]')


def _tag(edge, z, side):
    return f'order_{edge}_{int(z)}_{"west" if side < 0 else "east"}'


def _launch(s, first):
    stack = _stack(PAPER, kind='paper')
    # Opposite orders in the two rows make any whole-cell sweep wrong at
    # every seam. Interleave all first arrivals before any second arrivals.
    for wave in (1, -1):
        for (edge, z), lead in zip(SITES, first):
            side = wave * lead
            tag = _tag(edge, z, side)
            s.cmd(f'summon minecraft:item {edge + side * START} {Y} {z} '
                  f'{{Tags:["island_order","{tag}"],NoGravity:1b,PickupDelay:100s,'
                  f'Motion:[{-side}.0d,0d,0d],Item:{stack}}}')


def _snapshot(s, label, offset, survivors=None):
    stack = _stack(PAPER if survivors is None else 2 * PAPER, kind='paper')
    actual, expected = {}, {}
    for index, (edge, z) in enumerate(SITES):
        for side in SIDES:
            tag = _tag(edge, z, side)
            x = edge + side * offset
            actual[tag] = s.count(f'{DROPS},tag={tag},x={x},y={Y},z={z},distance=..0.001,nbt={{Item:{stack}}}')
            expected[tag] = int(survivors is None or side == survivors[index])
    s.observe(label, {'drops': s.count(DROPS), 'positioned-stacks': actual},
              {'drops': sum(expected.values()), 'positioned-stacks': expected})


def run(s):
    for name, x in zip(s.names, ANCHORS):
        _position(s, name, x)
    for trial in range(2 * s.rounds):
        shifted = trial % 2
        middle_x = SHIFTED if shifted else ANCHORS[MIDDLE]
        if trial:
            _position(s, s.names[MIDDLE], middle_x)
        _ready(s, middle_x)
        phase = f'{trial // 2 + 1}-anchor-{"east" if shifted else "west"}'
        first = tuple(SIDES[(site + shifted) % 2] for site in range(len(SITES)))

        s.cmd('tick freeze')
        try:
            _launch(s, first)
            s.check(s.count(DROPS) == 2 * len(SITES), 'Not all seam drops were summoned')
            s.step()
            _snapshot(s, phase + '-approach', 1.125)

            # On their second airborne tick both items enter the border's
            # adjacent blocks. The first mover is 1.27 blocks from its parked
            # peer (outside the 0.75 merge reach); the second is only 0.29
            # blocks away after moving and merges its equal stack into the first.
            s.step()
            _snapshot(s, phase + '-merge-winners', .145, first)

            # Air drag leaves 0.98 squared blocks of motion for the next tick.
            # Each surviving stack must now be found in the opposite cell.
            s.step()
            _snapshot(s, phase + '-crossed-with-payload', -.8154, first)
            s.cmd(f'kill @e[{DROPS}]')
        finally:
            s.cmd('tick unfreeze')

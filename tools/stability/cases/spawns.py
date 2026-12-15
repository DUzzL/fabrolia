"""Catch stalled natural spawns and stale hostile populations across a player split."""

CLIENTS = 2
PLAYER_Y, PLAYER_Z = -63, 24
ROOM_Z, WIDTH = 48, 48


def _build_room(s, seat):
    left = seat - WIDTH // 2
    right, back = left + WIDTH - 1, ROOM_Z + WIDTH - 1
    loaded = ' '.join(f'if loaded {x} {PLAYER_Y} {z}'
                      for x in range(left, right + 1, 16)
                      for z in range(ROOM_Z, back + 1, 16))
    s.until(lambda: s.test(loaded), f'Spawn room chunks not loaded at x={seat}')
    # A stone floor (not bedrock), three air blocks, an opaque roof and a
    # non-spawnable slab cap. Near min Y, a spawn pass can sample the floor often.
    reply = s.cmd(f'fill {left} -63 {ROOM_Z} {right} -59 {back} minecraft:stone hollow')
    s.check(reply.startswith('Successfully filled'), reply)
    s.fill('minecraft:stone_slab[type=bottom]', left, -58, ROOM_Z, right, -58, back)


def _hostiles(seat):
    left = seat - WIDTH // 2 + 1
    span = WIDTH - 3
    # Zombies and skeletons are common here. Undead horses can survive Peaceful.
    return (f'@e[type=#minecraft:undead,type=!minecraft:zombie_horse,type=!minecraft:skeleton_horse,'
            f'x={left},y=-62,z={ROOM_Z + 1},dx={span},dy=2,dz={span},limit=1]')


def _observe_room(s, label, player, seat, present):
    anchor = f'@a[name={player},x={seat + .5},y={PLAYER_Y},z={PLAYER_Z + .5},distance=..1]'
    match = 'if' if present else 'unless'
    condition = f'if entity {anchor} {match} entity {_hostiles(seat)}'
    s.observe(label, s.until(lambda: s.test(condition), f'{label}: {condition}'), True)


def _difficulty(s, value):
    reply = s.cmd(f'difficulty {value}')
    s.check(reply == f'The difficulty has been set to {value.capitalize()}', reply)


def _partition(s, *, together):
    if s.profile == 'vanilla':
        return

    def ready():
        clocks = s.clocks()
        a, b = s.names
        return a in clocks and b in clocks and (clocks[a][0] == clocks[b][0]) == together

    s.until(ready, f'Did not reach the requested island layout: together={together}')


def run(s):
    a, b = s.names
    # First the players' simulation areas overlap, but each room is beyond
    # spawning range of the other player. No force-load tickets hold them together.
    near_a, near_b, far_b = 8, 184, 1032
    for player, seat in ((a, near_a), (b, near_b)):
        s.move(player, seat, PLAYER_Z, PLAYER_Y)
    for seat in (near_a, near_b):
        _build_room(s, seat)
        s.check(s.test(f'unless entity {_hostiles(seat)}'), f'Hostiles before enabling spawns at x={seat}')

    _partition(s, together=True)
    s.rule('spawn_mobs', 'true')
    _observe_room(s, 'joined-natural-a', a, near_a, True)
    _observe_room(s, 'joined-natural-b', b, near_b, True)

    _difficulty(s, 'peaceful')
    _observe_room(s, 'peaceful-cleared-a', a, near_a, False)
    _observe_room(s, 'peaceful-cleared-b', b, near_b, False)

    s.move(b, far_b, PLAYER_Z, PLAYER_Y)
    _build_room(s, far_b)
    _partition(s, together=False)
    _difficulty(s, 'normal')
    _observe_room(s, 'split-repopulated-a', a, near_a, True)
    _observe_room(s, 'split-natural-b', b, far_b, True)

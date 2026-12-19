"""Falling entities must land on full blocks and extended fence shapes on an occupied island."""

import re

from cases.entities import _item

CLIENTS = 1
PLAYER = (-24, -63, -24)
CHUNK_CENTERS = ((-24, -24), (-8, -24))
CLOCKS = 'type=item,tag=collision_shell_clock'
PROBES = 'type=tnt,tag=collision_shell'
START_ABOVE = 0.375

# (tag, support block, block position, expected landing position)
SITES = (
    # The west section at y=-48..-33 has only stone and air.
    ('stone-interior', 'stone', (-24, -44, -24), (-23.5, -43.0, -23.5)),
    ('fence-overhang', 'oak_fence', (-8, -44, -24), (-7.5, -42.5, -23.5)),
    # The sweep stays above y=-48, but the fence is in the section below.
    ('fence-section-edge', 'oak_fence', (-24, -49, -19), (-23.5, -47.5, -18.5)),
    # The 0.98-wide TNT is centered west of x=-16 but reaches the east post.
    ('fence-chunk-edge', 'oak_fence', (-16, -44, -19), (-16.0625, -42.5, -18.5)),
)


def _shared_owner(s):
    owners = []
    for x, z in CHUNK_CENTERS:
        reply = s.cmd(f'fabrolia regions ticks status {x // 16} {z // 16}')
        owner = re.search(r'\bowner=(island#\d+g\d+)\b', reply)
        if not owner:
            return False
        owners.append(owner[1])
    return len(set(owners)) == 1


def _snapshot(s, label, offset, fuse, grounded):
    matches = {
        tag: s.count(f'{PROBES},tag={tag},x={x},y={y + offset},z={z},distance=..0.001,'
                     f'nbt={{fuse:{fuse}s,OnGround:{grounded}b}}')
        for tag, _, _, (x, y, z) in SITES
    }
    s.observe(label, {'total': s.count(PROBES), 'matches': matches},
              {'total': len(SITES), 'matches': dict.fromkeys(matches, 1)})


def run(s):
    player, = s.names
    x, y, z = PLAYER
    s.move(player, x, z, y)
    seat = f'if entity @a[name={player},x={x + .5},y={y},z={z + .5},distance=..0.1]'
    loaded = ' '.join(f'if loaded {x} 0 {z}' for x, z in CHUNK_CENTERS)
    s.until(lambda: s.test(f'{seat} {loaded}'), 'The player-held collision chunks did not load')
    if s.profile != 'vanilla':
        s.until(lambda: _shared_owner(s), 'The player chunk and both collision columns must share one island')

    # Player tickets alone must make both columns entity-ticking, not merely readable.
    clock = _item('collision_shell_clock', delay=32767)
    for x, z in CHUNK_CENTERS:
        s.cmd(f'summon minecraft:item {x + .5} 0 {z + .5} {clock}')
    s.until(lambda: s.count(CLOCKS + ',nbt=!{Age:0s}') == len(CHUNK_CENTERS),
            'An entity clock did not tick in each collision column')
    s.cmd(f'kill @e[{CLOCKS}]')

    s.cmd('tick freeze')
    try:
        s.check(s.test(seat), 'The player left the collision island')
        if s.profile != 'vanilla':
            s.check(_shared_owner(s), 'The collision columns no longer share the player island')
        for tag, block, (bx, by, bz), (x, y, z) in SITES:
            s.cmd(f'setblock {bx} {by} {bz} minecraft:{block}')
            s.cmd(f'summon minecraft:tnt {x} {y + START_ABOVE} {z} '
                  f'{{Tags:["collision_shell","{tag}"],NoGravity:1b,fuse:80s,Motion:[0d,-0.625d,0d]}}')

        _snapshot(s, 'above-supports', START_ABOVE, 80, 0)
        # The commanded fall overshoots each landing by 1/4 block. That puts a
        # full cube inside the sweep but leaves the fence's base in its shell.
        s.step()
        _snapshot(s, 'landed-on-supports', 0, 79, 1)
        s.cmd(f'kill @e[{PROBES}]')
    finally:
        s.cmd('tick unfreeze')

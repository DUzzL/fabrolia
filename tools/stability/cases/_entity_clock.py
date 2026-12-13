"""Establish a ticking precondition without aging the entities under test."""


def clock_command(x, z):
    return (f'summon item {x}.5 110 {z}.5 '
            '{Tags:["activation"],NoGravity:1b,Age:10s,PickupDelay:32767s,Item:{id:"minecraft:paper",count:1}}')


def force_active(s, x1, z1, x2, z2):
    bounds = s.force(x1, z1, x2, z2)
    # /execute if loaded may succeed before the first entity tick. A single
    # probe for the whole structure misses delays on the far side of a border.
    probes = 0
    for x in range(x1 // 16, x2 // 16 + 1):
        for z in range(z1 // 16, z2 // 16 + 1):
            s.cmd(clock_command(x * 16 + 8, z * 16 + 8))
            probes += 1
    s.until(lambda: s.count('type=item,tag=activation,nbt=!{Age:10s}') == probes,
            f'Entity clocks did not start in all {probes} chunks at {bounds}')
    s.cmd('kill @e[type=item,tag=activation]')
    return bounds

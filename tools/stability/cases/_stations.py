"""Four stations of portals, one column per player, shared by the player load cases.

Each station is far enough from the next to tick on its own island in the Overworld; the Nether side of
a Nether portal lies where vanilla links it, and all End arrivals share vanilla's platform.
"""

from load import force, in_dim

SITES = 4
OVERWORLD, NETHER, END = 'overworld', 'the_nether', 'the_end'
DIMENSIONS = (OVERWORLD, NETHER, END)
Y = {OVERWORLD: -63, NETHER: 80, END: 50}


def site_x(dimension, site):
    return (1024 if dimension == OVERWORLD else 128) * site


def safe(dimension, column, site=None):
    """A spot away from every portal, one per player column, at their home station by default."""
    if dimension == END:
        return 96.5 + 3 * column, Y[END], 12.5
    site = column % SITES if site is None else site
    z = 30.5 if dimension == OVERWORLD else 9.5
    return site_x(dimension, site) + 3 * column + .5, Y[dimension], z


def spot(dimension, column, site=None):
    return '{} {} {}'.format(*safe(dimension, column, site))


def at(name, dimension, position, radius):
    x, y, z = position
    return f'in minecraft:{dimension} positioned {x} {y} {z} if entity @a[name={name},distance=..{radius}]'


def build(s, columns):
    """Nether portals across both directions, End portals, gateways to the station two further on
    (with gold under their exits) and an End exit portal; every column has its own blocks."""
    for site in range(SITES):
        x, nx = site_x(OVERWORLD, site), site_x(NETHER, site)
        y, ny = Y[OVERWORLD], Y[NETHER]
        force(s, OVERWORLD, x - 16, -32, x + 47, 63)
        force(s, NETHER, nx - 16, -16, nx + 47, 31)
        in_dim(s, NETHER, f'fill {nx - 5} {ny - 1} -7 {nx + 41} {ny + 5} 15 stone hollow')
        for dimension, frame_x, floor in ((OVERWORLD, x, y), (NETHER, nx, ny)):
            in_dim(s, dimension, f'fill {frame_x - 1} {floor - 1} 0 {frame_x + 12} {floor + 3} 0 obsidian')
            in_dim(s, dimension, f'fill {frame_x} {floor} 0 {frame_x + 11} {floor + 2} 0 nether_portal[axis=x]')
        # End portals and gateways lie behind the Nether frame, out of the way of pearls that come out of it.
        in_dim(s, OVERWORLD, f'fill {x} {y} -12 {x + columns - 1} {y} -12 end_portal')
        other = site_x(OVERWORLD, (site + 2) % SITES)
        for column in range(columns):
            in_dim(s, OVERWORLD, f'setblock {x + 2 * column} {y} -20 end_gateway'
                                 f'{{exit_portal:[I;{other + 2 * column},{y},-25],ExactTeleport:1b,Age:300L}}')
            in_dim(s, OVERWORLD, f'setblock {x + 2 * column} {y - 1} -25 gold_block')
    # A world whose End already has an exit portal when its fight first looks around counts the dragon as
    # killed, so these portal blocks also keep it away.
    force(s, END, -16, -32, 143, 31)
    in_dim(s, END, 'fill 96 49 -9 130 49 14 obsidian')
    in_dim(s, END, 'fill 96 50 -9 130 53 14 air')
    in_dim(s, END, f'fill 96 {Y[END]} -6 {96 + columns - 1} {Y[END]} -6 end_portal')


def discard(s, kinds):
    """Drop every entity of these types out of the world: unlike /kill, a vehicle then leaves no item."""
    for kind in kinds:
        s.cmd(f'execute as @e[type=minecraft:{kind}] at @s run tp @s ~ -200 ~')
    for kind in kinds:
        s.until(lambda: s.count(f'type=minecraft:{kind}') == 0, f'{kind} did not leave the world')


def start(action, dimension, site, column):
    """The place in front of what `action` enters, the heading and the number of steps into it."""
    x, y = site_x(dimension, site), Y[dimension]
    if action == 'gateway':
        return (x + 2 * column + .5, y, -17.5), 180.0, 10
    if action == 'end':
        return (x + column + .5, y, -9.5), 180.0, 10
    if action == 'exit':
        return (96 + column + .5, y, -4.0), 180.0, 12
    return (x + column + .5, y, -1.5), 0.0, 10

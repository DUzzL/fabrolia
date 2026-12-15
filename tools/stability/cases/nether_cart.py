"""Nether portal transport regressions b56e46c, 121011c and e7916e9.

Vanilla starts the transfer on the minecart's portal contact, then ejects,
transfers and remounts its passenger. A real client exercises that crossing,
its listener ticks and an unsigned command near the portal boundary (e7916e9).
The source and destination use different chunk sections. This covers the shared
player membership and vehicle handoff behind b56e46c/121011c, not Carpet's fake
connection issuing extra section moves inside the dismount/remount callbacks.
The fixture neither requires Carpet nor forces a specific private marker race.
A separate chest minecart crosses without a rider and must retain its identity
and inventory.
"""

CLIENTS = 1
FIXES = ('b56e46c', '121011c', 'e7916e9')

OVERWORLD = 'minecraft:overworld'
NETHER = 'minecraft:the_nether'
CART = 'minecraft:minecart'
FREIGHT = 'minecraft:chest_minecart'
TRIGGER = 'portal_approach'

# An X-axis portal over the Nether roof avoids terrain and lava. The matching
# Overworld entrance is 8x away; lanes three blocks apart keep the carts apart.
Y = 160
SOURCE_X, SOURCE_Z = 72, 24
EXIT_X, EXIT_Z = 9, 3
TRACK_START = SOURCE_Z - 5
FREIGHT_X = SOURCE_X + 3
LEVER = (EXIT_X, Y, EXIT_Z + 2)


def _build(s):
    s.force(SOURCE_X - 2, SOURCE_Z - 6, SOURCE_X + 5, SOURCE_Z + 5)
    s.cmd(f'execute in {NETHER} run forceload add {EXIT_X} {EXIT_Z}')
    s.until(lambda: s.test(f'in {NETHER} if loaded {EXIT_X} {Y} {EXIT_Z}'),
            'Nether exit chunk did not load', timeout=40)

    for dimension, x, z, back in ((OVERWORLD, SOURCE_X, SOURCE_Z, 6), (NETHER, EXIT_X, EXIT_Z, 3)):
        for command in (
            f'fill {x - 2} {Y - 1} {z - back} {x + 5} {Y - 1} {z + 5} minecraft:stone',
            f'fill {x - 1} {Y - 1} {z} {x + 4} {Y + 3} {z} minecraft:obsidian',
            f'fill {x} {Y} {z} {x + 3} {Y + 2} {z} minecraft:air',
            f'setblock {x} {Y} {z} minecraft:fire',
        ):
            s.cmd(f'execute in {dimension} run {command}')
        s.check(s.test(f'in {dimension} if block {x} {Y} {z} minecraft:nether_portal[axis=x] '
                       f'if block {x + 3} {Y + 2} {z} minecraft:nether_portal[axis=x]'),
                f'{dimension} frame did not ignite')

    for x in (SOURCE_X, FREIGHT_X):
        s.fill('minecraft:powered_rail[shape=north_south]', x, Y, TRACK_START, x, Y, SOURCE_Z - 1)
        # A solid block behind the stationary cart makes a powered rail launch it south.
        s.cmd(f'setblock {x} {Y} {TRACK_START - 1} minecraft:stone')
    s.cmd(f'scoreboard objectives add {TRIGGER} trigger')


def _power(s, x, enabled):
    block = 'redstone_block' if enabled else 'stone'
    s.cmd(f'setblock {x} {Y - 1} {TRACK_START} minecraft:{block}')


def _data(s, kind, path):
    return s.data(f'entity @e[type={kind},limit=1]', path)


def _stage_cart(s, kind, x):
    at = f'{x + .5} {Y} {TRACK_START + .5}'
    s.cmd(f'summon {kind} {at}')
    s.check(s.test(f'positioned {at} if entity @e[type={kind},distance=..1]'),
            f'{kind} was not staged on the Overworld track')
    return _data(s, kind, 'UUID')


def _at_exit(s, selector):
    return s.test(f'in {NETHER} positioned {EXIT_X + .5} {Y} {EXIT_Z + .5} if entity {selector}')


def _cart_at_exit(s, kind):
    return _at_exit(s, f'@e[type={kind},distance=..5]')


def _cart_state(s, kind, uuid):
    return {'copies': s.count(f'type={kind}'), 'at_linked_exit': _cart_at_exit(s, kind),
            'same_uuid': _data(s, kind, 'UUID') == uuid}


def _freight(s, label):
    uuid = _stage_cart(s, FREIGHT, FREIGHT_X)
    cargo = f'@e[type={FREIGHT},limit=1,distance=0..]'
    s.cmd(f'item replace entity {cargo} container.0 with minecraft:diamond 3')
    s.cmd(f'item replace entity {cargo} container.26 with minecraft:amethyst_shard 11')
    s.check(s.test(f'if items entity {cargo} container.0 minecraft:diamond '
                   f'if items entity {cargo} container.26 minecraft:amethyst_shard'),
            'Overworld chest minecart did not start with both cargo stacks')
    contents = s.data(f'entity {cargo}', 'Items')
    _power(s, FREIGHT_X, True)
    s.until(lambda: _cart_at_exit(s, FREIGHT), 'Unridden chest minecart did not reach the Nether exit')
    _power(s, FREIGHT_X, False)
    state = _cart_state(s, FREIGHT, uuid)
    state['same_inventory'] = _data(s, FREIGHT, 'Items') == contents
    s.observe(f'{label}-freight', state,
              {'copies': 1, 'at_linked_exit': True, 'same_uuid': True, 'same_inventory': True})


def _ridden(s, name, label):
    uuid = _stage_cart(s, CART, SOURCE_X)
    s.cmd(f'tp {name} {SOURCE_X - .5} {Y} {TRACK_START + .5} 0 0')
    s.cmd(f'ride {name} mount @e[type={CART},limit=1]')
    mounted = f'as @a[name={name},distance=0..] on vehicle if entity @s[type={CART}]'
    s.check(s.test(f'in {OVERWORLD} {mounted}'), 'Client never mounted the Overworld minecart')
    s.cmd(f'scoreboard players set {name} {TRIGGER} 0')
    s.cmd(f'scoreboard players enable {name} {TRIGGER}')

    _power(s, SOURCE_X, True)
    approach = (f'in {OVERWORLD} positioned {SOURCE_X + .5} {Y} {SOURCE_Z + .5} '
                f'if entity @e[type={CART},distance=..1.25]')
    # Send as the cart reaches the gate. A fast crossing can already be visible
    # when polled; which side runs the command is not a vanilla ordering promise.
    s.until(lambda: s.test(approach) or _cart_at_exit(s, CART), 'Ridden cart never reached the portal')
    s.packet(name, 'command', command=f'trigger {TRIGGER} add 1')
    arrived_mounted = s.until(lambda: s.test(f'in {NETHER} {mounted}'),
                              'Minecart and rider did not arrive mounted in the Nether')
    _power(s, SOURCE_X, False)
    score = s.until(lambda: s.score(name, TRIGGER), 'Client command sent at the crossing did not take effect')
    s.observe(f'{label}-crossing-command', score, 1)
    s.check(s.test(f'in {OVERWORLD} unless entity @a[name={name},distance=0..]'),
            'Rider was still present in the Overworld')

    # The client must acknowledge the dimension teleport before gameplay input.
    s.wait_ticks(2)
    s.packet(name, 'input', shift=True)

    def dismounted():
        return (_at_exit(s, f'@a[name={name},distance=..5]')
                and not s.test(f'as {name} on vehicle if entity @s'))

    s.until(dismounted, 'Sneak input did not dismount the rider at the Nether exit')
    s.packet(name, 'input', shift=False)

    x, y, z = LEVER
    s.cmd(f'execute in {NETHER} run setblock {x} {y} {z} minecraft:lever[face=floor,facing=north,powered=false]')
    lever = f'in {NETHER} if block {x} {y} {z} minecraft:lever'
    s.check(s.test(lever + '[powered=false]'), 'Nether lever was not off before client use')
    s.packet(name, 'use_on', x=x, y=y, z=z, face=1)
    s.until(lambda: s.test(lever + '[powered=true]'), 'Dismounted client could not toggle the Nether lever')
    state = _cart_state(s, CART, uuid)
    state['players'] = s.count('type=minecraft:player')
    state['arrived_mounted'] = arrived_mounted
    state['at_exit_on_foot'] = dismounted()
    state['lever_on'] = s.test(lever + '[powered=true]')
    s.observe(f'{label}-ridden', state,
              {'copies': 1, 'at_linked_exit': True, 'same_uuid': True, 'players': 1,
               'arrived_mounted': True, 'at_exit_on_foot': True, 'lever_on': True})


def run(s):
    _build(s)
    name = s.names[0]
    for index in range(getattr(s, 'rounds', 1)):
        if index:
            for kind in (CART, FREIGHT):
                s.cmd(f'kill @e[type={kind}]')
        label = f'nether-cart-{index + 1}'
        _freight(s, label)
        _ridden(s, name, label)

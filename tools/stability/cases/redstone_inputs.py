"""Dropped items exercise weighted pressure plates and tripwire across a chunk border."""

from cases._entity_clock import force_active

CLIENTS = 0

_X, _Y = 16384, 80
_PLATE_X = _X + 127
_PLATES = ((119, 'light_weighted_pressure_plate'), (125, 'heavy_weighted_pressure_plate'))
_WIRE_Z = 139
_HOOKS = ((_X + 125, 'east'), (_X + 131, 'west'))
_GAP, _CONTACT = _X + 128, _X + 129
_PROBE = 'tripwire_probe'


def _at(x, z):
    return f'{x} {_Y} {z}'


def _put(s, x, z, block):
    s.cmd(f'setblock {_at(x, z)} minecraft:{block}')


def _see(s, label, *blocks):
    s.observe(label, s.test(' '.join(f'if block {_at(x, z)} minecraft:{block}' for x, z, block in blocks)), True)


def _center(x, z):
    return f'{x + .5} {_Y + .125} {z + .5}'


def _item(s, x, z, tag, count=1):
    # Infinite pickup delay prevents co-located test stacks merging. Neither
    # gravity nor initial drift can move an item out of the sensor's footprint.
    s.cmd(f'summon minecraft:item {_center(x, z)} '
          f'{{Tags:["{tag}"],NoGravity:1b,Motion:[0d,0d,0d],PickupDelay:32767s,'
          f'Item:{{id:"minecraft:stone",count:{count}}}}}')


def _move_items(s, x, z, tag):
    s.cmd(f'tp @e[type=minecraft:item,tag={tag}] {_center(x, z)}')


def _plate_outputs(s, label, light, heavy):
    blocks = []
    for (z, plate), level in zip(_PLATES, (light, heavy)):
        blocks.extend(((_PLATE_X, z, f'{plate}[power={level}]'),
                       (_PLATE_X + 1, z, f'redstone_wire[power={level}]')))
    _see(s, label, *blocks)


def _weighted_plates(s):
    s.fill('minecraft:stone', _PLATE_X, _Y - 1, 119, _PLATE_X + 1, _Y - 1, 125)
    for z, plate in _PLATES:
        _put(s, _PLATE_X, z, plate)
        _put(s, _PLATE_X + 1, z, 'redstone_wire')
        _item(s, _PLATE_X, z + 2, f'weight_{z}', 64)
    yield 4
    _plate_outputs(s, 'weighted-plates-ignore-off-plate-stacks', 0, 0)

    for z, _ in _PLATES:
        _move_items(s, _PLATE_X, z, f'weight_{z}')
    yield 4
    _plate_outputs(s, 'weighted-plates-count-one-full-stack-as-one-entity', 1, 1)

    for z, _ in _PLATES:
        for _ in range(10):
            _item(s, _PLATE_X, z, f'extra_weight_{z}')
    yield 12
    _plate_outputs(s, 'eleven-entities-drive-gold-11-and-iron-2', 11, 2)

    for z, _ in _PLATES:
        _move_items(s, _PLATE_X, z + 2, f'extra_weight_{z}')
    yield 12
    _plate_outputs(s, 'weighted-plate-output-falls-when-extra-entities-leave', 1, 1)

    for z, _ in _PLATES:
        _move_items(s, _PLATE_X, z + 2, f'weight_{z}')
    yield 12
    _plate_outputs(s, 'weighted-plates-release-when-cleared', 0, 0)


def _hook_outputs(s, label, *, attached='true', powered='false', touching='false', broken=False):
    strength = 15 if powered == 'true' else 0
    blocks = [(_GAP, _WIRE_Z, 'air' if broken else 'tripwire'),
              (_CONTACT, _WIRE_Z, f'tripwire[attached={attached},powered={touching}]')]
    for x, facing in _HOOKS:
        blocks.extend(((x, _WIRE_Z, f'tripwire_hook[facing={facing},attached={attached},powered={powered}]'),
                       (x, _WIRE_Z + 1, f'redstone_wire[power={strength}]')))
    _see(s, label, *blocks)


def _tripwire(s):
    left, right = _HOOKS[0][0], _HOOKS[-1][0]
    s.fill('minecraft:stone', left - 1, _Y - 1, _WIRE_Z, right + 1, _Y - 1, _WIRE_Z + 1)
    _put(s, left - 1, _WIRE_Z, 'stone')
    _put(s, right + 1, _WIRE_Z, 'stone')
    for x, facing in _HOOKS:
        _put(s, x, _WIRE_Z, f'tripwire_hook[facing={facing}]')
        _put(s, x, _WIRE_Z + 1, 'redstone_wire')
    for x in range(left + 1, right):
        _put(s, x, _WIRE_Z, 'tripwire')

    off_wire = _WIRE_Z + 2
    _item(s, _CONTACT, off_wire, _PROBE)
    yield 12
    _hook_outputs(s, 'tripwire-intact-but-nearby-item-ignored')

    _move_items(s, _CONTACT, _WIRE_Z, _PROBE)
    yield 4
    _hook_outputs(s, 'tripwire-item-powers-both-hooks', powered='true', touching='true')

    _move_items(s, _CONTACT, off_wire, _PROBE)
    yield 12
    _hook_outputs(s, 'tripwire-releases-with-both-hooks-still-attached')

    # Remove an idle segment normally (not strict). It sends a break pulse
    # without leaving a string drop that could touch the line.
    _put(s, _GAP, _WIRE_Z, 'air')
    _hook_outputs(s, 'breaking-untouched-tripwire-pulses-both-hooks', powered='true', broken=True)
    yield 12
    _hook_outputs(s, 'broken-tripwire-detaches-and-goes-low', attached='false', broken=True)

    _move_items(s, _CONTACT, _WIRE_Z, _PROBE)
    yield 4
    _hook_outputs(s, 'broken-tripwire-contact-cannot-power-hooks', attached='false', touching='true', broken=True)

    _move_items(s, _CONTACT, off_wire, _PROBE)
    yield 12
    _put(s, _GAP, _WIRE_Z, 'tripwire')
    yield 12
    _hook_outputs(s, 'repaired-tripwire-reattaches-idle')

    _move_items(s, _CONTACT, _WIRE_Z, _PROBE)
    yield 4
    _hook_outputs(s, 'repaired-tripwire-item-powers-both-hooks', powered='true', touching='true')


def stages(s):
    force_active(s, _X + 124, 119, _X + 132, 141)
    yield 0
    yield from _weighted_plates(s)
    yield from _tripwire(s)

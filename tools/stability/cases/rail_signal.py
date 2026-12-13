"""A moving chest minecart drives distinct digital and analog rail signals across chunk borders."""

from cases._entity_clock import force_active

CLIENTS = 0

_X, _Y, _Z = 14336, 80, 127
_START, _DETECTOR, _END = _X + 123, _X + 126, _X + 136
_FREIGHT = 'type=minecraft:chest_minecart,tag=rail_freight'
_CART = f'@e[{_FREIGHT},limit=1]'


def _rail(powered):
    return f'powered_rail[shape=east_west,powered={powered}]'


def _condition(x, z, state):
    return f'if block {x} {_Y} {z} minecraft:{state}'


def _detector(powered):
    return _condition(_DETECTOR, _Z, f'detector_rail[shape=east_west,powered={powered}]')


def _outputs(s, label, detected, analog):
    comparator = f'comparator[facing=north,powered={"true" if analog else "false"}]'
    s.observe(label, s.test(' '.join((
        _detector(detected), _condition(_DETECTOR, _Z + 1, comparator),
        _condition(_DETECTOR, _Z + 2, f'redstone_wire[power={analog}]'),
    ))), True)


def _extension(s, label, active):
    # The detector directly powers the next rail. Eight more rails carry power
    # from there, crossing the border; the ninth is present but must not be powered.
    s.observe(label, s.test(' '.join(
        _condition(x, _Z, _rail('true' if active and x < _END else 'false'))
        for x in range(_DETECTOR + 1, _END + 1)
    )), True)


def _launch_power(s, powered):
    block = 'redstone_block' if powered else 'stone'
    s.cmd(f'setblock {_START} {_Y - 1} {_Z} minecraft:{block}')


def _cart_x(s):
    return float(s.data(f'entity {_CART}', 'Pos[0]').removesuffix('d'))


def _pass(s, label, full_slots, output):
    cargo = ','.join(f'{{Slot:{slot}b,id:"minecraft:stone",count:64}}' for slot in range(full_slots))
    s.cmd(f'summon minecraft:chest_minecart {_START + .5} {_Y + .0625} {_Z + .5} '
          f'{{Tags:["rail_freight"],Items:[{cargo}]}}')
    yield 4
    s.observe(f'{label}-stationary-with-launch-off', abs(_cart_x(s) - (_START + .5)) < .1, True)
    _outputs(s, f'{label}-off-detector-has-no-output', 'false', 0)

    _launch_power(s, True)
    for elapsed in range(1, 25):
        yield 1
        if s.test(_detector('true')):
            break
    else:
        raise AssertionError(f'{label} chest minecart never activated detector (x={_cart_x(s)})')

    s.observe(f'{label}-detection-tick', elapsed, 11)
    yield 2  # Allow the comparator to read the passing cart before it clears the detector.
    _outputs(s, f'{label}-detector-and-comparator-output', 'true', output)
    _extension(s, f'{label}-powered-rail-range-stops-at-ninth', True)

    yield 17
    s.observe(f'{label}-detector-latched-until-tick-19', s.test(_detector('true')), True)
    yield 1
    s.observe(f'{label}-detector-releases-at-tick-20', s.test(_detector('false')), True)
    yield 2  # Propagate the comparator's falling edge.
    departed_x = _cart_x(s)
    s.note('rail-trip', load=label, activation_steps=elapsed, departed_x=departed_x)
    s.observe(f'{label}-one-cart-crossed-the-border',
              [s.count(_FREIGHT), departed_x >= _X + 128], [1, True])
    _outputs(s, f'{label}-departure-clears-detector-and-comparator', 'false', 0)
    _extension(s, f'{label}-departure-unpowers-all-extension-rails', False)
    s.cmd(f'kill {_CART}')
    _launch_power(s, False)


def stages(s):
    force_active(s, _START - 1, _Z, _END, _Z + 2)
    yield 0

    s.fill('minecraft:stone', _START - 1, _Y - 1, _Z, _END, _Y - 1, _Z + 2)
    # A solid block behind the first powered rail sends the cart east.
    s.cmd(f'setblock {_START - 1} {_Y} {_Z} minecraft:stone')
    s.fill(f'minecraft:{_rail("false")}', _START, _Y, _Z, _START + 1, _Y, _Z)
    s.cmd(f'setblock {_DETECTOR - 1} {_Y} {_Z} minecraft:rail[shape=east_west]')
    s.cmd(f'setblock {_DETECTOR} {_Y} {_Z} minecraft:detector_rail[shape=east_west]')
    s.fill(f'minecraft:{_rail("false")}', _DETECTOR + 1, _Y, _Z, _END, _Y, _Z)
    s.cmd(f'setblock {_DETECTOR} {_Y} {_Z + 1} minecraft:comparator[facing=north]')
    s.cmd(f'setblock {_DETECTOR} {_Y} {_Z + 2} minecraft:redstone_wire')
    _outputs(s, 'unoccupied-detector-and-comparator-idle', 'false', 0)
    _extension(s, 'unoccupied-extension-rails-idle', False)

    # The empty cart still powers the rails; fourteen full slots give comparator strength eight.
    yield from _pass(s, 'empty-cart', 0, 0)
    yield from _pass(s, 'loaded-cart', 14, 8)

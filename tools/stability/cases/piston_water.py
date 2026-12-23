"""A pending water tick and a horizontal piston race at a restored trapdoor."""

_Y, _Z = 80, -129
_EARLY = 128 + 32768 - 1  # Horizontal piston pushes across a region edge.
_LATE, _LONG = _EARLY + 3, _EARLY + 6


def _put(s, x, dy, dz, block, *, strict=False):
    s.cmd(f'setblock {x} {_Y + dy} {_Z + dz} minecraft:{block}' + (' strict' if strict else ''))


def _check(s, label, x, landing, adjacent):
    s.observe(label, s.test(f'if block {x} {_Y} {_Z} minecraft:{landing} '
                            f'if block {x} {_Y} {_Z + 1} minecraft:{adjacent}'), True)


def stages(s):
    s.force(_EARLY - 1, _Z - 1, _LONG + 1, _Z + 2)
    yield 0
    for x in (_EARLY, _LATE, _LONG):
        s.cmd(f'fill {x - 1} {_Y - 2} {_Z - 1} {x + 1} {_Y + 2} {_Z + 2} minecraft:glass strict')
        _put(s, x, -2, 0, 'soul_sand', strict=True)
        _put(s, x, -1, 0, 'bubble_column[drag=false]', strict=True)
        _put(s, x, 0, 1, 'tripwire', strict=True)
        _put(s, x, 1, 0, 'spruce_trapdoor[facing=east,half=top,open=true,waterlogged=true]', strict=True)
        _put(s, x, 2, 0, 'sticky_piston[facing=down]', strict=True)
        if x != _LONG:
            _put(s, x, 3, 0, 'observer[facing=up]', strict=True)
            _put(s, x + 1, 0, 0, 'piston[facing=west]', strict=True)
            _put(s, x - 1, 0, 0, 'air', strict=True)
    yield 12

    # Water due at +5 vs +6. The two short pulses both start moving at +2.
    for x in (_EARLY, _LONG):
        _put(s, x, 0, 0, 'water')
    for x in (_EARLY, _LATE):
        _put(s, x, 4, 0, 'stone')
    _put(s, _LONG, 3, 0, 'redstone_block')
    yield 1
    _put(s, _LATE, 0, 0, 'water')
    yield 1
    for x in (_EARLY, _LATE):
        _check(s, f'push-{x}', x, 'moving_piston', 'tripwire')
    yield 2
    # Early completion keeps waterlogging. Normal completion clears it.
    _check(s, 'normal', _LONG, 'spruce_trapdoor[waterlogged=false]', 'tripwire')
    for x in (_EARLY, _LATE):
        _check(s, f'short-{x}', x, 'spruce_trapdoor[waterlogged=true]', 'tripwire')
        _put(s, x + 1, 1, 0, 'redstone_block')
    yield 1
    # Vanilla consumes the pending tick before the horizontal block event.
    _check(s, 'water-before-motion', _EARLY, 'moving_piston', 'water')
    _check(s, 'motion-before-water', _LATE, 'moving_piston', 'tripwire')
    yield 5
    _check(s, 'early-drained', _EARLY, 'piston_head', 'air')
    _check(s, 'late-intact', _LATE, 'piston_head', 'tripwire')
    _check(s, 'normal-intact', _LONG, 'spruce_trapdoor[waterlogged=false]', 'tripwire')

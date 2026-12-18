"""The eighth falling edge burns out just one torch; its pending restart survives quiet ticks."""

_Y = 80
_X_EDGE = 128 + 8192
_SUPPORT_X, _LAMP_X = _X_EDGE - 1, _X_EDGE + 1
_BURNOUT_Z, _CONTROL_Z = 126, 130
_ROWS = (_BURNOUT_Z, _CONTROL_Z)


def _input(s, z, on):
    # Weak power on the other side of a solid block cannot invert a wall torch.
    s.cmd(f'setblock {_SUPPORT_X} {_Y} {z} ' + ('redstone_block' if on else 'stone'))


def _lit(s, z):
    return s.test(f'if block {_X_EDGE} {_Y} {z} redstone_wall_torch[facing=east,lit=true]')


def _pair(s):
    return [_lit(s, z) for z in _ROWS]


def stages(s):
    # Each torch and its support straddle the X edge. The two rows have
    # identical starting histories on opposite sides of Z=128.
    s.force(_SUPPORT_X - 1, _BURNOUT_Z, _LAMP_X, _CONTROL_Z)
    yield 0

    for z in _ROWS:
        _input(s, z, False)
        s.cmd(f'setblock {_X_EDGE} {_Y} {z} redstone_wall_torch[facing=east]')
        s.cmd(f'setblock {_LAMP_X} {_Y} {z} redstone_lamp')
    yield 3
    s.observe('both-start-lit', _pair(s), [True, True])
    for i in range(7):
        for z in _ROWS:
            _input(s, z, True)
        yield 2
        low = _pair(s)
        for z in _ROWS:
            _input(s, z, False)
        yield 2
        s.observe(f'complete-inversion-{i}', [low, _pair(s)], [[False, False], [True, True]])
    _input(s, _BURNOUT_Z, True)
    yield 2
    _input(s, _BURNOUT_Z, False)
    yield 2
    s.observe('eighth-off-edge', _pair(s), [False, True])
    yield 2
    s.observe('only-burnt-out-lamp-off', s.test(
        f'if block {_LAMP_X} {_Y} {_BURNOUT_Z} redstone_lamp[lit=false] '
        f'if block {_LAMP_X} {_Y} {_CONTROL_Z} redstone_lamp[lit=true]'), True)
    yield 155
    s.observe('still-off-at-159', _pair(s), [False, True])
    yield 1
    s.observe('relights-at-160', _pair(s), [True, True])
    s.observe('lamp-powered-again', s.test(
        f'if block {_LAMP_X} {_Y} {_BURNOUT_Z} redstone_lamp[lit=true]'), True)
    for z in _ROWS:
        _input(s, z, True)
    yield 2
    s.observe('new-off-edge', _pair(s), [False, False])
    for z in _ROWS:
        _input(s, z, False)
    yield 2
    s.observe('old-history-expired', _pair(s), [True, True])

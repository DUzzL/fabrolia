"""Cold-load primed TNT and a TNT cart: same countdown, different explosion ticks."""

from cases._entity_clock import force_active

_AREA = (2044, 17, 2051, 45)
_BOMB = 'entity @e[type=tnt,limit=1]'
_CART = 'entity @e[type=tnt_minecart,limit=1]'


def _fuses(s):
    return [int(s.data(target, 'fuse').removesuffix('s')) for target in (_BOMB, _CART)]


def _ids(s):
    return [s.data(target, 'UUID') for target in (_BOMB, _CART)]


def _counts(s):
    return [s.count('type=tnt'), s.count('type=tnt_minecart')]


def _glass(s, label, first, second):
    s.observe(label, s.test(f'if block 2048 80 21 {first} if block 2048 80 41 {second}'), True)


def run(s):
    bounds = force_active(s, *_AREA)
    s.cmd('tick freeze')
    for z in (21, 41):
        s.fill('obsidian', 2045, 79, z - 2, 2050, 79, z + 2)
        s.cmd(f'setblock 2048 80 {z} glass')
    s.cmd('setblock 2047 80 21 tnt')
    s.cmd('setblock 2047 79 41 glass')  # Destructible, protected only by the rail above.
    s.cmd('setblock 2047 80 41 activator_rail[shape=north_south]')
    s.cmd('summon tnt_minecart 2047.5 80.0625 41.5')
    s.step(2)
    s.observe('inert-cart', [s.data(_CART, 'fuse'), _counts(s)], ['-1', [0, 1]])
    s.cmd('setblock 2046 80 41 redstone_block')
    s.cmd('setblock 2046 80 21 redstone_block')
    s.cmd('setblock 2046 80 21 air')
    s.step(70)
    s.observe('ten-ticks-left', _fuses(s), [10, 10])
    identities = _ids(s)
    _glass(s, 'before-shutdown', 'glass', 'glass')
    s.cmd('forceload remove ' + bounds)
    s.restart()
    s.observe('not-ticking-at-startup', s.test('unless loaded 2047 80 21 unless loaded 2047 80 41'), True)
    s.cmd('tick freeze')
    try:
        s.force(*_AREA)
        s.until(lambda: _counts(s) == [1, 1], 'Did not reload exactly one TNT and one minecart')
        s.observe('same-entities', _ids(s) == identities, True)
        s.observe('same-fuses', _fuses(s), [10, 10])
        s.observe('cart-still-on-powered-rail', s.test(
            'if block 2047 80 41 activator_rail[powered=true] positioned 2047.5 80 41.5 '
            'if entity @e[type=tnt_minecart,distance=..0.2]'), True)
        s.step(9)
        s.observe('no-rearming-on-powered-rail', _fuses(s), [1, 1])
        _glass(s, 'last-safe-tick', 'glass', 'glass')
        s.step()
        # PrimedTnt decrements before testing. MinecartTNT tests before decrementing.
        s.observe('cart-has-one-extra-tick', [_counts(s), s.data(_CART, 'fuse')], [[0, 1], '0'])
        _glass(s, 'only-first-glass-breaks', 'air', 'glass')
        s.step()
        _glass(s, 'both-blasts-crossed-boundary', 'air', 'air')
        s.observe('no-entities-after-blasts', _counts(s), [0, 0])
        s.observe('cart-preserves-rail-and-base', s.test(
            'if block 2047 80 41 activator_rail if block 2047 79 41 glass'), True)
        s.step(5)
        s.observe('no-late-reload', _counts(s), [0, 0])
    finally:
        s.cmd('tick unfreeze')

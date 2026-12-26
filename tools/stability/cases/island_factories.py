"""Two observer clocks feed across region edges while a third player joins and splits the islands."""

from cases.players import BRIDGE, EAST, WEST, Y, Z, _island_progress

CLIENTS = 3
# Dropper west of each border, barrel east. Different payloads catch cross-talk.
LINES = ((WEST - 8, 'amethyst_shard'), (EAST - 8, 'lapis_lazuli'))
STOCK = 24
PACK = {'data/regression/function/launch.mcfunction': '\n'.join(
    command for x, _ in LINES for command in (
        f'setblock {x-2} 80 {Z} observer[facing=west] strict',
        f'setblock {x-3} 80 {Z} glass',
        f'setblock {x-3} 80 {Z} observer[facing=east] strict',
    )
)}


def _received(s, x):
    if not s.test(f'if data block {x} 80 {Z} Items[0]'):
        return 0
    return int(s.data(f'block {x} 80 {Z}', 'Items[0].count'))


def _progress(s, label):
    # Start the measurement after the ownership change, not during the teleport.
    previous = [_received(s, x) for x, _ in LINES]
    def moving():
        totals = [_received(s, x) for x, _ in LINES]
        if all(n > before for n, before in zip(totals, previous)):
            return totals
    totals = s.until(moving, f'{label}: a clock stopped delivering after {previous}')
    s.note('factory-progress', phase=label, before=previous, received=totals)
    s.observe(label + '-both-lines-running', all(n < STOCK for n in totals), True)


def run(s):
    west, east, bridge = s.names
    for player, x, z in ((west, WEST, Z), (east, EAST, Z), (bridge, WEST, Z + 4)):
        s.move(player, x, z, Y)
    split = ((west, bridge), (east,))
    _island_progress(s, 'before', split)
    for x, _ in LINES:
        s.until(lambda: s.test(f'if loaded {x-3} 80 {Z} if loaded {x} 80 {Z}'), 'Factory not ticking')
        s.cmd(f'setblock {x} 80 {Z} barrel')
        s.cmd(f'setblock {x-1} 80 {Z} dropper[facing=east]')

    for wave in range(s.rounds):
        for x, item in LINES:
            s.cmd(f'item replace block {x} 80 {Z} container.0 with air')
            s.cmd(f'item replace block {x-1} 80 {Z} container.0 with {item} {STOCK}')
        s.cmd('function regression:launch')
        _progress(s, f'{wave}-apart')
        s.move(bridge, BRIDGE, Z + 4, Y)
        _island_progress(s, 'joined', (tuple(s.names),))
        _progress(s, f'{wave}-joined')
        s.move(bridge, WEST, Z + 4, Y)
        _island_progress(s, 'separated', split)
        _progress(s, f'{wave}-separated')
        s.until(lambda: all(_received(s, x) >= STOCK for x, _ in LINES), 'Missing payload after split')
        for x, _ in LINES:
            s.cmd(f'setblock {x-3} 80 {Z} air')
        s.wait_ticks(10)
        for x, item in LINES:
            s.observe(f'{wave}-{item}-exactly-once', s.test(
                f'unless data block {x-1} 80 {Z} Items[0] unless data block {x} 80 {Z} Items[1] '
                f'if items block {x} 80 {Z} container.0 {item}[count~{STOCK}] '
                f'if block {x-2} 80 {Z} observer[powered=false]'), True)
        s.observe(f'{wave}-no-strays', s.count('type=item'), 0)

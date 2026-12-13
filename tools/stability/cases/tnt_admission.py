"""Compare the first entity tick and the eightieth blast tick immediately after /execute if loaded."""

from cases._entity_clock import clock_command

# Two chunk columns on opposite sides of X=128. Keep sites a chunk apart so an
# early explosion cannot prime or move another site's charges or item clocks.
ROWS = range(24, 600, 16)
PACK = {'data/admission/function/prime.mcfunction': '\n'.join(
    command for z in ROWS for command in (
        clock_command(119, z), clock_command(135, z),
        f'fill 124 79 {z-3} 131 79 {z+3} obsidian',
        f'setblock 127 80 {z} tnt', f'setblock 128 80 {z} tnt',
        f'setblock 126 80 {z} redstone_block', f'setblock 126 80 {z} air',
    )
) + '\ntag @e[type=tnt] add primary'}


def admission_warning(profile, reference, observed):
    if profile not in ('c2me', 'lithium', 'stack'):
        return None
    key = 'first-tick-and-blasts'
    if key not in observed or {**reference, key: observed[key]} != observed:
        return None

    first, blasts = observed[key]
    n = len(ROWS)
    started = first['advanced']
    items = first['items-advanced']
    # Each primary shares a chunk with one item clock. The other column
    # can start independently. Only late starts explain this blast deficit.
    if not (0 <= started <= n and first['unticked'] == n - started
            and started <= items <= n + started and items < 2*n):
        return None
    if blasts != {'primaries-due': started, 'primaries-left': n - started, 'chain-charges': started}:
        return None
    return (f'C2ME: /execute if loaded preceded entity ticking. '
            f'First tick: {started}/{n} TNT, {items}/{2*n} items; {started}/{n} blasts on tick 80.')


def run(s):
    # Unlike tnt_chain we must not wait for entity progression here. Probe
    # the admission of fresh chunks, not the correctness of a running fuse.
    s.force(112, 16, 143, ROWS[-1] + 7)
    s.cmd('tick freeze')
    try:
        n = len(ROWS)
        s.cmd('function admission:prime')
        s.observe('ready-at-zero', [s.count('type=tnt,tag=primary,nbt={fuse:80s}'),
                                    s.count('type=item,tag=activation,nbt={Age:10s}')], [n, 2*n])
        s.step()
        first = {'advanced': s.count('type=tnt,tag=primary,nbt={fuse:79s}'),
                 'unticked': s.count('type=tnt,tag=primary,nbt={fuse:80s}'),
                 'items-advanced': s.count('type=item,tag=activation,nbt={Age:11s}')}
        s.note('first-tick', **first)
        s.check(first['items-advanced'] + s.count('type=item,tag=activation,nbt={Age:10s}') == 2*n,
                'Missing, duplicated or over-ticked item clocks on tick 1')
        s.step(78)
        due = s.count('type=tnt,tag=primary,nbt={fuse:1s}')
        s.step()
        blasts = {'primaries-due': due, 'primaries-left': s.count('type=tnt,tag=primary'),
                  'chain-charges': s.count('type=tnt,tag=!primary')}
        s.note('blast-tick', **blasts)
        s.observe('first-tick-and-blasts', [first, blasts])
        if s.profile == 'vanilla':
            s.check(first == {'advanced': n, 'unticked': 0, 'items-advanced': 2*n}
                    and blasts == {'primaries-due': n, 'primaries-left': 0, 'chain-charges': n},
                    f'Invalid vanilla reference: {first}, {blasts}')
        if first['items-advanced'] < 2*n:
            s.check(s.count('type=item,tag=activation') == 2*n
                    and not s.count('type=item,tag=activation,nbt={Age:10s}'),
                    'Item clocks missing or still stalled on tick 80')
        if blasts['primaries-left']:
            # A late fuse must still run to completion. Check each later
            # cohort before the randomly shortened secondary fuses expire.
            remaining = blasts['primaries-left']
            for _ in range(79):
                due = s.count('type=tnt,tag=primary,nbt={fuse:1s}')
                s.cmd('tag @e[type=tnt,tag=!primary] add counted')
                s.step()
                remaining -= due
                s.check(s.count('type=tnt,tag=primary') == remaining
                        and s.count('type=tnt,tag=!primary,tag=!counted') == due,
                        'Delayed TNT did not ignite its chain on the expected fuse tick')
                if not remaining:
                    break
            s.check(remaining == 0, 'Primary fuses stalled after admission')
    finally:
        s.cmd('tick unfreeze')

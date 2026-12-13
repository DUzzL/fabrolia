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
        s.step(78)
        due = s.count('type=tnt,tag=primary,nbt={fuse:1s}')
        s.step()
        blasts = {'primaries-due': due, 'primaries-left': s.count('type=tnt,tag=primary'),
                  'chain-charges': s.count('type=tnt,tag=!primary')}
        s.note('blast-tick', **blasts)
        s.observe('first-tick-and-blasts', [first, blasts], [
            {'advanced': n, 'unticked': 0, 'items-advanced': 2*n},
            {'primaries-due': n, 'primaries-left': 0, 'chain-charges': n},
        ])
    finally:
        s.cmd('tick unfreeze')

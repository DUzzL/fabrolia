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
) + '\ntag @e[type=tnt] add primary\nscoreboard objectives add clock dummy\nscoreboard objectives add elapsed dummy'}
# A west clock and its primary tick together: Age + fuse must stay 10 + 80.
# Match on Z, not global counts: delays in different rows cannot cancel out.
PACK['data/admission/function/clocks.mcfunction'] = """\
execute as @e[type=item,tag=activation] store result score @s clock run data get entity @s Age
execute as @e[type=tnt,tag=primary] store result score @s clock run data get entity @s fuse
execute as @e[type=tnt,tag=primary] at @s positioned 119.5 110 ~ run scoreboard players operation @s clock += @e[type=item,tag=activation,distance=..1] clock
"""


def admission_warning(profile, reference, observed):
    if profile not in ('c2me', 'lithium', 'stack'):
        return None
    key = 'first-tick-and-blasts'
    if key not in reference or key not in observed or {**reference, key: observed[key]} != observed:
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


def _check_clocks(s):
    s.cmd('function admission:clocks')
    s.check(s.count('type=tnt,tag=primary,scores={clock=90}') == len(ROWS),
            'A primary and its own item clock advanced by different amounts')


def _blast_step(s, remaining):
    due = s.count('type=tnt,tag=primary,nbt={fuse:1s}')
    if due:
        s.cmd('execute at @e[type=tnt,tag=primary,nbt={fuse:1s}] positioned 119.5 110 ~ '
              'run tag @e[type=item,tag=activation,tag=!paired,distance=..1] add due')
    s.step()
    left = s.count('type=tnt,tag=primary')
    chains = s.count('type=tnt,tag=!primary,tag=!counted')
    s.check(left == remaining - due and chains == due,
            f'Expected {remaining - due} primaries and {due} new chains; got {left} and {chains}')
    if due:
        s.cmd('execute as @e[type=item,tag=due] at @s positioned 128.5 80 ~ '
              'if entity @e[type=tnt,tag=!primary,tag=!counted,distance=..1] run tag @s add paired')
        # Only the secondary explosion can break this glass.
        s.cmd('execute at @e[type=item,tag=due] run setblock 129 80 ~ glass')
        s.cmd('execute as @e[type=item,tag=due,tag=paired] at @s if block 129 80 ~ glass run tag @s add witness')
        s.check(s.count('type=item,tag=due,tag=witness') == due, 'Missing secondary TNT or glass in a due row')
        s.cmd('tag @e[type=item,tag=due] remove due')
        s.cmd('tag @e[type=tnt,tag=!primary] add counted')
    return {'primaries-due': due, 'primaries-left': left, 'chain-charges': chains}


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
        _check_clocks(s)
        s.cmd('tag @e[type=item,tag=activation,nbt={Age:11s}] add started')
        s.check(first['items-advanced'] + s.count('type=item,tag=activation,nbt={Age:10s}') == 2*n,
                'Missing, duplicated or over-ticked item clocks on tick 1')
        s.step(78)
        _check_clocks(s)
        s.check(s.count('type=item,tag=activation,tag=started,scores={clock=89}') == first['items-advanced']
                and s.count('type=item,tag=activation,tag=!started,scores={clock=11..88}') == 2*n - first['items-advanced'],
                'A clock was lost, stalled or advanced too far before the first blast')
        blasts = _blast_step(s, n)
        s.note('blast-tick', **blasts)
        s.observe('first-tick-and-blasts', [first, blasts])
        if s.profile == 'vanilla':
            s.check(first == {'advanced': n, 'unticked': 0, 'items-advanced': 2*n}
                    and blasts == {'primaries-due': n, 'primaries-left': 0, 'chain-charges': n},
                    f'Invalid vanilla reference: {first}, {blasts}')
        remaining = blasts['primaries-left']
        elapsed = 1
        while remaining and elapsed < 80:
            remaining = _blast_step(s, remaining)['primaries-left']
            elapsed += 1
        s.check(remaining == 0, 'Primary fuses stalled after admission')

        # Blast-primed fuses last at most 29 ticks. All 72 clocks must keep
        # ticking from the last pre-blast sample, including the east column.
        s.step(30)
        s.cmd('execute as @e[type=item,tag=paired] at @s if block 129 80 ~ air run tag @s add cleared')
        s.cmd('execute as @e[type=item,tag=activation] store result score @s elapsed run data get entity @s Age')
        s.cmd('execute as @e[type=item,tag=activation] run scoreboard players operation @s elapsed -= @s clock')
        s.observe('after-chains', [s.count('type=tnt'), s.count('type=item,tag=cleared'),
                                   s.count('type=item,tag=activation'),
                                   s.count(f'type=item,tag=activation,scores={{elapsed={elapsed + 30}}}')],
                  [0, n, 2*n, 2*n])
    finally:
        s.cmd('tick unfreeze')

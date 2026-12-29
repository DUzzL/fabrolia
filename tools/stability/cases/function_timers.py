"""A later timer observes the island body of a loop due on the same tick."""

PACK = {
    'data/timers/function/loop.mcfunction': (
        'execute as @e[type=marker] run tag @s add ready\n'
        'schedule function timers:loop 1t replace\n'
    ),
    'data/timers/function/read.mcfunction': (
        'execute if entity @e[type=marker,tag=ready] run scoreboard players set #seen timers 1\n'
    ),
}


def run(s):
    if s.profile != 'vanilla':
        s.cmd('fabrolia functions plan')
    s.force(8, 24, 8, 24)
    s.cmd('summon marker 8 -63 24')
    s.cmd('scoreboard objectives add timers dummy')
    s.cmd('scoreboard players set #seen timers 0')
    s.wait_ticks(10)
    s.cmd('tick freeze')
    try:
        s.cmd('schedule function timers:loop 2t')
        s.cmd('schedule function timers:read 2t')
        s.step(2)
        s.observe('loop-before-reader', [s.count('type=marker,tag=ready'), s.score('#seen', 'timers')], [1, 1])
    finally:
        s.cmd('tick unfreeze')

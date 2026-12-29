"""A reload from the load tag must not discard the first new tick tag."""

PACK = {
    'data/minecraft/tags/function/load.json': '{"values":["generation:load"]}',
    'data/minecraft/tags/function/tick.json': '{"values":["generation:tick"]}',
    'data/generation/function/tick.mcfunction': 'execute as @e[type=marker] run scoreboard players add @s heads 1\n',
    'data/generation/function/load.mcfunction': (
        'scoreboard players add #loads heads 1\n'
        'execute if data storage generation:state armed run function generation:again\n'
    ),
    'data/generation/function/again.mcfunction': 'data remove storage generation:state armed\nreload\n',
}


def run(s):
    if s.profile != 'vanilla':
        s.cmd('fabrolia functions plan')
    s.force(8, 24, 8, 24)
    s.cmd('scoreboard objectives add heads dummy')
    s.cmd('summon marker 8 -63 24')
    s.wait_ticks(10)
    s.cmd('tick freeze')
    try:
        s.cmd('scoreboard players set #loads heads 0')
        s.cmd('scoreboard players set @e[type=marker] heads 0')
        s.cmd('data modify storage generation:state armed set value 1b')
        s.cmd('reload')
        trace = []
        start = s.ticks()
        for tick in range(start + 1, start + 4):
            s.cmd('tick step 1')
            # During the nested reload the server pumps RCON into the open function context.
            # Wait for the complete tick, not an empty mid-reload command response.
            s.until(lambda: s.cmd('time query gametime') == f'The game time is {tick} tick(s)', 'reload tick')
            trace.append([s.score('#loads', 'heads'), s.score('@e[type=marker,limit=1]', 'heads')])
        s.observe('loads-and-heads', trace, [[1, 1], [2, 2], [2, 3]])
    finally:
        s.cmd('tick unfreeze')

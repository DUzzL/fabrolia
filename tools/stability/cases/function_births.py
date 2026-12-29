"""A command block summons after the tick tag, even for Main-ticked entities."""

PACK = {
    'data/minecraft/tags/function/tick.json': '{"values":["birth:tick"]}',
    'data/birth/function/tick.mcfunction': 'execute as @e[type=wither] run tag @s add seen\n',
}


def run(s):
    if s.profile != 'vanilla':
        s.cmd('fabrolia functions plan')
    s.force(8, 24, 8, 24)
    s.wait_ticks(10)
    s.cmd('tick freeze')
    try:
        s.cmd('setblock 12 -63 24 command_block{auto:1b,Command:"summon wither 8 -60 24 {NoAI:1b,NoGravity:1b}"}')
        s.step()
        s.check(s.count('type=wither') == 1, 'Wither not summoned')
        first = s.count('type=wither,tag=seen')
        s.step()
        s.observe('selected', [first, s.count('type=wither,tag=seen')], [0, 1])
    finally:
        s.cmd('tick unfreeze')

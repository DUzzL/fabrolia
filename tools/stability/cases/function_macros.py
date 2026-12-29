"""A macro in a fork cannot change the selector's already chosen subjects."""

PACK = {
    'data/minecraft/tags/function/tick.json': '{"values":["fork:tick"]}',
    'data/fork/function/tick.mcfunction': 'execute as @e[tag=ready] run function fork:consume {t:"done"}\n',
    'data/fork/function/consume.mcfunction': '$tag @s add $(t)\ntag @e[tag=ready] remove ready\n',
}


def run(s):
    if s.profile != 'vanilla':
        s.cmd('fabrolia functions plan')
    # More islands than workers: the first macro runs before at least one selector opens.
    sites = [8 + 768 * i for i in range(6)]
    for x in sites:
        s.force(x, 24, x, 24)
        s.cmd(f'summon marker {x} -63 24')
    s.wait_ticks(10)
    s.cmd('tick freeze')
    try:
        s.cmd('tag @e[type=marker] add ready')
        s.step()
        s.observe('selected-before-call', s.count('type=marker,tag=done'), len(sites))
    finally:
        s.cmd('tick unfreeze')

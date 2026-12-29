"""The granting function's next command sees the advancement reward."""

CLIENTS = 1
PACK = {
    'data/minecraft/tags/function/tick.json': '{"values":["reward:tick"]}',
    'data/reward/advancement/granted.json': (
        '{"criteria":{"never":{"trigger":"minecraft:impossible"}},'
        '"rewards":{"function":"reward:apply"}}'
    ),
    'data/reward/function/tick.mcfunction': 'execute as @a[tag=grant] run function reward:grant\n',
    'data/reward/function/grant.mcfunction': (
        'advancement grant @s only reward:granted\n'
        'execute if entity @s[tag=done] run tag @s add seen\n'
        'tag @s remove grant\n'
    ),
    'data/reward/function/apply.mcfunction': 'tag @s add done\nsetblock 8 -63 24 emerald_block\n',
}


def run(s):
    if s.profile != 'vanilla':
        s.cmd('fabrolia functions plan')
    s.move(s.names[0], 12, y=-63)
    s.wait_ticks(15)
    s.cmd('tag @a add grant')
    s.until(lambda: s.test('if block 8 -63 24 emerald_block if entity @a[tag=done,tag=!grant]'),
            'reward applied and grant returned')
    s.observe('continuation', s.test('if entity @a[tag=seen]'), True)

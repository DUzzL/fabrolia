"""3.3.0-pre3 known issue: a one-shot enchanted-boots warp moves its own wearer."""

from cases.enchantments import equip, pack

CLIENTS = 2
PACK = pack('''\
execute if entity @s[tag=armed] run scoreboard players add #warps visits 1
execute if entity @s[tag=armed] run tp @s 4097.5 -63 24.5
tag @s remove armed
''')


def run(s):
    player, anchor = s.names
    s.move(anchor, 4096, 24, -63)
    s.cmd('scoreboard objectives add visits dummy')
    s.cmd('scoreboard players set #warps visits 0')
    s.cmd(f'tag {player} add armed')
    s.wait_ticks(10)
    s.check(not s.test(f'as {player} at @s if entity @a[name={anchor},distance=..3]'), 'Already at destination')
    equip(s, player)
    s.until(lambda: s.test(f'as {player} at @s if entity @a[name={anchor},distance=..3]'), 'Warp never landed')
    s.wait_ticks(6)
    s.observe('one-warp', s.score('#warps', 'visits'), 1)
    s.observe('disarmed', s.count('type=player,tag=armed'), 0)
    s.observe('online', s.count('type=player'), 2)

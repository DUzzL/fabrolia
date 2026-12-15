"""f0a0efe: a worn enchantment runs a non-local function during an entity tick."""

import json

CLIENTS = 2


def pack(body):
    cost = {'base': 1, 'per_level_above_first': 0}
    enchantment = {
        'description': 'Witness', 'supported_items': 'minecraft:iron_boots', 'slots': ['feet'],
        'weight': 1, 'max_level': 1, 'min_cost': cost, 'max_cost': cost, 'anvil_cost': 1,
        'effects': {'minecraft:tick': [{'effect': {'type': 'minecraft:run_function', 'function': 'witness:pulse'}}]},
    }
    return {'data/witness/enchantment/pulse.json': json.dumps(enchantment),
            'data/witness/function/pulse.mcfunction': body}


PACK = pack('scoreboard players add #shared ticks 1\nscoreboard players add @s ticks 1\n')


def equip(s, name):
    boots = 'minecraft:iron_boots[minecraft:enchantments={"witness:pulse":1}]'
    s.cmd(f'item replace entity {name} armor.feet with {boots}')
    s.check(s.test(f'if items entity {name} armor.feet minecraft:iron_boots'), 'Enchanting failed')


def run(s):
    s.cmd('scoreboard objectives add ticks dummy')
    s.cmd('scoreboard players set #shared ticks 0')
    s.cmd('scoreboard players set @a ticks 0')
    for i, player in enumerate(s.names):
        s.move(player, 4096*i, 24, -63)
    s.wait_ticks(8)
    for player in s.names:
        equip(s, player)
    for player in s.names:
        s.until(lambda: s.score(player, 'ticks') >= 5, f'Missing tick effects on {player}')
        s.cmd(f'item replace entity {player} armor.feet with minecraft:air')
    s.wait_ticks(3)
    per_player = [s.score(p, 'ticks') for p in s.names]
    total = s.score('#shared', 'ticks')
    s.check(min(per_player) >= 5, 'Tick was not observed on both wearers')
    s.observe('all-callbacks-accounted-for', total == sum(per_player), True)
    s.wait_ticks(6)
    s.observe('tick-stops-when-unequipped', [s.score(p, 'ticks') for p in s.names] == per_player
              and s.score('#shared', 'ticks') == total, True)

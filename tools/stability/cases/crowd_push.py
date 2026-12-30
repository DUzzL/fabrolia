"""Contacts between mobs, vehicles and projectiles take effect at the same place in the tick as in vanilla."""

from cases._entity_clock import force_active

CLIENTS = 0


def run(s):
    force_active(s, 0, 0, 15, 47)
    s.cmd('tick freeze')
    s.cmd('gamerule max_entity_cramming 0')
    # Leave AI on so mobs travel, but remove walking input.
    still = 'NoGravity:1b,attributes:[{id:"minecraft:movement_speed",base:0.0d}]'
    rider = f'{{id:"minecraft:pig",{still}}}'

    def add(kind, tag, x, y, z, nbt=still):
        s.cmd(f'summon {kind} {x} {y} {z} {{Tags:["{tag}"],{nbt}}}')

    def seen(tag, field, axis=0):
        value = s.data(f'entity @e[tag={tag},limit=1]', f'{field}[{axis}]')
        return round(float(value.removesuffix('d')), 4)

    # Cows are 0.9 blocks wide. The first push separates them before the second one looks for contacts.
    add('cow', 'first', 4.0, 80, 4)
    add('cow', 'second', 4.875, 80, 4)
    # A full boat pushes the cow after it in the list.
    add('oak_boat', 'full', 4.0, 80, 12, f'NoGravity:1b,Passengers:[{rider},{rider}]')
    add('cow', 'beside', 5.1, 80, 12)
    # A cow stops at the place a moving boat has already reached.
    add('oak_boat', 'moving', 6.0, 80, 20, f'NoGravity:1b,Motion:[0.5d,0.0d,0.0d],Passengers:[{rider},{rider}]')
    add('cow', 'behind', 4.8, 80, 20, f'Motion:[0.4d,0.0d,0.0d],{still}')
    # An empty minecart comes before the golem in the list.
    add('minecart', 'cart', 4.0, 80, 28, 'NoGravity:1b,Motion:[0.3d,0.0d,0.0d]')
    add('iron_golem', 'golem', 5.15, 80, 28)
    # The upper pig falls into the section in which the lower one searches.
    add('pig', 'upper', 4.0, 80.05, 36, f'Motion:[0.0d,-0.2d,0.0d],{still}')
    add('pig', 'lower', 4.4, 79.0, 36)
    # The arrow is older than the cow, so the cow already moves with the knockback.
    add('arrow', 'arrow', 11.5, 81, 4, 'NoGravity:1b,damage:1.0d,Motion:[1.0d,0.0d,0.0d]')
    add('cow', 'hit', 12.0, 80, 4)
    # The sand becomes a block before the cow behind it in the list walks into that place.
    s.cmd('fill 10 79 12 14 79 12 stone')
    add('falling_block', 'sand', 12.5, 80.02, 12.5, 'BlockState:"minecraft:sand",Time:1')
    add('cow', 'stopped', 11.4, 80, 12.5, f'Motion:[0.5d,0.0d,0.0d],{still}')
    # The boat picks up a pig that has already had its turn. The pig still gets its rider tick.
    add('pig', 'mounted', 4.0, 80, 44)
    add('oak_boat', 'taker', 4.6, 80, 44, 'NoGravity:1b')
    add('item', 'last_chance', 9, 80, 36, 'NoGravity:1b,Age:5998s,PickupDelay:0s,'
        'Motion:[4.0d,0.0d,0.0d],Item:{id:"minecraft:iron_sword",count:1}')
    add('husk', 'catcher', 13, 80, 36, 'NoGravity:1b,NoAI:1b,PersistenceRequired:1b,CanPickUpLoot:1b')
    s.step()

    for tag in ('first', 'second', 'beside', 'behind', 'golem', 'upper', 'lower', 'hit', 'stopped', 'mounted'):
        s.observe(f'{tag}-position', seen(tag, 'Pos'))
        s.observe(f'{tag}-motion', seen(tag, 'Motion'))
    s.observe('mounted-height', seen('mounted', 'Pos', 1))
    s.step()
    s.observe('no-second-copy-of-moving-item', s.count('type=item,tag=last_chance'), 0)
    s.observe('pick-up-moving-item-before-it-expires',
              s.test('if items entity @e[tag=catcher,limit=1] weapon.mainhand minecraft:iron_sword'), True)
    s.cmd('tick unfreeze')

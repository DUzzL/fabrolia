"""A push can break contact before the second mob reaches its own push step."""

from cases._entity_clock import force_active

CLIENTS = 0


def run(s):
    force_active(s, 0, 0, 15, 15)
    s.cmd('tick freeze')
    # Cows are 0.9 blocks wide. Leave AI on so they travel, but remove walking input.
    for tag, x in (('first', 4.0), ('second', 4.875)):
        s.cmd(f'summon cow {x} 80 4 {{Tags:["{tag}"],NoGravity:1b,'
              'attributes:[{id:"minecraft:movement_speed",base:0.0d}]}')
    s.step()

    def x_component(tag, field):
        value = s.data(f'entity @e[tag={tag},limit=1]', f'{field}[0]')
        return round(float(value.removesuffix('d')), 4)

    s.observe('second-moves-with-first-push', x_component('second', 'Pos'), 4.9218)
    s.observe('no-return-push-after-separation', x_component('first', 'Motion'), -0.0468)
    s.cmd('tick unfreeze')

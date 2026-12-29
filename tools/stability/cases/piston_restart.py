"""A sticky piston must still drop its payload on a short pulse interrupted by a restart."""


def run(s):
    # Keep the tickets across boot. Independent sites sample different orders of chunk promotion.
    sites = [(384 + 96 * i, z) for z in (400, 528, 656, 784, 920) for i in range(8)]
    for x, z in sites:
        s.force(x - 8, z - 8, x + 23, z + 15)
    s.wait_ticks(20)
    s.cmd('tick freeze')
    for x, z in sites:
        s.cmd(f'setblock {x+3} -63 {z} sticky_piston[facing=south]')
        s.cmd(f'setblock {x+3} -63 {z+1} redstone_block')
        s.cmd(f'setblock {x+2} -63 {z} stone')
        s.cmd(f'setblock {x+1} -63 {z} observer[facing=west]')
        s.cmd(f'setblock {x} -63 {z} stone')
    s.step(2)
    for x, z in sites:
        s.check(s.test(f'if block {x+1} -63 {z} observer[powered=true] '
                       f'if block {x+3} -63 {z+2} moving_piston{{extending:1b,progress:0.0f}}'),
                f'Not on the first step of extension at {x}, {z}')
    s.restart()
    s.wait_ticks(60)
    for x, z in sites:
        s.observe(f'short-pulse-{x}-{z}', s.test(
            f'if block {x+1} -63 {z} observer[powered=false] '
            f'if block {x+3} -63 {z} sticky_piston[extended=false] '
            f'if block {x+3} -63 {z+1} air if block {x+3} -63 {z+2} redstone_block'))

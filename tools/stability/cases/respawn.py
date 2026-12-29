"""6520a8b, 4c86026: roster replacement, command-before-respawn and a second live sender."""

CLIENTS = 2


def run(s):
    a, b = s.names
    # Admission order matters: replacing the last element alone did not invalidate
    # the old player-list walk until that walk had already finished.
    roster = s.cmd('list')
    s.check(roster.index(a) < roster.index(b), f'Need the earlier joiner to respawn: {roster}')
    ids = {p: s.data(f'entity {p}', 'UUID') for p in s.names}
    s.cmd('scoreboard objectives add deaths deathCount')
    s.cmd('scoreboard objectives add issued trigger')
    s.cmd('scoreboard players set @a issued 0')
    s.cmd('scoreboard objectives add online dummy')
    s.cmd('scoreboard players set @a online 0')
    for i in range(4 * s.rounds):
        # A fresh 4-death burst uses 7-8 commands on the same connection.
        # Between bursts allow vanilla's command budget to recover (20 ticks
        # per command), without splitting up the actual command/respawn pair.
        if i % 4 == 0 and i:
            s.wait_ticks(160)
        # A different cold respawn chunk forces a real chunk acquisition. The
        # second player remains on the list and in another active area throughout.
        x = (i + 1) * 4096
        s.cmd(f'spawnpoint {a} {x} -63 8')
        s.until(lambda: not s.test(f'if loaded {x} -63 8'), 'Respawn location is not cold')
        s.cmd('scoreboard players enable @a issued')
        s.cmd('kill ' + a)
        s.until(lambda: s.data('entity ' + a, 'Health') == '0.0f', 'Did not enter death screen')
        s.check(s.score(a, 'deaths') == i+1, 'Unexpected death count')
        if i == 0:
            s.packet(a, 'respawn')
        else:
            s.packet(a, 'respawn', command='trigger issued add 1')
        s.packet(b, 'command', command='trigger issued add 1')
        s.until(lambda: s.test(f'positioned {x} -63 8 if entity @a[name={a},distance=..3]')
                and s.data('entity ' + a, 'Health') == '20.0f', 'No live successor in the spawn chunk', 35)
        s.until(lambda: s.score(b, 'issued') == i+1, 'Concurrent sender did not execute')
        # Check that the new listener processes an independent command, not just
        # that the replacement was put on the player list.
        s.wait_ticks(3)
        s.check(s.score(a, 'issued') == 2*i, 'Command before respawn was lost or repeated')
        s.cmd(f'scoreboard players enable {a} issued')
        s.packet(a, 'command', command='trigger issued add 1')
        s.until(lambda: s.score(a, 'issued') == 2*i+1, 'Successor cannot issue commands')
        s.cmd('execute as @a run scoreboard players add @s online 1')
        for name in s.names:
            s.check(s.data(f'entity {name}', 'UUID') == ids[name], f'Wrong identity for {name}')
        s.observe(f'cycle-{i}', [s.count('type=player'), s.score(a, 'deaths'), s.score(a, 'issued'),
                                  s.score(b, 'issued'), s.score(a, 'online'), s.score(b, 'online')],
                  [2, i+1, 2*i+1, i+1, i+1, i+1])

    boat = 'type=minecraft:oak_boat,tag=respawn_rider'
    s.cmd(f'execute at {a} run summon minecraft:oak_boat ~ ~ ~ {{NoGravity:1b,Tags:["respawn_rider"]}}')
    s.cmd(f'ride {a} mount @e[{boat},limit=1]')
    seated = f'as {a} on vehicle if entity @s[{boat}]'
    s.check(s.test(seated), 'The respawned player did not mount the boat')
    s.packet(a, 'input', shift=True)
    s.until(lambda: not s.test(seated), 'The respawned player did not dismount on sneak input')
    s.packet(a, 'input', shift=False)
    s.cmd('scoreboard players enable @a issued')
    for player in s.names:
        s.packet(player, 'command', command='trigger issued add 1')
    s.until(lambda: s.score(a, 'issued') == 2*i+2 and s.score(b, 'issued') == i+2,
            'Commands after the respawned rider dismounted were lost or repeated')
    s.observe('respawned-rider-dismount', [s.count(boat), s.count('type=player'), s.test(seated)], [1, 2, False])

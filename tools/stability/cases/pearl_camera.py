"""A spectator following their own pearl leaves the portal's player group before the logout save."""

from pathlib import Path
import shutil

from cases.pearls import CLIENTS, PACK, prepare, read_snapshots, setup
from wire import offline_id


def run(s):
    name, = s.names
    setup(s)
    saved_shots = 0
    for i in range(s.rounds):
        x = 12400 + 4096 * i
        s.cmd(f'gamemode survival {name}')
        prepare(s, x, 5.5)
        s.packet(name, 'use', yaw=0.0, pitch=-6.5)
        s.until(lambda: s.count('type=ender_pearl') == 1, 'Owner did not throw a pearl')
        s.cmd(f'gamemode spectator {name}')
        watched = s.cmd(f'spectate @e[type=ender_pearl,limit=1] {name}')
        s.check(watched.startswith('Now spectating '), f'Camera did not follow the pearl: {watched}')
        # The portal is 18 blocks away. Give the projectile its crossing tick,
        # then disconnect before the cold destination normally finishes loading.
        s.wait_ticks(15)
        s.disconnect()
        player_file, = Path('world').glob(f'**/{offline_id(name)}.dat')
        shutil.copyfile(player_file, 'camera-logout.dat')
        s.connect()
        saved, = read_snapshots(s, ['camera-logout.dat'])
        if saved != ['none']:
            saved_shots += 1
            s.until(lambda: s.test(f'in minecraft:the_nether if entity @a[name={name},distance=0..]')
                    or s.test(f'in minecraft:overworld positioned {x+.5} 81 28 if entity @a[name={name},distance=..3]'),
                    'No landing after spectator logout', 20)
        s.until(lambda: s.count('type=ender_pearl') == 0, 'Orphaned spectator pearl', 20)
        dimension = s.data(f'entity {name}', 'Dimension')
        s.note('camera-rejoin', shot=i, saved=saved, dim=dimension, pos=s.data(f'entity {name}', 'Pos'))
        s.check(saved[0] != 'minecraft:overworld' or int(saved[1]) == 0,
                f'Uncommitted cooldown on spectator logout: {saved}')
        if saved != ['none']:
            s.check(dimension == '"minecraft:the_nether"', f'Spectator landed in {dimension}: {saved}')
        s.observe(f'throws-{i}', s.score(name, 'throws'), i + 1)
    s.check(saved_shots > 0, 'No spectator logout captured a projectile')

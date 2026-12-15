"""0799d2d + 64c3540: use a real pearl, log out during a cold Nether crossing, then rejoin."""

import os
from pathlib import Path
import shutil
import subprocess

from wire import offline_id


CLIENTS = 1
# The original player was also running a scheduled per-player scoreboard loop.
# Track use via the native item statistic; a packet write alone isn't a throw.
PACK = {'data/regression/function/loop.mcfunction': '''\
execute as @a at @s run scoreboard players add @s hc_playTime 1
execute as @a at @s if block ~ ~-1 ~ minecraft:stone run scoreboard players add @s floorReads 1
execute in minecraft:overworld as @e[type=minecraft:ender_pearl] at @s run scoreboard players add #seen pearlTrace 1
schedule function regression:loop 1t replace
'''}


def prepare(s, x, z=21.5):
    # No destination ticket or prebuilt exit: the pending transfer must do work.
    s.force(x - 3, 3, x + 4, 30)
    s.fill('stone', x - 3, 79, 3, x + 4, 79, 30)
    # If the owner logs out during the portal tick, a restored projectile
    # may be beyond the portal plane. Give that throw a bounded landing area.
    s.fill('stone', x - 3, 80, 28, x + 4, 85, 28)
    s.fill('obsidian', x - 1, 79, 24, x + 2, 83, 24)
    s.fill('nether_portal[axis=x]', x, 80, 24, x + 1, 82, 24)
    s.check(s.test(f'if block {x} 81 24 minecraft:nether_portal'), 'Missing portal')
    name, = s.names
    s.cmd(f'execute in minecraft:overworld run tp {name} {x + .5} 80 {z} 0 0')
    s.until(lambda: s.test(f'in minecraft:overworld positioned {x+.5} 80 {z} if entity @a[name={name},distance=..0.2]'), 'Not at launch pad')
    s.cmd(f'item replace entity {name} weapon.mainhand with minecraft:ender_pearl 2')
    s.cmd(f'scoreboard players set {name} floorReads 0')
    s.cmd('scoreboard players set #seen pearlTrace 0')
    s.until(lambda: s.score(name, 'floorReads') >= 3, 'Per-player block checks never ran')
    s.wait_ticks(22)  # vanilla pearl cooldown
    s.check(s.test(f'if items entity {name} weapon.mainhand minecraft:ender_pearl')
            and stock(s, name) == 2, 'Not holding two ender pearls')


def read_snapshots(s, files):
    # Use the same game's untransformed NBT reader for every profile. Mojang's
    # standalone bundler extracts its classpath into this disposable world root.
    if s.profile == 'vanilla':
        cp = os.pathsep.join(str(jar) for folder in ('versions', 'libraries') for jar in Path(folder).rglob('*.jar'))
    else:
        cp = s.settings['launch'][1]
    reader = Path(__file__).resolve().parents[1] / 'ReadPearls.java'
    job = subprocess.run(['java', '-Xmx192m', '-cp', cp, reader, *files], env=s.env,
                         capture_output=True, text=True, timeout=30)
    s.check(job.returncode == 0, f'Offline NBT reader failed: {job.stderr}')
    rows = [line.split()[1:] for line in job.stdout.splitlines() if line.startswith('SAVED ')]
    s.check(len(rows) == len(files), f'Missing NBT records: {job.stdout}')
    return rows


def stock(s, name):
    s.cmd(f'execute store result score #stock pearlTrace run clear {name} minecraft:ender_pearl 0')
    return s.score('#stock', 'pearlTrace')


def setup(s):
    for objective in ('hc_playTime', 'floorReads', 'pearlTrace'):
        s.cmd(f'scoreboard objectives add {objective} dummy')
    s.cmd('scoreboard objectives add throws minecraft.used:minecraft.ender_pearl')
    s.cmd('function regression:loop')


def run(s):
    name, = s.names
    setup(s)
    player_id = s.data('entity ' + name, 'UUID')
    def crossed():
        return s.test(f'in minecraft:the_nether if entity @a[name={name},distance=0..]')

    # A cold coordinate per attempt. Exit timing is the race input, never the oracle.
    races = (220, 365) * s.rounds
    for i, delay in enumerate((*races, 180)):
        # For the final throw the portal is 18 blocks away, so the player
        # disconnects in flight, before the projectile enters a portal block.
        early = i == len(races)
        x = 8192 + 4096 * i
        prepare(s, x, 5.5 if early else 21.5)
        before = s.score(name, 'hc_playTime')
        s.packet(name, 'quit_after_use', yaw=0.0, pitch=-6.5 if early else 0.0, delay_ms=delay)
        s.disconnect()
        s.check(s.count('type=player') == 0, 'Logout did not remove the owner')
        if not early:
            player_file, = Path('world').glob(f'**/{offline_id(name)}.dat')
            shutil.copyfile(player_file, 'last-logout.dat')
        s.connect()
        s.observe(f'used-{i}', s.score(name, 'throws'), i + 1)
        s.check(s.data('entity ' + name, 'UUID') == player_id, 'Not the original player')
        s.observe(f'items-left-{i}', stock(s, name), 1)
        s.until(lambda: s.score(name, 'hc_playTime') > before + 2, 'Scheduled loop stalled after relog')
        seen = s.score('#seen', 'pearlTrace')
        s.check(seen > 0, 'The scheduled pass never saw a projectile')
        s.observe(f'roster-{i}', s.count('type=player'), 1)
        if early:
            s.until(crossed, 'Saved in-flight pearl failed to carry the rejoined owner into the Nether', 20)
            s.observe('saved-throw', crossed(), True)
        else:
            # A projectile may be invisible while changing dimensions.
            def settled():
                count = s.count('type=minecraft:ender_pearl')
                s.check(count <= 1, 'Duplicated projectile after reconnect')
                return count == 0
            s.wait_ticks(6)
            s.until(settled, 'Orphaned pearl after logout', 20)
            if not crossed():
                # Vanilla can resolve a shot while the owner is disconnected. Only then
                # can remaining on the launch pad be legitimate. The wall never is.
                saved, = read_snapshots(s, ['last-logout.dat'])
                if saved != ['none']:
                    s.until(crossed, f'Saved throw {i} failed to reach the Nether: {saved}', 20)
            s.observe(f'valid-landing-{i}', crossed() or s.test(
                f'in minecraft:overworld positioned {x+.5} 80 21.5 if entity @a[name={name},distance=..0.2]'), True)
        s.note('rejoin', delay_ms=delay, seen_ticks=seen, nether=crossed(), pos=s.data('entity ' + name, 'Pos'))
        s.observe(f'resolved-{i}', s.count('type=minecraft:ender_pearl'), 0)
        s.save()

    # Positive control: launch with the client still connected at another cold portal.
    prepare(s, -8192)
    s.packet(name, 'use', yaw=0.0, pitch=0.0)
    s.until(crossed, 'No live player arrival from a real portal throw', 45)
    s.observe('connected-throw', s.score(name, 'throws'), len(races) + 2)
    s.observe('connected-items-left', stock(s, name), 1)
    s.observe('survived', s.test(f'if entity @e[type=player,name={name}]'), True)
    s.cmd('schedule clear regression:loop')
